"""Run with: python3 -m unittest discover tools/tests"""

import contextlib
import io
import math
import os
import random
import struct
import sys
import tempfile
import unittest
import zlib

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import prepare_map as pm  # noqa: E402

# ---------------------------------------------------------- tiny PBF writer


def varint(n):
    n &= (1 << 64) - 1
    out = bytearray()
    while n > 127:
        out.append(n & 127 | 128)
        n >>= 7
    out.append(n)
    return bytes(out)


def zigzag(n):
    return n << 1 if n >= 0 else (-n << 1) - 1


def field(number, value):
    if isinstance(value, int):
        return varint(number << 3) + varint(value)
    return varint(number << 3 | 2) + varint(len(value)) + value


def packed(values):
    return b"".join(varint(v) for v in values)


def packed_deltas(values):
    return packed(zigzag(b - a) for a, b in zip([0] + list(values), values))


def blob(kind, content):
    body = field(2, len(content)) + field(3, zlib.compress(content))
    head = field(1, kind) + field(3, len(body))
    return struct.pack(">I", len(head)) + head + body


def make_pbf(nodes, ways, relations=()):
    """nodes: {id: (lat, lon, tags)}, ways: {id: (tags, refs)},
    relations: [(tags, way ids)] or [(tags, way ids, ids of the holes)]"""
    strings = [""]

    def s(text):
        if text not in strings:
            strings.append(text)
        return strings.index(text)

    ids = sorted(nodes)
    dense_tags = []
    for i in ids:
        for k, v in nodes[i][2].items():
            dense_tags += [s(k), s(v)]
        dense_tags.append(0)
    dense = (field(1, packed_deltas(ids))
             + field(8, packed_deltas([round(nodes[i][0] * 1e7) for i in ids]))
             + field(9, packed_deltas([round(nodes[i][1] * 1e7) for i in ids]))
             + field(10, packed(dense_tags)))

    def tags(t):
        return field(2, packed(s(k) for k in t)) + field(3, packed(s(v) for v in t.values()))

    way_group = b"".join(field(3, field(1, i) + tags(t) + field(8, packed_deltas(refs)))
                         for i, (t, refs) in ways.items())
    relation_group = b"".join(
        field(4, field(1, i + 1) + tags(t) + field(8, packed(s("inner" if w in holes else "") for w in m))
              + field(9, packed_deltas(m)) + field(10, packed([1] * len(m))))
        for i, (t, m, *holes) in enumerate((t, m, *(h[0] if h else ())) for t, m, *h in relations))
    groups = field(2, field(2, dense)) + field(2, way_group) + field(2, relation_group)
    table = field(1, b"".join(field(1, text.encode()) for text in strings))
    return blob(b"OSMHeader", field(32, 1700000000)) + blob(b"OSMData", table + groups)


# A small hill near 51.8 N, 10.6 E. Tiles are 0.005 degrees wide.
NODES = {
    1: (51.8010, 10.6010, {}), 2: (51.8010, 10.6140, {}),               # crosses two borders
    3: (51.8020, 10.6020, {"natural": "peak", "name": "Test"}),
    4: (51.8030, 10.6030, {"information": "guidepost", "tourism": "information"}),
    10: (51.8040, 10.6010, {}), 11: (51.8040, 10.6014, {}),
    12: (51.8037, 10.6014, {}), 13: (51.8037, 10.6010, {}),             # a house
    20: (51.8060, 10.6010, {}), 21: (51.8060, 10.6040, {}), 22: (51.8080, 10.6040, {}),
    30: (51.8001, 10.6001, {"amenity": "bench"}),
    31: (51.8002, 10.6002, {"historic": "memorial", "memorial": "stolperstein"}),
}
WAYS = {
    100: ({"highway": "path"}, [1, 2]),
    101: ({"building": "yes", "addr:street": "X"}, [10, 11, 12, 13, 10]),
    102: ({"addr:interpolation": "all"}, [10, 12]),
    103: ({}, [20, 21, 22]),
    104: ({"highway": "track"}, [20, 22]),
    105: ({"some_new_key": "yes"}, [21, 22]),
    107: ({}, [22, 20]),                                                # closes 103
    108: ({"landuse": "forest"}, [20, 22]),                             # not closed
    106: ({"boundary": "administrative", "admin_level": "8"}, [1, 22]),
}
RELATIONS = [({"type": "multipolygon", "natural": "water"}, [103, 107]),
             ({"type": "route", "route": "hiking"}, [104])]


def convert(nodes=NODES, ways=WAYS, relations=RELATIONS, *options):
    with tempfile.TemporaryDirectory() as folder:
        source = os.path.join(folder, "hill-latest.osm.pbf")
        with open(source, "wb") as f:
            f.write(make_pbf(nodes, ways, relations))
        with contextlib.redirect_stdout(io.StringIO()):
            pm.main([source, *options])
        return pm.read_map(os.path.join(folder, "hill.nwgmap"))


def all_shapes(tiles):
    return [(xy, *shape) for xy, tile in tiles.items() for shape in pm.shapes(tile)]


def inside(ring, x, y):
    """How often the ring goes around the point."""
    turns = 0
    for (x0, y0), (x1, y1) in zip(ring, ring[1:] + ring[:1]):
        if (y0 <= y) != (y1 <= y) and x < x0 + (y - y0) * (x1 - x0) / (y1 - y0):
            turns += 1 if y1 > y0 else -1
    return turns


def covered(tile, x, y):
    for _, _, data in pm.shapes(tile):
        if inside(pm.corners_of(data), x + 0.01, y + 0.013):
            return True
    return False


def town():
    """An invented town that has a bit of everything, so that the phone app can prove that it makes the
    same map from it. All places are random, near 47.0 N, 5.0 E."""
    rnd = random.Random(7)
    nodes, ways, relations = {}, {}, []

    def way(tags, points):
        refs = []
        for x, y in points:         # metres
            nodes[len(nodes) + 1] = (47 + y / pm.METRES_PER_DEG, 5 + x / 76000, {})
            refs.append(len(nodes))
        ways[len(ways) + 1] = (tags, refs)
        return len(ways)

    def ring(tags, x, y, size, corners):
        turns = [i * 2 * math.pi / corners for i in range(corners)]
        points = [(x + math.cos(a) * d, y + math.sin(a) * d)
                  for a, d in ((a, size * rnd.uniform(0.6, 1)) for a in turns)]
        number = way(tags, points)
        ways[number][1].append(ways[number][1][0])
        return number

    def line(x, y, turn, steps):
        points = [(x, y)]
        for _ in range(steps):
            turn += rnd.uniform(-0.3, 0.3)
            x, y = x + math.cos(turn) * 40, y + math.sin(turn) * 40
            points.append((x, y))
        return points

    for i in range(60):
        course = line(rnd.uniform(0, 4000), rnd.uniform(0, 4000), rnd.uniform(0, 6), rnd.randint(3, 30))
        way({"highway": rnd.choice(["residential", "primary", "service", "tertiary", "pedestrian"]),
             **rnd.choice([{}, {"oneway": "yes"}, {"lanes": "3"}, {"width": "6 m"}, {"service": "driveway"}])}, course)
        for offset in (6, -5, 14):  # pavements, some of them leaving the road at the end
            beside = [(x + offset * rnd.uniform(0.8, 1), y + offset) for x, y in course[rnd.randint(0, 2):]]
            way({"highway": rnd.choice(["footway", "cycleway", "path"])}, beside + line(*beside[-1], 1.0, rnd.randint(0, 4)))
        way({"highway": "primary", "oneway": "yes"}, [(x + 11, y + 11) for x, y in course[::-1]])
    for tags in ({"barrier": "fence"}, {"railway": "rail"}, {"waterway": "stream"}, {"highway": "track"},
                 {"highway": "steps"}, {"power": "line"}, {"natural": "cliff"}, {"unknown": "thing"}, {"name": "x"}):
        for _ in range(8):
            way(tags, line(rnd.uniform(0, 4000), rnd.uniform(0, 4000), rnd.uniform(0, 6), rnd.randint(2, 40)))
    for _ in range(300):
        ring({"building": "yes", **rnd.choice([{}, {}, {"amenity": "place_of_worship"}])},
             rnd.uniform(0, 4000), rnd.uniform(0, 4000), rnd.uniform(4, 60), rnd.randint(3, 9))
    for tags in ({"natural": "water"}, {"landuse": "forest"}, {"landuse": "meadow"}, {"leisure": "pitch"}, {"building": "yes"},
                 {"highway": "pedestrian", "area": "yes"}):
        for corners in (5, 40, 400):
            ring(tags, rnd.uniform(0, 4000), rnd.uniform(0, 4000), corners * 3, corners)
            x, y = rnd.uniform(0, 4000), rnd.uniform(0, 4000)
            relations.append(({"type": "multipolygon", **tags},
                              [ring({}, x, y, corners * 3, corners), ring({}, x, y, corners, corners)],
                              [len(ways)]))
        half = [(x + math.cos(i / 9) * 700, y + math.sin(i / 9) * 700) for i in range(58)]
        first, second = way({}, half[:30]), way({}, half[30:])
        ways[first][1].append(ways[second][1][0])
        ways[second][1].append(ways[first][1][0])
        relations.append(({"type": "multipolygon", **tags}, [first, second]))
        relations.append(({"type": "multipolygon", **tags}, [way({}, half[5:20])]))   # not complete
    relations.append(({"type": "route", "route": "hiking"}, rnd.sample(sorted(ways), 25)))
    for tags in ({"natural": "peak"}, {"highway": "bus_stop"}, {"barrier": "gate"}, {"tourism": "viewpoint"}):
        for _ in range(10):
            number = rnd.randint(1, len(nodes))
            nodes[number] = (*nodes[number][:2], tags)
    for tags in ({"highway": "path", "sac_scale": "mountain_hiking"},
                 {"highway": "path", "sac_scale": "demanding_mountain_hiking"},
                 {"highway": "track", "sac_scale": "alpine_hiking"},
                 {"highway": "footway", "sac_scale": "alpine_hiking; demanding_alpine_hiking"},
                 {"highway": "path", "sac_scale": "difficult_alpine_hiking"},
                 {"highway": "via_ferrata"}, {"highway": "path", "via_ferrata_scale": "0", "sac_scale": "hiking"},
                 {"highway": "path", "ferrata": "no"}, {"highway": "path", "sport": "climbing;via_ferrata"},
                 {"highway": "path", "cai_scale": "EE"}, {"highway": "path", "cai_scale": "EE", "sac_scale": "mountain_hiking"},
                 {"highway": "path", "cai_scale": "EEA:PD"}, {"highway": "scramble"}, {"highway": "ladder"},
                 {"highway": "path", "sac_scale": "yes"}, {"highway": "proposed", "sac_scale": "alpine_hiking"}):
        way(tags, line(rnd.uniform(0, 4000), rnd.uniform(0, 4000), rnd.uniform(0, 6), rnd.randint(2, 40)))
        number = way(tags, line(rnd.uniform(0, 4000), rnd.uniform(0, 4000), rnd.uniform(0, 6), rnd.randint(2, 40)))
        relations.append(({"type": "route", "route": "hiking"}, [number]))
    members = [way(tags, line(rnd.uniform(0, 4000), rnd.uniform(0, 4000), rnd.uniform(0, 6), 9))
               for tags in ({"highway": "path"}, {}, {"highway": "track"}, {"highway": "service"})]
    relations.append(({"type": "route", "route": "hiking"}, members[:1]))
    relations.append(({"type": "route", "route": "via_ferrata"}, members))
    return nodes, ways, relations


class ConvertTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.info, cls.tiles = convert()
        cls.shapes = all_shapes(cls.tiles)
        cls.home = tuple(int(v) for v in pm.to_tiles(518010000, 106010000))

    def of(self, kind):
        return [s for s in self.shapes if s[1] == kind]

    def test_path_reaches_every_tile_without_gaps(self):
        x, y = self.home
        pieces = {s[0]: list(s[3][2:]) for s in self.of(pm.PATH)}
        self.assertEqual(set(pieces), {(x, y), (x + 1, y), (x + 2, y)})
        self.assertEqual(pieces[x, y][2], 255)           # ends on the right border
        self.assertEqual(pieces[x + 1, y][0], 0)         # goes on at the left border
        self.assertEqual(pieces[x, y][3], pieces[x + 1, y][1])

    def test_position_inside_tile(self):
        shape = self.of(pm.PEAK)[0]
        # 0.002 of 0.005 degrees from the west and south borders
        self.assertEqual(list(shape[3][2:]), [102, 153])

    def test_building_has_each_corner_once(self):
        (_, _, count, data), = self.of(pm.BUILDING)
        corners = pm.corners_of(data)
        self.assertEqual(count, len(set(corners)) + 1)
        self.assertEqual(len(pm.without_spikes(corners)), 4)     # the rest divides the long walls
        # 51.8040 and 10.6010 are 0.0010 degrees from the north and west borders
        self.assertAlmostEqual(min(x for x, _ in corners), 51, delta=0.1)
        self.assertAlmostEqual(min(y for _, y in corners), 51, delta=0.1)
        self.assertAlmostEqual(max(y for _, y in corners), 0.0013 * 51000, delta=0.1)

    def test_big_buildings_come_first_and_keep_long_walls(self):
        def house(x, y, w, h):
            ring = [(x, y), (x + w, y), (x + w, y + h), (x, y + h)]
            return pm.pack_area(pm.BUILDING, 0, 0, [ring])

        small, big = house(0.1, 0.1, 0.02, 0.03), house(0.2, 0.2, 0.7, 0.6)
        tile = pm.biggest_first(small + big)
        self.assertEqual([s[2] for s in pm.shapes(tile)], [big, small])
        self.assertAlmostEqual(pm.twice_area(pm.corners_of(big)) / 2 / 255 ** 2, 0.42, places=2)
        self.assertTrue(covered(tile, 0.85 * 255, 0.75 * 255))

    def test_open_outline_becomes_a_line(self):
        self.assertFalse(self.of(pm.WOOD))
        self.assertEqual(len({s[0] for s in self.of(pm.AREA)}), 1)

    def test_only_open_green_land_is_filled(self):
        for tags, kind in (({"landuse": "farmland"}, pm.FIELD), ({"natural": "scrub"}, pm.FIELD), ({"leisure": "park"}, pm.FIELD),
                           ({"landuse": "industrial"}, pm.AREA), ({"leisure": "nature_reserve"}, pm.AREA),
                           ({"landuse": "forest", "leisure": "park"}, pm.WOOD)):
            self.assertEqual(pm.classify_way(tags), kind, tags)

    def test_hole_stays_empty_even_if_the_outer_way_has_tags(self):
        nodes = {i: (51.80 + y / 1000, 10.60 + x / 1000, {}) for i, (x, y) in enumerate(
            [(1, 1), (4, 1), (4, 4), (1, 4), (2, 2), (3, 2), (3, 3), (2, 3)], 1)}
        ways = {1: ({"natural": "wood"}, [1, 2, 3, 4, 1]), 2: ({}, [5, 6, 7, 8, 5])}
        _, tiles = convert(nodes, ways, [({"type": "multipolygon", "natural": "wood"}, [1, 2], [2])])
        (xy, tile), = tiles.items()
        self.assertEqual({kind for kind, _, _ in pm.shapes(tile)}, {pm.WOOD})
        self.assertFalse(covered(tile, 127, 127))
        for x, y in ((75, 75), (127, 75), (180, 127), (127, 180), (75, 127)):
            self.assertTrue(covered(tile, x, y), (x, y))

    def test_points_of_interest(self):
        self.assertEqual(len(self.of(pm.PEAK)), 1)
        self.assertEqual(len(self.of(pm.SIGN)), 1)
        self.assertEqual(len([s for s in self.shapes if s[1] >= 64]), 2)

    def test_relations_give_ways_their_meaning(self):
        self.assertTrue(self.of(pm.WATER_AREA))
        self.assertTrue(self.of(pm.TRAIL))
        self.assertFalse(self.of(pm.TRACK))              # shown as marked trail instead

    def test_blacklist_keeps_unknown_tags_only(self):
        self.assertEqual(len(self.of(pm.OTHER)), 1)      # some_new_key, not addr or boundary

    def test_important_shapes_come_first(self):
        for tile in self.tiles.values():
            ranks = [pm.RANK[kind] for kind, _, _ in pm.shapes(tile)]
            self.assertEqual(ranks, sorted(ranks))

    def test_header(self):
        self.assertEqual(self.info["name"], "hill")
        self.assertEqual(self.info["osm_timestamp"], 1700000000)
        west, south, east, north = self.info["bbox"]
        self.assertTrue(west <= 10.601 <= east and south <= 51.801 <= north)

    def test_bbox_option(self):
        _, tiles = convert(NODES, WAYS, RELATIONS, "--bbox", "10.601,51.801,10.602,51.802")
        self.assertEqual(set(tiles), {self.home})

    def test_whitelist_option(self):
        _, tiles = convert(NODES, WAYS, RELATIONS, "--whitelist", "building")
        kinds = {s[1] for s in all_shapes(tiles)}
        self.assertIn(pm.BUILDING, kinds)
        self.assertFalse(kinds & {pm.PATH, pm.OTHER, pm.WATER_AREA})

    def test_unsorted_nodes_are_refused(self):
        store = pm.NodeStore(None)
        store.add([5, 6], [0, 0], [0, 0])
        with self.assertRaises(SystemExit):
            store.add([6, 7], [0, 0], [0, 0])


class GeometryTest(unittest.TestCase):
    def test_simplify(self):
        line = [(0, 0), (50, 1), (100, 0), (100, 100)]
        self.assertEqual(pm.simplify(line, 5), [0, 2, 3])
        square = [(0, 0), (0, 20), (20, 20), (20, 0), (0, 0)]
        self.assertEqual(pm.simplify(square, 5), [0, 1, 2, 3, 4])

    def test_long_lines_are_split_and_joined(self):
        points = [(i / 1000, (i % 2) / 2) for i in range(600)]
        parts = list(pm.shapes(pm.pack_shape(pm.PATH, 0, 0, points)))
        self.assertEqual([n for _, n, _ in parts], [255, 255, 92])
        for a, b in zip(parts, parts[1:]):
            self.assertEqual(a[2][-2:], b[2][2:4])

    def test_diagonal_through_corner_region(self):
        pieces = list(pm.cut_into_tiles([(0.5, 0.4), (2.5, 2.4)]))
        self.assertEqual([p[:2] for p in pieces], [(0, 0), (1, 0), (1, 1), (2, 1), (2, 2)])
        for a, b in zip(pieces, pieces[1:]):
            self.assertAlmostEqual(a[2][-1][0], b[2][0][0])
            self.assertAlmostEqual(a[2][-1][1], b[2][0][1])

    def test_join_rings(self):
        lines = [[1, 2, 3], [5, 4, 3], [5, 6, 1], [10, 11], [12, 11], [20, 21, 22, 20]]
        rings, rest = pm.join_rings(lines)
        self.assertEqual(sorted(len(r) for r in rings), [4, 7])
        self.assertEqual([sorted(r) for r in rest], [[10, 11, 12]])

    def test_solid_areas_with_holes_keep_their_shape(self):
        rnd = random.Random(1)

        def star(x, y, size, n, sign):
            ring = [(x + math.cos(a) * d, y + math.sin(a) * d) for a, d in
                    ((sign * i * 2 * math.pi / n, size * rnd.uniform(0.6, 1)) for i in range(n))]
            return ring

        for kind in (pm.WOOD, pm.BUILDING):
            with self.subTest(kind):
                self.check_solid(kind, star, rnd)

    def check_solid(self, kind, star, rnd):
        rings = [star(3.2, 3.3, 2.9, 900, 1), star(2.4, 2.5, 0.7, 40, -1), star(4.3, 3.6, 0.4, 90, -1)]
        tiles = {}
        for x, y, part in pm.cut_area_into_tiles(rings):
            self.assertNotIn((x, y), tiles)
            tiles[x, y] = pm.pack_area(kind, x, y, part)
            for _, count, _ in pm.shapes(tiles[x, y]):
                self.assertLessEqual(count, pm.MAX_CORNERS + 1)
        wrong = 0
        for _ in range(4000):
            x, y = rnd.uniform(0, 7), rnd.uniform(0, 7)
            tx, ty = int(x), int(y)
            want = sum(inside(ring, x, y) for ring in rings) != 0
            wrong += want != covered(tiles.get((tx, ty), b""), (x - tx) * 255, (y - ty) * 255)
        self.assertLess(wrong, 40)      # only points right at an edge, because of the rounding

    def test_cycle_paths(self):
        for tags, kind in (({"highway": "cycleway"}, pm.CYCLEWAY),
                           ({"highway": "cycleway", "foot": "designated"}, pm.PATH),
                           ({"highway": "path", "bicycle": "designated", "foot": "no"}, pm.CYCLEWAY),
                           ({"highway": "path", "bicycle": "designated", "foot": "designated"}, pm.PATH),
                           ({"highway": "footway"}, pm.PATH)):
            self.assertEqual(pm.classify_way(tags), kind, tags)

    def test_difficult_paths(self):
        path = {"highway": "path"}
        for tags, kind in ((path, None), ({**path, "sac_scale": "strolling"}, None),
                           ({**path, "sac_scale": "mountain_hiking"}, None), ({**path, "sac_scale": "unknown"}, None),
                           ({**path, "sac_scale": "demanding_mountain_hiking"}, pm.DIFFICULT),
                           ({**path, "sac_scale": "alpine_hiking"}, pm.ALPINE),
                           ({**path, "sac_scale": "demanding_mountain_hiking;alpine_hiking"}, pm.ALPINE),
                           ({**path, "sac_scale": "demanding_alpine_hiking"}, pm.EXTREME),
                           ({**path, "sac_scale": "difficult_alpine_hiking"}, pm.EXTREME),
                           ({**path, "cai_scale": "EE"}, pm.DIFFICULT), ({**path, "cai_scale": "EEA"}, pm.FERRATA),
                           ({**path, "cai_scale": "EE", "sac_scale": "mountain_hiking"}, None),
                           ({**path, "ferrata": "yes"}, pm.FERRATA), ({**path, "via_ferrata": "no"}, None),
                           ({**path, "via_ferrata_scale": "1", "sac_scale": "alpine_hiking"}, pm.FERRATA),
                           ({"highway": "scramble"}, pm.ALPINE), ({"highway": "ladder"}, None),
                           ({"highway": "via_ferrata"}, pm.FERRATA)):
            self.assertEqual(pm.difficulty(tags), kind, tags)

    def test_difficulty_counts_more_than_a_marked_trail(self):
        def kinds(tags, *routes):
            _, tiles = convert(NODES, {100: (tags, [1, 2])},
                               [({"type": "route", "route": route}, [100]) for route in routes])
            return {shape[1] for shape in all_shapes(tiles) if shape[1] < 64}

        alpine = {"highway": "path", "sac_scale": "alpine_hiking"}
        self.assertEqual(kinds(alpine), {pm.ALPINE})
        self.assertEqual(kinds(alpine, "hiking"), {pm.ALPINE})
        self.assertEqual(kinds({"highway": "path"}, "hiking", "via_ferrata"), {pm.FERRATA})
        self.assertEqual(kinds({}, "via_ferrata"), {pm.FERRATA})
        self.assertEqual(kinds({"highway": "track"}, "via_ferrata"), {pm.TRACK})
        self.assertEqual(kinds({"highway": "proposed", "sac_scale": "alpine_hiking"}), {pm.OTHER})

    def test_road_swallows_what_runs_beside_it(self):
        def at(east, north):        # metres to 1e-7 degrees
            return (round(520000000 + north / pm.METRES_PER_DEG * 1e7),
                    round(100000000 + east / pm.METRES_PER_DEG / math.cos(math.radians(52)) * 1e7))

        def line(*points):
            return [at(*p) for p in points]

        roads = pm.Roads(520000000)
        roads.add(pm.ROAD_MINOR, {"highway": "residential"}, line((0, 0), (400, 0)))
        roads.add(pm.ROAD_MAJOR, {"oneway": "yes", "lanes": "2"}, line((0, 500), (400, 500)))
        roads.add(pm.ROAD_MAJOR, {"oneway": "yes", "lanes": "2"}, line((400, 512), (0, 512)))
        roads.add(pm.ROAD_MINOR, {"highway": "residential"}, line((0, 900), (400, 900)))

        def left(kind, *points):
            return roads.without_roadside(kind, line(*points))

        self.assertEqual(left(pm.PATH, (0, 6), (400, 6)), [])
        self.assertEqual(left(pm.CYCLEWAY, (0, -5), (400, -5)), [])
        self.assertEqual(len(left(pm.PATH, (0, 30), (400, 30))), 1)
        self.assertEqual(left(pm.FENCE, (0, 10), (400, 10)), [line((0, 10), (400, 10))])
        # Beside the road at first, then into the field.
        part, = left(pm.PATH, (0, 6), (200, 6), (200, 100))
        self.assertLess(part[0][0], at(0, 20)[0])
        self.assertEqual(part[-1], at(200, 100))
        # Across the road: only the part on the road itself goes missing, and it is too short for that.
        self.assertEqual(len(left(pm.PATH, (100, -60), (100, 60))), 1)

        # Meets the road at a flat angle, and still reaches it.
        part, = left(pm.PATH, (0, 100), (380, 0))
        self.assertEqual(part[-1], at(380, 0))

        kinds = [kind for kind, _ in roads.finished()]
        self.assertEqual(kinds, [pm.MINOR_WIDE, pm.MAJOR_MEDIUM, pm.MAJOR_MEDIUM, pm.MINOR_MEDIUM])

    def test_south_west_of_zero(self):
        self.assertEqual(tuple(int(v) for v in pm.to_tiles(-10000, -10000)), (35999, 18000))


if __name__ == "__main__":
    if "--write-sample" in sys.argv:        # refreshes the samples used by the Android tests
        info, tiles = convert()
        info["created"] = 0
        folder = os.path.join(os.path.dirname(__file__), "../../Android/app/src/test/resources")
        os.makedirs(folder, exist_ok=True)
        pm.write_map(os.path.join(folder, "hill.nwgmap"), tiles, info)
        sample = town()
        with open(os.path.join(folder, "town.osm.pbf"), "wb") as f:
            f.write(make_pbf(*sample))
        info, tiles = convert(*sample)
        info["created"] = 0
        pm.write_map(os.path.join(folder, "town.nwgmap"), tiles, info)
    else:
        unittest.main()
