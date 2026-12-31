package com.garmin.android.apps.connectiq.sample.comm.make

/** Reduces the tags of OpenStreetMap to the classes of the map, exactly like tools/prepare_map.py. */
internal object Kinds {
    const val TRAIL = 2
    const val PATH = 3
    const val TRACK = 4
    const val ROAD_MINOR = 5
    const val ROAD_MAJOR = 6
    const val WATER = 7
    const val WATER_AREA = 8
    const val RAIL = 9
    const val BARRIER = 10
    const val WOOD = 11
    const val AREA = 12
    const val POWER = 13
    const val BUILDING = 14
    const val OTHER = 15
    const val CYCLEWAY = 16
    const val MINOR_MEDIUM = 17
    const val MINOR_WIDE = 18
    const val MAJOR_MEDIUM = 19
    const val MAJOR_WIDE = 20
    const val FENCE = 21
    const val DRIVEWAY = 22
    const val SQUARE = 23
    const val DIFFICULT = 24 // T3
    const val ALPINE = 25    // T4
    const val EXTREME = 26   // T5 and T6
    const val FERRATA = 27
    const val FIELD = 28
    const val PEAK = 64
    const val HUT = 65
    const val DRINK = 66
    const val VIEW = 67
    const val SIGN = 68
    const val CAMP = 69
    const val PARKING = 70
    const val LANDMARK = 71
    const val CAVE = 72
    const val STOP = 73
    const val GATE = 74

    /** Drawn solid. Where the outline is not complete, a line of the other class is drawn instead. */
    val SOLID = mapOf(WATER_AREA to WATER, WOOD to AREA, FIELD to AREA, BUILDING to OTHER, SQUARE to PATH)

    /** Roads come in three widths, given here in metres. */
    val ROAD_WIDTHS = mapOf(
        ROAD_MINOR to listOf(4 to ROAD_MINOR, 8 to MINOR_MEDIUM, 13 to MINOR_WIDE),
        DRIVEWAY to listOf(4 to DRIVEWAY),
        ROAD_MAJOR to listOf(9 to ROAD_MAJOR, 14 to MAJOR_MEDIUM, 21 to MAJOR_WIDE)
    )
    val ROADS = ROAD_WIDTHS.values.flatten().map { it.second }.toSet()

    /** Most important first. If a tile is too big for one message, the end is cut off. */
    val PRIORITY = listOf(FERRATA, EXTREME, ALPINE, DIFFICULT, TRAIL) + (PEAK..GATE) + listOf(
        PATH, TRACK, CYCLEWAY, ROAD_MINOR, MINOR_MEDIUM, MINOR_WIDE, ROAD_MAJOR, MAJOR_MEDIUM, MAJOR_WIDE, SQUARE,
        WATER, WATER_AREA, WOOD, RAIL, BARRIER, POWER, FIELD, BUILDING, AREA, DRIVEWAY, FENCE, OTHER
    )
    val RANK = IntArray(128).also { for ((i, kind) in PRIORITY.withIndex()) it[kind] = i }

    /** Open green land. Other areas stay outlines, because they say little about the terrain or lie on top of others. */
    private val FIELD_TAGS = mapOf(
        "landuse" to setOf(
            "farmland", "farm", "meadow", "grass", "orchard", "vineyard", "village_green", "recreation_ground",
            "plant_nursery", "allotments", "greenfield"
        ),
        "natural" to setOf("grassland", "meadow", "heath", "scrub", "shrubbery", "fell", "tundra"),
        "leisure" to setOf("park", "garden", "common", "golf_course")
    )

    private val PATH_VALUES =
        setOf("path", "footway", "steps", "bridleway", "via_ferrata", "ladder", "scramble", "demanding_path")
    private val MAJOR_VALUES =
        listOf("motorway", "trunk", "primary", "secondary", "tertiary").flatMap { listOf(it, it + "_link") }.toSet()
    val HIKING_ROUTES = setOf("hiking", "foot", "walking")
    val FERRATA_ROUTES = setOf("via_ferrata", "ferrata")

    /** The hiking scale of the Swiss Alpine Club. T1 and T2 are not marked, just like ways without a rating. */
    private val SAC_SCALE = mapOf(
        "demanding_mountain_hiking" to DIFFICULT, "alpine_hiking" to ALPINE,
        "demanding_alpine_hiking" to EXTREME, "difficult_alpine_hiking" to EXTREME,
        "T3" to DIFFICULT, "T4" to ALPINE, "T5" to EXTREME, "T6" to EXTREME
    )
    private val FERRATA_KEYS = listOf("via_ferrata_scale", "via_ferrata", "ferrata")

    private val POI_TAGS = listOf(
        "natural" to mapOf(
            "peak" to PEAK, "saddle" to PEAK, "volcano" to PEAK, "spring" to DRINK,
            "cave_entrance" to CAVE, "rock" to LANDMARK, "stone" to LANDMARK
        ),
        "mountain_pass" to mapOf("yes" to PEAK),
        "tourism" to mapOf(
            "alpine_hut" to HUT, "wilderness_hut" to HUT, "viewpoint" to VIEW, "information" to SIGN, "camp_site" to CAMP
        ),
        "amenity" to mapOf(
            "shelter" to HUT, "drinking_water" to DRINK, "parking" to PARKING, "place_of_worship" to LANDMARK
        ),
        "man_made" to mapOf(
            "cairn" to LANDMARK, "cross" to LANDMARK, "tower" to LANDMARK, "lighthouse" to LANDMARK, "mast" to LANDMARK
        ),
        "historic" to mapOf(
            "castle" to LANDMARK, "ruins" to LANDMARK, "wayside_cross" to LANDMARK, "wayside_shrine" to LANDMARK,
            "memorial" to LANDMARK, "monument" to LANDMARK
        ),
        "highway" to mapOf("bus_stop" to STOP, "trailhead" to SIGN),
        "railway" to mapOf("station" to STOP, "halt" to STOP, "tram_stop" to STOP),
        "barrier" to mapOf("gate" to GATE, "stile" to GATE, "kissing_gate" to GATE, "lift_gate" to GATE)
    )

    /** Cities have hundreds of these, and you cannot see them from a distance. */
    private val SMALL_MEMORIALS = setOf("stolperstein", "plaque", "blue_plaque")

    /** Tags that say nothing about what a way looks like. A way is kept if it has any other tag. */
    private val IGNORED_KEYS = setOf(
        "name", "alt_name", "old_name", "short_name", "official_name", "ref", "source", "note", "fixme", "FIXME",
        "description", "comment", "created_by", "check_date", "survey:date", "website", "phone", "email", "url",
        "opening_hours", "wheelchair", "wikidata", "wikipedia", "image", "mapillary", "operator", "start_date",
        "access", "surface", "layer", "level", "type", "area", "height", "ele", "width", "lit", "maxspeed", "oneway",
        "material", "colour",
        // things you cannot see in the terrain
        "boundary", "admin_level", "border_type", "place", "indoor", "building:part"
    )
    private val IGNORED_PREFIXES = listOf(
        "addr:", "name:", "ref:", "source:", "note:", "check_date:", "contact:", "operator:", "currency:", "payment:",
        "roof:", "building:", "disused:", "abandoned:", "razed:", "demolished:", "removed:", "proposed:", "construction:"
    )
    private val IGNORED_TAGS = mapOf(
        "man_made" to setOf("pipeline"), "power" to setOf("cable"),
        "highway" to setOf("proposed", "construction", "razed", "abandoned"),
        "railway" to setOf("abandoned", "razed", "proposed", "construction"),
        "landuse" to setOf("residential"), "tunnel" to setOf("culvert")
    )

    private fun isUseful(key: String, value: String) =
        key !in IGNORED_KEYS && IGNORED_TAGS[key]?.contains(value) != true && IGNORED_PREFIXES.none { key.startsWith(it) }

    fun useful(tags: Map<String, String>): Map<String, String> =
        if (tags.isEmpty()) tags else tags.filter { isUseful(it.key, it.value) }

    /** Railways in tunnels and ways inside of buildings. */
    fun isOutOfSight(tags: Map<String, String>): Boolean {
        val railway = tags["railway"]
        if (railway != null) return tags["tunnel"] == "yes" || railway == "subway"
        val highway = tags["highway"]
        return highway == "corridor" || highway != null && tags["indoor"] == "yes"
    }

    /** Areas for pedestrians. They look like a closed way around the area. */
    fun isSquare(tags: Map<String, String>): Boolean = when (tags["highway"]) {
        "pedestrian" -> tags["area"] != "no"
        "footway", "service" -> tags["area"] == "yes"
        else -> false
    }

    /** Class of a way from its useful tags. */
    fun ofWay(tags: Map<String, String>): Int {
        val highway = tags["highway"]
        if (!highway.isNullOrEmpty()) return ofHighway(highway, tags)
        if ("building" in tags) return BUILDING
        val natural = tags["natural"]
        val landuse = tags["landuse"]
        val waterway = tags["waterway"]
        return when {
            natural == "water" || natural == "coastline" || natural == "bay" || waterway == "riverbank" ||
                waterway == "dock" || landuse == "reservoir" || landuse == "basin" -> WATER_AREA
            !waterway.isNullOrEmpty() -> WATER
            // Only the main tracks, because a station has dozens.
            "railway" in tags || "aerialway" in tags ->
                if ("service" in tags || tags["railway"] == "platform") OTHER else RAIL
            natural == "wood" || landuse == "forest" -> WOOD
            natural == "cliff" || natural == "ridge" || natural == "arete" -> BARRIER
            natural == "tree_row" || "barrier" in tags -> FENCE
            "power" in tags -> POWER
            FIELD_TAGS.any { (key, values) -> tags[key] in values } -> FIELD
            !natural.isNullOrEmpty() || !landuse.isNullOrEmpty() || "leisure" in tags -> AREA
            else -> OTHER
        }
    }

    private fun ofHighway(highway: String, tags: Map<String, String>): Int {
        val foot = tags["foot"]
        // Paths for bicycles and people alike stay paths.
        if (highway == "cycleway" || highway == "path" && tags["bicycle"] == "designated" && foot == "no") {
            return if (foot == "yes" || foot == "designated") PATH else CYCLEWAY
        }
        val service = tags["service"]
        return when {
            highway in PATH_VALUES -> PATH
            highway == "track" -> TRACK
            service == "driveway" || service == "parking_aisle" || service == "drive-through" -> DRIVEWAY
            highway in MAJOR_VALUES -> ROAD_MAJOR
            else -> ROAD_MINOR
        }
    }

    /** Class of a way that is a via ferrata or rated T3 or more, otherwise -1. No rating does not mean easy. */
    fun difficulty(tags: Map<String, String>): Int {
        val highway = tags["highway"]
        val cai = tags["cai_scale"].orEmpty() // the scale of the Italian Alpine Club
        if (highway == "via_ferrata" || "via_ferrata" in tags["sport"].orEmpty().split(";") || cai.startsWith("EEA") ||
            FERRATA_KEYS.any { (tags[it] ?: "no") != "no" }
        ) return FERRATA
        val sac = tags["sac_scale"]
        val rated = sac.orEmpty().split(";").maxOf { SAC_SCALE[it.trim()] ?: -1 }
        return when {
            highway == "scramble" || highway == "demanding_path" -> maxOf(rated, ALPINE) // beyond walking, and rarely rated
            sac == null && cai == "EE" -> DIFFICULT
            else -> rated
        }
    }

    /** Class of an area made of several ways. */
    fun ofArea(tags: Map<String, String>): Int {
        val highway = tags["highway"]
        return if (highway == "pedestrian" || highway == "footway") SQUARE else ofWay(tags)
    }

    /** Class of a point of interest, or -1. */
    fun ofPoint(tags: Map<String, String>): Int {
        if (tags.isEmpty() || tags["memorial"] in SMALL_MEMORIALS) return -1
        for ((key, values) in POI_TAGS) return values[tags[key] ?: continue] ?: continue
        return -1
    }

    /** Width of the carriageway in metres. */
    fun roadWidth(kind: Int, tags: Map<String, String>): Double {
        tags["width"]?.removeSuffix("m")?.toDoubleOrNull()?.let { return it.coerceIn(3.0, 25.0) }
        tags["lanes"]?.toDoubleOrNull()?.let { return minOf(25.0, maxOf(1.0, it) * 3.25) }
        return when {
            kind == ROAD_MAJOR -> if (tags["oneway"] == "yes") 4.5 else 7.5
            tags["highway"] == "pedestrian" -> 8.0
            tags["highway"] == "service" -> 3.5
            else -> 5.5
        }
    }
}
