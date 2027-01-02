package com.garmin.android.apps.connectiq.sample.comm.make

import java.io.File
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor

/**
 * Turns an OpenStreetMap extract (.osm.pbf) into a map file. Does the same as tools/prepare_map.py, which
 * explains the steps, and gives the same tiles. Big things wait in temporary files instead of the memory.
 *
 * With an [area], only that part of the extract becomes the map. Then nodes far away from it are ignored,
 * which saves most of the work for the extract of a big region.
 */
class MapMaker(
    private val source: FileChannel,
    private val target: File,
    private val folder: File,
    private val name: String,
    private val area: Area? = null,
    private val threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
    private val isCancelled: () -> Boolean = { false },
    private val onProgress: (Step, Double) -> Unit = { _, _ -> }
) {
    enum class Step { NODES, WAYS, WRITE }

    /** In 1e-7 degrees. */
    private class Box(val south: Int, val west: Int, val north: Int, val east: Int) {
        fun contains(lat: Int, lon: Int) = lat in south..north && lon in west..east

        fun touches(positions: IntArray): Boolean {
            var minLat = Int.MAX_VALUE
            var maxLat = Int.MIN_VALUE
            var minLon = Int.MAX_VALUE
            var maxLon = Int.MIN_VALUE
            for (i in positions.indices step 2) {
                minLat = minOf(minLat, positions[i])
                maxLat = maxOf(maxLat, positions[i])
                minLon = minOf(minLon, positions[i + 1])
                maxLon = maxOf(maxLon, positions[i + 1])
            }
            return maxLat >= south && minLat <= north && maxLon >= west && minLon <= east
        }
    }

    /** An area made of several ways. */
    private class Multipolygon(val kind: Int, val point: Int, val ways: LongArray, val holes: BooleanArray)

    /** What one thread found in a part of the file. */
    private inner class Found {
        val ids = LongList()
        val positions = LongList()
        val shapes = Shapes(limits)
        val relations = mutableListOf<Relation>()
        val outlines = mutableListOf<Pair<Long, IntArray>>()
        val roads = mutableListOf<Road>()
        val roadside = mutableListOf<Pair<Int, IntArray>>()
        val beside = mutableListOf<Roads.Beside>()
        var hasWays = false
    }

    private class Relation(val tags: Map<String, String>, val ways: LongArray, val holes: BooleanArray)

    private val limits = area?.let {
        TileLimits(
            floor(Geometry.tileX(units(it.west))).toInt(), floor(Geometry.tileY(units(it.north))).toInt(),
            floor(Geometry.tileX(units(it.east))).toInt(), floor(Geometry.tileY(units(it.south))).toInt()
        )
    }
    private val nodeBox = area?.let { around(it, NODES_AROUND_M) }
    private val wayBox = area?.let { around(it, WAYS_AROUND_M) }

    private val trails = IdMap()
    private val ferratas = IdMap()
    private val inherited = IdMap()          // way -> place in inheritedTags
    private val inheritedTags = mutableListOf<Map<String, String>>()
    private val areaWays = IdMap()           // way -> class of its area
    private val areas = mutableListOf<Multipolygon>()
    private val outlines = HashMap<Long, IntArray>()
    private val roads = mutableListOf<Road>()
    private val roadside = mutableListOf<Pair<Int, IntArray>>()

    private val pool = Executors.newFixedThreadPool(threads)

    private fun units(degrees: Double) = Math.round(degrees * 1e7).toInt()

    private fun around(area: Area, metres: Double): Box {
        val lat = metres / 111320
        val lon = lat / cos(maxOf(-area.south, area.north, 0.0).coerceAtMost(80.0) * (PI / 180))
        return Box(
            units(area.south - lat), units(maxOf(-180.0, area.west - lon)),
            units(area.north + lat), units(minOf(180.0, area.east + lon))
        )
    }

    /** Returns false if the extract has nothing in the area. */
    fun run(): Boolean {
        folder.mkdirs()
        try {
            NodeStore(folder).use { nodes ->
                ShapeStore(folder).use { shapes ->
                    val pbf = PbfFile(source)
                    var timestamp: Long? = null
                    val withWays = mutableListOf<Blob>()
                    val data = pbf.blobs().filter { blob ->
                        if (blob.isHeader) timestamp = pbf.header(blob).timestamp
                        !blob.isHeader
                    }
                    inOrder(data, { readNodes(Block(pbf.content(it))) }) { blob, found ->
                        nodes.add(found.ids, found.positions)
                        shapes.add(found.shapes)
                        found.relations.forEach(::addRelation)
                        if (found.hasWays) withWays += blob
                        onProgress(Step.NODES, blob.end.toDouble() / pbf.size)
                    }
                    nodes.finish()

                    val waySize = withWays.sumOf { it.size.toLong() }.coerceAtLeast(1)
                    var done = 0L
                    inOrder(withWays.asSequence(), { readWays(Block(pbf.content(it)), nodes) }) { blob, found ->
                        shapes.add(found.shapes)
                        outlines.putAll(found.outlines)
                        roads += found.roads
                        roadside += found.roadside
                        done += blob.size
                        onProgress(Step.WAYS, 0.8 * done / waySize)
                    }
                    addAreas(shapes)
                    outlines.clear()
                    addRoads(shapes)
                    onProgress(Step.WAYS, 1.0)

                    val now = System.currentTimeMillis() / 1000
                    return shapes.write(target, name, timestamp, now, TOLERANCE_M) {
                        checkCancelled()
                        onProgress(Step.WRITE, it)
                    }
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Runs [work] on several threads, and [then] for each result in the original order. */
    private fun <T> inOrder(items: Sequence<T>, work: (T) -> Found, then: (T, Found) -> Unit) {
        val running = ArrayDeque<Pair<T, Future<Found>>>()
        fun finishOne() {
            val (item, result) = running.removeFirst()
            val found = try {
                result.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
            then(item, found)
        }
        for (item in items) {
            checkCancelled()
            if (running.size > threads) finishOne()
            running.addLast(item to pool.submit(Callable { work(item) }))
        }
        while (running.isNotEmpty()) finishOne()
    }

    private fun checkCancelled() {
        if (isCancelled()) throw CancellationException()
    }

    // ------------------------------------------------- nodes and relations

    private fun readNodes(block: Block): Found {
        val found = Found()
        block.nodes { id, lat, lon, tags ->
            if (nodeBox == null || nodeBox.contains(lat, lon)) {
                found.ids.add(id)
                found.positions.add(NodeStore.pack(lat, lon))
                addPoint(found, tags, lat, lon)
            }
        }
        block.relations { tags, ways, holes ->
            val type = tags["type"]
            if (type == "multipolygon" || type == "route" && (tags["route"] in Kinds.HIKING_ROUTES || tags["route"] in Kinds.FERRATA_ROUTES)) {
                found.relations += Relation(tags, ways, holes)
            }
        }
        found.hasWays = block.hasWays()
        return found
    }

    private fun addRelation(relation: Relation) {
        if (relation.tags["type"] == "route") {
            val members = if (relation.tags["route"] in Kinds.FERRATA_ROUTES) ferratas else trails
            for (way in relation.ways) members[way] = 1
            return
        }
        val useful = Kinds.useful(relation.tags)
        if (useful.isEmpty()) return
        val kind = Kinds.ofArea(useful)
        if (kind in Kinds.SOLID) {
            areas += Multipolygon(kind, Kinds.ofPoint(relation.tags), relation.ways, relation.holes)
            for (way in relation.ways) areaWays[way] = kind
        } else {
            inheritedTags += useful
            for (way in relation.ways) if (way !in inherited) inherited[way] = inheritedTags.size - 1
        }
    }

    // ---------------------------------------------------------------- ways

    private fun readWays(block: Block, nodes: NodeStore): Found {
        val found = Found()
        block.ways { id, ownTags, refs ->
            var tags = ownTags
            var useful = Kinds.useful(tags)
            val areaKind = areaWays[id]
            val onTrail = id in trails
            val onFerrata = id in ferratas
            val place = inherited[id]
            if (useful.isEmpty() && areaKind < 0 && !onTrail && !onFerrata && place < 0) return@ways
            val positions = nodes.lookup(refs)
            if (positions.size < 4) return@ways
            if (areaKind >= 0) {
                found.outlines += id to positions
                // The area has the same meaning, and knows its holes.
                if (useful.isNotEmpty() && Kinds.ofWay(useful) == areaKind) tags = emptyMap()
            }
            if (wayBox != null && !wayBox.touches(positions)) return@ways
            if (place >= 0 && useful.isEmpty()) tags = inheritedTags[place]
            if (tags !== ownTags) useful = Kinds.useful(tags)
            addWay(found, tags, useful, positions, onTrail, onFerrata)
        }
        return found
    }

    private fun isClosed(p: IntArray) = p.size > 6 && p[0] == p[p.size - 2] && p[1] == p[p.size - 1]

    private fun addWay(
        found: Found, tags: Map<String, String>, useful: Map<String, String>, positions: IntArray, onTrail: Boolean, onFerrata: Boolean
    ) {
        if (useful.isEmpty() && !onTrail && !onFerrata || Kinds.isOutOfSight(tags)) return
        val closed = isClosed(positions)
        if (closed && Kinds.isSquare(tags)) {
            addSolid(found, Kinds.SQUARE, listOf(positions), emptyList())
            return
        }
        var kind = if (useful.isEmpty()) Kinds.OTHER else Kinds.ofWay(useful)
        // The ways to and from a via ferrata may be in its relation too, but not as something that is just a path.
        val hard = when {
            onFerrata && (kind == Kinds.PATH || kind == Kinds.OTHER) -> Kinds.FERRATA
            "highway" in useful -> Kinds.difficulty(tags)
            else -> -1
        }
        if (hard >= 0) kind = hard // more important than being a marked trail
        if (kind in Kinds.ROAD_WIDTHS) {
            found.roads += Road(kind, positions, Kinds.roadWidth(kind, tags), tags["oneway"] == "yes")
            if (!onTrail) return
        }
        if (onTrail && hard < 0) kind = Kinds.TRAIL
        if (closed) addMiddle(found, Kinds.ofPoint(tags), positions)
        when {
            kind in Roads.BESIDE && tags["highway"] != "steps" -> found.roadside += kind to positions
            closed && kind in Kinds.SOLID -> addSolid(found, kind, listOf(positions), emptyList())
            else -> addLine(found, Kinds.SOLID[kind] ?: kind, positions)
        }
    }

    private fun addPoint(found: Found, tags: Map<String, String>, lat: Int, lon: Int) = addPoint(found, Kinds.ofPoint(tags), lat, lon)

    private fun addPoint(found: Found, kind: Int, lat: Int, lon: Int) {
        if (kind < 0) return
        val point = Points(1)
        point.add(Geometry.tileX(lon), Geometry.tileY(lat))
        val x = floor(point.x(0)).toInt()
        val y = floor(point.y(0)).toInt()
        found.shapes.add(x, y, kind) { Geometry.packShape(kind, x, y, point, it) }
    }

    /** Puts the symbol for a building or other area in its middle. */
    private fun addMiddle(found: Found, kind: Int, ring: IntArray) {
        if (kind < 0) return
        var lat = 0L
        var lon = 0L
        for (i in 2 until ring.size step 2) {
            lat += ring[i]
            lon += ring[i + 1]
        }
        val n = ring.size / 2 - 1L
        addPoint(found, kind, Math.floorDiv(lat, n).toInt(), Math.floorDiv(lon, n).toInt())
    }

    private fun addLine(found: Found, kind: Int, positions: IntArray) {
        val line = Geometry.simplified(positions, if (kind in Kinds.ROADS) ROAD_TOLERANCE_M else TOLERANCE_M)
        Geometry.cutLine(line) { x, y, piece ->
            found.shapes.add(x, y, kind) { Geometry.packShape(kind, x, y, piece, it) }
        }
    }

    private fun addSolid(found: Found, kind: Int, outer: List<IntArray>, inner: List<IntArray>) {
        val tolerance = if (kind == Kinds.BUILDING) BUILDING_TOLERANCE_M else TOLERANCE_M
        val rings = mutableListOf<Points>()
        for ((lines, sign) in listOf(outer to 1, inner to -1)) for (line in lines) {
            val simple = Geometry.simplified(line, tolerance)
            if (simple.size == 0) continue
            simple.dropLast()
            val ring = Geometry.withoutSpikes(simple)
            if (ring.size > 0) rings += if (Geometry.twiceArea(ring) * sign > 0) ring else ring.reversed()
        }
        Geometry.cutArea(rings) { x, y, part ->
            found.shapes.add(x, y, kind) { Geometry.packArea(kind, x, y, part, it) }
        }
    }

    private fun addAreas(shapes: ShapeStore) {
        inOrder(areas.chunked(100).asSequence(), { part -> Found().also { part.forEach { area -> addArea(it, area) } } }) { _, found ->
            shapes.add(found.shapes)
        }
    }

    private fun addArea(found: Found, area: Multipolygon) {
        fun lines(holes: Boolean) = area.ways.indices.filter { area.holes[it] == holes }.mapNotNull { outlines[area.ways[it]] }
        val outer = lines(false)
        val box = wayBox
        if (box != null && !box.touches(outer.fold(IntArray(0)) { all, line -> all + line })) return
        val (rings, rest) = Geometry.joinRings(outer)
        for (line in rest) addLine(found, Kinds.SOLID.getValue(area.kind), line) // the extract holds only a part of it
        val biggest = rings.maxByOrNull { it.size } ?: return
        addMiddle(found, area.point, biggest)
        addSolid(found, area.kind, rings, Geometry.joinRings(lines(true)).first)
    }

    /** Only after the last way it is known what runs along which road. */
    private fun addRoads(shapes: ShapeStore) {
        val middle = area?.let { units((it.south + it.north) / 2) } ?: roads.firstOrNull()?.positions?.get(0) ?: 0
        val index = Roads(roads, middle)
        inOrder(roadside.chunked(1000).asSequence(), { part ->
            Found().also { found ->
                for ((kind, positions) in part) {
                    index.withoutRoadside(kind, positions, found.beside).forEach { addLine(found, kind, it) }
                }
            }
        }) { _, found ->
            shapes.add(found.shapes)
            index.widen(found.beside)
        }
        inOrder(roads.indices.chunked(1000).asSequence(), { part ->
            Found().also { found -> for (i in part) addLine(found, index.finalKind(i), roads[i].positions) }
        }) { _, found -> shapes.add(found.shapes) }
    }

    /** A rectangle in degrees. */
    data class Area(val west: Double, val south: Double, val east: Double, val north: Double)

    private companion object {
        const val TOLERANCE_M = 5.0
        const val ROAD_TOLERANCE_M = 2.5     // a wide band must not run into the houses
        const val BUILDING_TOLERANCE_M = 1.0

        /** Ways may begin far outside of the area. */
        const val NODES_AROUND_M = 20_000.0

        /** What runs along a road decides about its width, also beyond the border of the map. */
        const val WAYS_AROUND_M = 1_000.0
    }
}
