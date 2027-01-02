#!/usr/bin/env python3
"""Turn an OpenStreetMap extract (.osm.pbf) into a small .nwgmap file.

    python3 tools/prepare_map.py region.osm.pbf
    python3 tools/prepare_map.py region.osm.pbf small.nwgmap --bbox west,south,east,north

Download extracts from https://download.geofabrik.de (regions) or
https://download.bbbike.org/osm/bbbike (cities), then copy the .nwgmap file into
the map folder on the phone. Only the Python standard library is needed.

The file already holds the tiles exactly as the watch draws them, so the phone
only looks tiles up and passes them on. docs/FORMATS.md describes the format.

Steps, each announced while it runs:

  1 READ      Stream the PBF. Node positions go to a temporary file, so memory
              use stays low. Tagged nodes become points of interest, and
              relations pass their tags on to their member ways.
  2 FILTER    Drop ways that carry nothing but blacklisted tags.
  3 CLASSIFY  Reduce all tags of a way to one class: path, track, water, ...
              Roads swallow the pavements, cycle paths and fences beside them
              and become one band, about as wide as in reality.
  4 SIMPLIFY  Remove points that change a line by less than --eps-m metres.
  5 TILE      Cut lines at the borders of 0.005 degree tiles and round each
              point to a 255 x 255 grid inside its tile (about 2 m). Lakes,
              forests and buildings are cut into solid pieces the same way.
              Buildings keep their shape: 1 m tolerance and a grid of 0.3 m.
  6 COMPRESS  Sort each tile by importance, pack 16 x 16 tiles into a block and
              compress every block with zlib.
  7 VERIFY    Read the finished file back and compare the counts.
"""

import argparse
import json
import math
import mmap
import os
import struct
import sys
import tempfile
import time
import zlib
from array import array
from bisect import bisect_left
from collections import Counter
from itertools import accumulate

MAGIC = b"NWGMAP7\n"
TILES_PER_DEG = 200          # tile size 0.005 degrees
GRID = 255                   # coordinates inside a tile are 0..255
BLOCK = 16                   # a block holds BLOCK x BLOCK tiles
FINE = 8                     # buildings use 8 steps for each step of the grid
MAX_JUMP = 127               # largest step between two corners of a building
BUILDING_EPS_M = 1.0
ROAD_EPS_M = 2.5             # a wide band must not run into the houses
MAX_CORNERS = 60             # the watch fills polygons of up to 64 points
INDEX_ENTRY = struct.Struct(">HHQII")   # block x, block y, offset, packed size, raw size
METRES_PER_DEG = 111320.0

# ------------------------------------------------------------------ classes

ROUTE = 1                    # reserved: the phone adds the planned route
TRAIL, PATH, TRACK, ROAD_MINOR, ROAD_MAJOR = 2, 3, 4, 5, 6
WATER, WATER_AREA, RAIL, BARRIER, WOOD = 7, 8, 9, 10, 11
AREA, POWER, BUILDING, OTHER, CYCLEWAY = 12, 13, 14, 15, 16
MINOR_MEDIUM, MINOR_WIDE, MAJOR_MEDIUM, MAJOR_WIDE, FENCE, DRIVEWAY, SQUARE = 17, 18, 19, 20, 21, 22, 23
DIFFICULT, ALPINE, EXTREME, FERRATA = 24, 25, 26, 27     # T3, T4, T5 and T6, via ferrata
FIELD = 28
PEAK, HUT, DRINK, VIEW, SIGN, CAMP, PARKING, LANDMARK, CAVE, STOP, GATE = range(64, 75)

# Drawn solid. Where the outline is not complete, a line of the other class is drawn instead.
SOLID = {WATER_AREA: WATER, WOOD: AREA, FIELD: AREA, BUILDING: OTHER, SQUARE: PATH}

# Roads come in three widths, given here in metres.
ROAD_WIDTHS = {ROAD_MINOR: [(4, ROAD_MINOR), (8, MINOR_MEDIUM), (13, MINOR_WIDE)],
               DRIVEWAY: [(4, DRIVEWAY)],
               ROAD_MAJOR: [(9, ROAD_MAJOR), (14, MAJOR_MEDIUM), (21, MAJOR_WIDE)]}
ROADS = {kind for widths in ROAD_WIDTHS.values() for _, kind in widths}

CLASS_NAMES = {
    TRAIL: "marked trail", PATH: "path", TRACK: "track", ROAD_MINOR: "minor road",
    ROAD_MAJOR: "major road", WATER: "stream/river", WATER_AREA: "lake",
    RAIL: "railway/lift", BARRIER: "cliff/barrier", WOOD: "forest",
    FIELD: "field/meadow", AREA: "other area", POWER: "power line", BUILDING: "building", OTHER: "other",
    CYCLEWAY: "cycle path", FENCE: "fence/hedge/wall", DRIVEWAY: "driveway/parking aisle",
    SQUARE: "square",
    DIFFICULT: "difficult, T3", ALPINE: "difficult, T4", EXTREME: "difficult, T5/6", FERRATA: "via ferrata",
    MINOR_MEDIUM: "minor road, 8 m", MINOR_WIDE: "minor road, 13 m",
    MAJOR_MEDIUM: "major road, 14 m", MAJOR_WIDE: "major road, 21 m",
    PEAK: "peak/saddle", HUT: "hut/shelter", DRINK: "water source", VIEW: "viewpoint",
    SIGN: "guidepost/info", CAMP: "camp site", PARKING: "parking", LANDMARK: "landmark",
    CAVE: "cave", STOP: "bus/train stop", GATE: "gate/stile",
}

# Most important first. If a tile is too big for one message, the end is cut off.
PRIORITY = ([FERRATA, EXTREME, ALPINE, DIFFICULT, TRAIL] + list(range(PEAK, GATE + 1)) +
            [PATH, TRACK, CYCLEWAY, ROAD_MINOR, MINOR_MEDIUM, MINOR_WIDE, ROAD_MAJOR, MAJOR_MEDIUM,
             MAJOR_WIDE, SQUARE, WATER, WATER_AREA, WOOD, RAIL, BARRIER, POWER, FIELD, BUILDING, AREA,
             DRIVEWAY, FENCE, OTHER])
RANK = {c: i for i, c in enumerate(PRIORITY)}

# Open green land. Other areas stay outlines, because they say little about the terrain or lie on top of others.
FIELD_TAGS = {
    "landuse": {"farmland", "farm", "meadow", "grass", "orchard", "vineyard", "village_green", "recreation_ground",
                "plant_nursery", "allotments", "greenfield"},
    "natural": {"grassland", "meadow", "heath", "scrub", "shrubbery", "fell", "tundra"},
    "leisure": {"park", "garden", "common", "golf_course"},
}

PATH_VALUES = {"path", "footway", "steps", "bridleway", "via_ferrata", "ladder", "scramble", "demanding_path"}
MAJOR_VALUES = {"motorway", "trunk", "primary", "secondary", "tertiary",
                "motorway_link", "trunk_link", "primary_link", "secondary_link",
                "tertiary_link"}
HIKING_ROUTES = {"hiking", "foot", "walking"}
FERRATA_ROUTES = {"via_ferrata", "ferrata"}

# The hiking scale of the Swiss Alpine Club. T1 and T2 are not marked, just like ways without a rating.
SAC_SCALE = {"demanding_mountain_hiking": DIFFICULT, "alpine_hiking": ALPINE,
             "demanding_alpine_hiking": EXTREME, "difficult_alpine_hiking": EXTREME,
             "T3": DIFFICULT, "T4": ALPINE, "T5": EXTREME, "T6": EXTREME}
FERRATA_KEYS = ("via_ferrata_scale", "via_ferrata", "ferrata")

POI_TAGS = {
    "natural": {"peak": PEAK, "saddle": PEAK, "volcano": PEAK, "spring": DRINK,
                "cave_entrance": CAVE, "rock": LANDMARK, "stone": LANDMARK},
    "mountain_pass": {"yes": PEAK},
    "tourism": {"alpine_hut": HUT, "wilderness_hut": HUT, "viewpoint": VIEW,
                "information": SIGN, "camp_site": CAMP},
    "amenity": {"shelter": HUT, "drinking_water": DRINK, "parking": PARKING,
                "place_of_worship": LANDMARK},
    "man_made": {"cairn": LANDMARK, "cross": LANDMARK, "tower": LANDMARK,
                 "lighthouse": LANDMARK, "mast": LANDMARK},
    "historic": {"castle": LANDMARK, "ruins": LANDMARK, "wayside_cross": LANDMARK,
                 "wayside_shrine": LANDMARK, "memorial": LANDMARK, "monument": LANDMARK},
    "highway": {"bus_stop": STOP, "trailhead": SIGN},
    "railway": {"station": STOP, "halt": STOP, "tram_stop": STOP},
    "barrier": {"gate": GATE, "stile": GATE, "kissing_gate": GATE, "lift_gate": GATE},
}

# Cities have hundreds of these, and you cannot see them from a distance.
SMALL_MEMORIALS = {"stolperstein", "plaque", "blue_plaque"}

# key, key=value, or prefix:* . A way is kept if any of its tags is not listed.
DEFAULT_BLACKLIST = [
    # descriptions that say nothing about what the way is
    "addr:*", "name", "name:*", "alt_name", "old_name", "short_name", "official_name",
    "ref", "ref:*", "source", "source:*", "note", "note:*", "fixme", "FIXME",
    "description", "comment", "created_by", "check_date", "check_date:*", "survey:date",
    "website", "phone", "email", "url", "contact:*", "opening_hours", "wheelchair",
    "wikidata", "wikipedia", "image", "mapillary", "operator", "operator:*", "currency:*",
    "payment:*", "start_date", "access", "surface", "layer", "level", "type", "area",
    "height", "ele", "width", "lit", "maxspeed", "oneway", "material", "colour",
    # things you cannot see in the terrain
    "boundary", "admin_level", "border_type", "place", "indoor", "building:part",
    "roof:*", "building:*", "disused:*", "abandoned:*", "razed:*", "demolished:*",
    "removed:*", "proposed:*", "construction:*", "man_made=pipeline", "power=cable",
    "highway=proposed", "highway=construction", "highway=razed", "highway=abandoned",
    "railway=abandoned", "railway=razed", "railway=proposed", "railway=construction",
    "landuse=residential", "tunnel=culvert",
]
WHITELIST = ["highway", "building", "landuse", "natural", "waterway", "leisure",
             "railway", "man_made", "aeroway", "aerialway", "barrier", "power",
             "tourism", "historic", "amenity"]


class TagFilter:
    """Decides which tags count. Everything else about a way is ignored."""

    def __init__(self, entries, whitelist=False):
        self.whitelist = whitelist
        self.exact = {e for e in entries if not e.endswith("*")}
        self.prefixes = tuple(e[:-1] for e in entries if e.endswith("*"))
        self.cache = {}

    def useful(self, key, value):
        hit = self.cache.get(key)
        if hit is None:
            hit = key in self.exact or bool(self.prefixes and key.startswith(self.prefixes))
            self.cache[key] = hit
        listed = hit or key + "=" + value in self.exact
        return listed == self.whitelist

    def apply(self, tags):
        return {k: v for k, v in tags.items() if self.useful(k, v)}


def is_out_of_sight(tags):
    """Railways in tunnels and ways inside of buildings."""
    if "railway" in tags:
        return tags.get("tunnel") == "yes" or tags["railway"] == "subway"
    return tags.get("highway") == "corridor" or "highway" in tags and tags.get("indoor") == "yes"


def is_square(tags, closed):
    """Areas for pedestrians. They look like a closed way around the area."""
    return closed and (tags.get("highway") == "pedestrian" and tags.get("area") != "no"
                       or tags.get("highway") in ("footway", "service") and tags.get("area") == "yes")


def classify_way(tags):
    """Class of a way from its useful tags."""
    highway = tags.get("highway")
    if highway:
        # Paths for bicycles and people alike stay paths.
        if highway == "cycleway" or (highway == "path" and tags.get("bicycle") == "designated"
                                     and tags.get("foot") == "no"):
            return PATH if tags.get("foot") in ("yes", "designated") else CYCLEWAY
        if highway in PATH_VALUES:
            return PATH
        if highway == "track":
            return TRACK
        if tags.get("service") in ("driveway", "parking_aisle", "drive-through"):
            return DRIVEWAY
        return ROAD_MAJOR if highway in MAJOR_VALUES else ROAD_MINOR
    if "building" in tags:
        return BUILDING
    natural, landuse = tags.get("natural"), tags.get("landuse")
    waterway = tags.get("waterway")
    if (natural in ("water", "coastline", "bay") or waterway in ("riverbank", "dock")
            or landuse in ("reservoir", "basin")):
        return WATER_AREA
    if waterway:
        return WATER
    if "railway" in tags or "aerialway" in tags:
        # Only the main tracks, because a station has dozens.
        return OTHER if "service" in tags or tags.get("railway") == "platform" else RAIL
    if natural == "wood" or landuse == "forest":
        return WOOD
    if natural in ("cliff", "ridge", "arete"):
        return BARRIER
    if natural == "tree_row" or "barrier" in tags:
        return FENCE
    if "power" in tags:
        return POWER
    if any(tags.get(key) in values for key, values in FIELD_TAGS.items()):
        return FIELD
    if natural or landuse or "leisure" in tags:
        return AREA
    return OTHER


def difficulty(tags):
    """Class of a way that is a via ferrata or rated T3 or more, otherwise None. No rating does not mean easy."""
    cai = tags.get("cai_scale", "")         # the scale of the Italian Alpine Club
    if (tags.get("highway") == "via_ferrata" or "via_ferrata" in tags.get("sport", "").split(";")
            or cai.startswith("EEA") or any(tags.get(key, "no") != "no" for key in FERRATA_KEYS)):
        return FERRATA
    found = [SAC_SCALE[v.strip()] for v in tags.get("sac_scale", "").split(";") if v.strip() in SAC_SCALE]
    if tags.get("highway") in ("scramble", "demanding_path"):      # beyond walking, and rarely rated
        found.append(ALPINE)
    if not found and "sac_scale" not in tags and cai == "EE":
        return DIFFICULT
    return max(found, default=None)


def area_class(tags):
    """Class of an area made of several ways."""
    return SQUARE if tags.get("highway") in ("pedestrian", "footway") else classify_way(tags)


def classify_poi(tags):
    """Class of a point of interest, or None."""
    if tags.get("memorial") in SMALL_MEMORIALS:
        return None
    for key, values in POI_TAGS.items():
        value = tags.get(key)
        if value is not None and value in values:
            return values[value]
    return None

# ----------------------------------------------------------- reading the PBF


def read_varint(buf, pos):
    result = shift = 0
    while True:
        b = buf[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if b < 128:
            return result, pos
        shift += 7


def fields(buf):
    """Yield (field number, value) of a protobuf message."""
    pos, end = 0, len(buf)
    while pos < end:
        tag, pos = read_varint(buf, pos)
        wire = tag & 7
        if wire == 0:
            value, pos = read_varint(buf, pos)
        elif wire == 2:
            size, pos = read_varint(buf, pos)
            value = buf[pos:pos + size]
            pos += size
        elif wire == 5:
            value, pos = buf[pos:pos + 4], pos + 4
        elif wire == 1:
            value, pos = buf[pos:pos + 8], pos + 8
        else:
            raise ValueError("damaged PBF: wire type %d" % wire)
        yield tag >> 3, value


def unsigned(buf):
    """Decode a packed list of varints."""
    out = []
    value = shift = 0
    for b in buf:
        if b < 128:
            out.append(value | b << shift)
            value = shift = 0
        else:
            value |= (b & 127) << shift
            shift += 7
    return out


def signed(v):
    return (v >> 1) ^ -(v & 1)


def deltas(buf):
    """Decode a packed list of delta-coded signed varints."""
    return list(accumulate((v >> 1) ^ -(v & 1) for v in unsigned(buf)))


def pbf_blobs(data):
    """Yield (type, content) for every blob in the file."""
    pos = 0
    while pos < len(data):
        size, = struct.unpack_from(">I", data, pos)
        pos += 4
        head = dict(fields(data[pos:pos + size]))
        pos += size
        blob = dict(fields(data[pos:pos + head[3]]))
        pos += head[3]
        if 3 in blob:
            content = zlib.decompress(blob[3])
        elif 1 in blob:
            content = blob[1]
        else:
            raise SystemExit("This PBF uses a compression other than zlib. "
                             "Convert it with: osmium cat in.osm.pbf -o out.osm.pbf")
        yield head[1].decode(), content


class Primitives:
    """One decoded data block of the PBF."""

    def __init__(self, content):
        self.groups = []
        self.granularity, self.lat_offset, self.lon_offset = 100, 0, 0
        strings = b""
        for number, value in fields(content):
            if number == 1:
                strings = value
            elif number == 2:
                self.groups.append(value)
            elif number == 17:
                self.granularity = value
            elif number == 19:      # int64, negative values are two's complement
                self.lat_offset = value - (1 << 64) if value >> 63 else value
            elif number == 20:
                self.lon_offset = value - (1 << 64) if value >> 63 else value
        self.strings = [v.decode("utf-8", "replace") for n, v in fields(strings) if n == 1]

    def lat(self, raw):
        return (self.lat_offset + self.granularity * raw) // 100     # 1e-7 degrees

    def lon(self, raw):
        return (self.lon_offset + self.granularity * raw) // 100

    def tags(self, keys, values):
        s = self.strings
        return {s[k]: s[v] for k, v in zip(unsigned(keys), unsigned(values))}

    def nodes(self):
        """Yield (ids, lats, lons, [(position in list, tags)])."""
        for group in self.groups:
            plain = []
            for number, value in fields(group):
                if number == 1:
                    f = dict(fields(value))
                    plain.append((signed(f[1]), self.lat(signed(f[8])), self.lon(signed(f[9])),
                                  self.tags(f.get(2, b""), f.get(3, b""))))
                elif number == 2:
                    f = dict(fields(value))
                    ids = deltas(f.get(1, b""))
                    lats = [self.lat(v) for v in deltas(f.get(8, b""))]
                    lons = [self.lon(v) for v in deltas(f.get(9, b""))]
                    yield ids, lats, lons, self._dense_tags(f.get(10, b""))
            if plain:
                ids, lats, lons, tags = zip(*plain)
                yield ids, lats, lons, [(i, t) for i, t in enumerate(tags) if t]

    def _dense_tags(self, packed):
        s, out, node, tags = self.strings, [], 0, {}
        it = iter(unsigned(packed))
        for k in it:
            if k == 0:
                if tags:
                    out.append((node, tags))
                    tags = {}
                node += 1
            else:
                tags[s[k]] = s[next(it)]
        return out

    def ways(self):
        """Yield (id, tags, node ids)."""
        for group in self.groups:
            for number, value in fields(group):
                if number == 3:
                    f = dict(fields(value))
                    yield f[1], self.tags(f.get(2, b""), f.get(3, b"")), deltas(f.get(8, b""))

    def relations(self):
        """Yield (tags, [(id of member way, is it a hole)])."""
        for group in self.groups:
            for number, value in fields(group):
                if number == 4:
                    f = dict(fields(value))
                    kinds = unsigned(f.get(10, b""))
                    members = deltas(f.get(9, b""))
                    roles = unsigned(f.get(8, b""))
                    yield (self.tags(f.get(2, b""), f.get(3, b"")),
                           [(m, self.strings[role] == "inner")
                            for m, kind, role in zip(members, kinds, roles) if kind == 1])


class NodeStore:
    """Node positions in temporary files, looked up by binary search."""

    def __init__(self, folder):
        self.files = [tempfile.TemporaryFile(dir=folder) for _ in range(3)]
        self.last = None
        self.count = 0

    def add(self, ids, lats, lons):
        if not ids:
            return
        ids = array("q", ids)
        if (self.last is not None and ids[0] <= self.last) or any(
                a >= b for a, b in zip(ids, ids[1:])):
            raise SystemExit("The nodes in this PBF are not sorted. "
                             "Sort it with: osmium sort in.osm.pbf -o out.osm.pbf")
        self.last = ids[-1]
        self.count += len(ids)
        for f, column in zip(self.files, (ids, array("i", lats), array("i", lons))):
            column.tofile(f)

    def finish(self):
        self.maps = []
        for f, kind in zip(self.files, "qii"):
            f.flush()
            view = memoryview(b"")
            if self.count:
                view = memoryview(mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ))
            self.maps.append(view.cast(kind))

    def lookup(self, refs):
        """Positions of all nodes that exist, as (lat, lon) in 1e-7 degrees."""
        ids, lats, lons = self.maps
        out = []
        for ref in refs:
            i = bisect_left(ids, ref)
            if i < self.count and ids[i] == ref:
                out.append((lats[i], lons[i]))
        return out

# ----------------------------------------------------------------- geometry


def simplify(points, eps):
    """Douglas-Peucker on points in metres. Returns the indexes to keep."""
    n = len(points)
    if n < 3:
        return list(range(n))
    keep = bytearray(n)
    keep[0] = keep[-1] = 1
    limit = eps * eps
    stack = [(0, n - 1)]
    while stack:
        first, last = stack.pop()
        ax, ay = points[first]
        dx, dy = points[last][0] - ax, points[last][1] - ay
        length = dx * dx + dy * dy
        worst, index = limit, -1
        for i in range(first + 1, last):
            px, py = points[i][0] - ax, points[i][1] - ay
            if length:
                t = (px * dx + py * dy) / length
                t = 0.0 if t < 0 else 1.0 if t > 1 else t
                px -= t * dx
                py -= t * dy
            distance = px * px + py * py
            if distance > worst:
                worst, index = distance, i
        if index >= 0:
            keep[index] = 1
            stack.append((first, index))
            stack.append((index, last))
    return [i for i in range(n) if keep[i]]


def to_tiles(lat7, lon7):
    """1e-7 degrees to tile coordinates: x grows east, y grows south."""
    return ((lon7 + 1800000000) * TILES_PER_DEG / 1e7,
            (900000000 - lat7) * TILES_PER_DEG / 1e7)


def cut_into_tiles(points):
    """Split a line at tile borders. Yields (tile x, tile y, points in the tile)."""
    tile, piece = None, []
    for (x0, y0), (x1, y1) in zip(points, points[1:]):
        cuts = [0.0, 1.0]
        for a, b in ((x0, x1), (y0, y1)):
            low, high = (a, b) if a < b else (b, a)
            for line in range(math.floor(low) + 1, math.ceil(high)):
                cuts.append((line - a) / (b - a))
        cuts.sort()
        for t0, t1 in zip(cuts, cuts[1:]):
            if t1 <= t0:
                continue
            middle = (t0 + t1) / 2
            here = (math.floor(x0 + (x1 - x0) * middle), math.floor(y0 + (y1 - y0) * middle))
            if here != tile:
                if tile is not None:
                    yield tile[0], tile[1], piece
                tile = here
                piece = [(x0 + (x1 - x0) * t0, y0 + (y1 - y0) * t0)]
            piece.append((x0 + (x1 - x0) * t1, y0 + (y1 - y0) * t1))
    if tile is not None:
        yield tile[0], tile[1], piece


def pack_shape(kind, tx, ty, points):
    """Encode one line or point inside a tile: class, count, x, y, x, y, ..."""
    flat, last = [], None
    for x, y in points:
        p = (min(GRID, max(0, round((x - tx) * GRID))), min(GRID, max(0, round((y - ty) * GRID))))
        if p != last:
            flat.append(p)
            last = p
    if len(flat) < 2 and len(points) > 1:
        return b""
    out = bytearray()
    start = 0
    while True:
        part = flat[start:start + 255]
        out += bytes((kind, len(part)))
        for p in part:
            out += bytes(p)
        start += 254        # repeat one point so that a long line has no gap
        if start >= len(flat) - 1:
            return bytes(out)


def join_rings(lines):
    """Join lines that share end points. Returns (closed rings, lines left over)."""
    rings, rest, ends = [], [], {}
    for line in lines:
        if len(line) < 2:
            continue
        while line[0] != line[-1]:
            other = ends.get(line[0]) or ends.get(line[-1])
            if other is None:
                ends[line[0]] = ends[line[-1]] = line
                break
            del ends[other[0]], ends[other[-1]]
            if other[0] in (line[0], line[-1]):
                other = other[::-1]
            line = other + (line if other[-1] == line[0] else line[::-1])[1:]
        else:
            rings.append(line)
    seen = set()
    for line in ends.values():
        if id(line) not in seen:
            seen.add(id(line))
            rest.append(line)
    return rings, rest


def twice_area(ring):
    return sum(x0 * y1 - x1 * y0 for (x0, y0), (x1, y1) in zip(ring, ring[1:] + ring[:1]))


def without_spikes(ring):
    """Drop corners that lie on a straight line with their neighbours. This also removes the
    lines of no width that clip() leaves along a border."""
    out = []
    for p in ring:
        while out and (out[-1] == p or len(out) > 1 and collinear(out[-2], out[-1], p)):
            out.pop()
        out.append(p)
    while len(out) > 2:
        if out[-1] == out[0] or collinear(out[-2], out[-1], out[0]):
            out.pop()
        elif collinear(out[-1], out[0], out[1]):
            del out[0]
        else:
            return out
    return []


def collinear(a, b, c):
    return (b[0] - a[0]) * (c[1] - a[1]) == (b[1] - a[1]) * (c[0] - a[0])


def clip(ring, axis, border, low):
    """The part of a ring on one side of a border (Sutherland-Hodgman)."""
    out = []
    a = ring[-1]
    a_in = a[axis] <= border if low else a[axis] >= border
    for b in ring:
        b_in = b[axis] <= border if low else b[axis] >= border
        if a_in != b_in:
            # Always from the same end, so that neighbours get exactly the same point.
            p, q = (a, b) if a < b else (b, a)
            t = (border - p[axis]) / (q[axis] - p[axis])
            other = p[1 - axis] + (q[1 - axis] - p[1 - axis]) * t
            out.append((border, other) if axis == 0 else (other, border))
        if b_in:
            out.append(b)
        a, a_in = b, b_in
    return without_spikes(out)


def cut_area_into_tiles(rings):
    """Yields (tile x, tile y, rings in the tile). Halves the area until it is one tile."""
    stack = [rings]
    while stack:
        rings = stack.pop()
        if not rings:
            continue
        xs = [p[0] for ring in rings for p in ring]
        ys = [p[1] for ring in rings for p in ring]
        x0, y0 = math.floor(min(xs)), math.floor(min(ys))
        x1, y1 = math.ceil(max(xs)), math.ceil(max(ys))
        if x1 - x0 <= 1 and y1 - y0 <= 1:
            yield x0, y0, rings
            continue
        axis = 0 if x1 - x0 > y1 - y0 else 1
        border = (x0 + x1) // 2 if axis == 0 else (y0 + y1) // 2
        for low in (True, False):
            stack.append([part for part in (clip(ring, axis, border, low) for ring in rings) if part])


def with_holes(rings):
    """Join rings to one, going to each hole and back on the same line."""
    whole = rings[0]
    for ring in rings[1:]:
        _, i, j = min(((a[0] - b[0]) ** 2 + (a[1] - b[1]) ** 2, i, j)
                      for i, a in enumerate(whole) for j, b in enumerate(ring))
        whole = whole[:i + 1] + ring[j:] + ring[:j + 1] + whole[i:]
    return whole


def pack_area(kind, tx, ty, rings):
    """Encode the solid part of a tile. Outer rings turn one way and holes the other."""
    grid = GRID * FINE if kind == BUILDING else GRID
    rounded = []
    for ring in rings:
        ring = without_spikes([(min(grid, max(0, round((x - tx) * grid))),
                                min(grid, max(0, round((y - ty) * grid)))) for x, y in ring])
        if ring:
            rounded.append(ring)
    outer = [ring for ring in rounded if twice_area(ring) > 0]
    if len(outer) < len(rounded):
        if sum(map(twice_area, rounded)) <= 0:
            return b""              # nothing but a hole
        rounded.sort(key=twice_area, reverse=True)
        outer = [with_holes(rounded)]
    out = bytearray()
    while outer:
        ring = outer.pop()
        corners = with_short_steps(ring) if kind == BUILDING else ring
        if len(corners) > MAX_CORNERS:
            xs, ys = [p[0] for p in ring], [p[1] for p in ring]
            axis = 0 if max(xs) - min(xs) > max(ys) - min(ys) else 1
            values = ys if axis else xs
            if max(values) - min(values) < 2:
                continue            # too small to halve and to see
            middle = (max(values) + min(values)) // 2
            for low in (True, False):
                part = clip(ring, axis, middle, low)
                part = without_spikes([(round(x), round(y)) for x, y in part])
                if part:
                    outer.append(part)
        elif kind == BUILDING:
            out += bytes((kind, len(corners) + 1)) + struct.pack(">HH", *corners[0])
            for (x0, y0), (x1, y1) in zip(corners, corners[1:]):
                out += struct.pack("bb", x1 - x0, y1 - y0)
        else:
            out += bytes((kind, len(ring)))
            for p in ring:
                out += bytes(p)
    return bytes(out)


def with_short_steps(ring):
    """Add points on long walls, because a step between two corners has to fit in a byte."""
    out = [ring[0]]
    for (x0, y0), (x1, y1) in zip(ring, ring[1:]):
        n = -(-max(abs(x1 - x0), abs(y1 - y0)) // MAX_JUMP)
        out += [(x0 + (x1 - x0) * i // n, y0 + (y1 - y0) * i // n) for i in range(1, n + 1)]
    return out


def corners_of(shape):
    """The points of a packed shape, on the grid 0..255."""
    if shape[0] != BUILDING:
        return [(shape[i], shape[i + 1]) for i in range(2, len(shape), 2)]
    x, y = struct.unpack_from(">HH", shape, 2)
    out = [(x / FINE, y / FINE)]
    for dx, dy in struct.iter_unpack("bb", shape[6:]):
        x, y = x + dx, y + dy
        out.append((x / FINE, y / FINE))
    return out


def biggest_first(packed):
    """Sort areas, so that the smallest go missing if a tile is too big for the watch."""
    return b"".join(sorted((data for _, _, data in shapes(packed)),
                           key=lambda data: -twice_area(corners_of(data))))


def shapes(tile):
    """Iterate over (class, point count, bytes) of a packed tile."""
    pos = 0
    while pos < len(tile):
        end = pos + 2 + 2 * tile[pos + 1]
        if end > len(tile):
            raise ValueError("damaged tile")
        yield tile[pos], tile[pos + 1], tile[pos:end]
        pos = end

# ------------------------------------------------------------------- roads


class Roads:
    """Finds what runs along a road and belongs to it, so that all of it becomes one band."""

    CELL = 32.0                 # metres
    PARALLEL = math.cos(math.radians(30))
    BESIDE = {PATH: 9.0, CYCLEWAY: 9.0, FENCE: 3.0,
              RAIL: 0.0}            # metres from the edge of the road
    STEP = 12.0                 # a way is judged in pieces of this length
    SHORT = 25.0                # shorter parts follow their neighbours
    TWIN = 24.0                 # largest distance between the lanes of one road

    def __init__(self, lat7):
        self.scale_y = METRES_PER_DEG / 1e7
        self.scale_x = self.scale_y * math.cos(math.radians(lat7 / 1e7))
        self.roads = []         # [kind, tags, positions, half width]
        self.cells = {}
        self.beside = {}        # road -> [(distance to the right, length)] of what it swallowed

    def metres(self, positions):
        return [(lon * self.scale_x, lat * self.scale_y) for lat, lon in positions]

    def add(self, kind, tags, positions):
        number = len(self.roads)
        self.roads.append((kind, tags, positions, road_width(kind, tags) / 2))
        points = self.metres(positions)
        for a, b in zip(points, points[1:]):
            length = math.dist(a, b)
            if length:
                segment = (number, a, b, length)
                for cx in range(int(min(a[0], b[0]) // self.CELL), int(max(a[0], b[0]) // self.CELL) + 1):
                    for cy in range(int(min(a[1], b[1]) // self.CELL), int(max(a[1], b[1]) // self.CELL) + 1):
                        self.cells.setdefault((cx, cy), []).append(segment)

    def near(self, x, y):
        """Yields (road, distance to the right, direction) of the segments around a point."""
        cx, cy = int(x // self.CELL), int(y // self.CELL)
        for i in (cx - 1, cx, cx + 1):
            for j in (cy - 1, cy, cy + 1):
                for number, (ax, ay), (bx, by), length in self.cells.get((i, j), ()):
                    dx, dy = (bx - ax) / length, (by - ay) / length
                    along = (x - ax) * dx + (y - ay) * dy
                    if -2 <= along <= length + 2:
                        yield number, (x - ax) * dy - (y - ay) * dx, dx, dy

    def without_roadside(self, kind, positions):
        """The parts of a path or fence that do not belong to a road."""
        parts = []              # (start, end, length, swallowed, on the road itself)
        reach = self.BESIDE[kind]
        for p, q in zip(positions, positions[1:]):
            a, b = self.metres((p, q))
            length = math.dist(a, b)
            n = max(1, math.ceil(length / self.STEP))
            ends = [(p[0] + (q[0] - p[0]) * i / n, p[1] + (q[1] - p[1]) * i / n) for i in range(n + 1)]
            for i in range(n):
                t = (i + 0.5) / n
                x, y = a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t
                best = None
                for number, side, dx, dy in self.near(x, y):
                    distance = abs(side)
                    half = self.roads[number][3]
                    parallel = length and abs((b[0] - a[0]) * dx + (b[1] - a[1]) * dy) > self.PARALLEL * length
                    if distance < half + (reach if parallel else 1) and (best is None or distance < best[1]):
                        best = number, distance, parallel, side
                if best and best[2] and kind in (PATH, CYCLEWAY):
                    self.beside.setdefault(best[0], []).append((best[3], length / n))
                parts.append((ends[i], ends[i + 1], length / n, best is not None,
                              best is not None and best[1] < self.roads[best[0]][3] + 1))
        runs = []               # [swallowed, length, points]
        for start, end, length, swallowed, _ in parts:
            if not runs or runs[-1][0] != swallowed:
                runs.append([swallowed, 0.0, [start]])
            runs[-1][1] += length
            runs[-1][2].append(end)
        if len(runs) == 1 and not runs[0][0]:
            return [positions]
        # A path that meets a road runs beside it for a moment. It must still reach the road.
        for end, inner in ((0, 1), (-1, -2)):
            limit = 2 * self.SHORT if parts[end][4] else self.SHORT
            if len(runs) > 1 and runs[end][0] and runs[end][1] < limit and not runs[inner][0] \
                    and runs[inner][1] > self.SHORT:
                a, b = (runs[end], runs[inner]) if end == 0 else (runs[inner], runs[end])
                b[:] = [False, a[1] + b[1], a[2] + b[2][1:]]
                a[:] = b
                del runs[end]
        # A short gap between two pavements is a crossing or a bend around a bus stop.
        kept = [i for i, (swallowed, length, _) in enumerate(runs) if not swallowed
                and (length > self.SHORT or not 0 < i < len(runs) - 1)]
        lines = []
        for i in kept:
            if lines and lines[-1][0] == i - 2 and runs[i - 1][1] < self.SHORT:
                lines[-1][1].extend(runs[i - 1][2][1:] + runs[i][2][1:])
                lines[-1][0] = i
            else:
                lines.append([i, list(runs[i][2])])
        return [[(round(lat), round(lon)) for lat, lon in points] for _, points in lines]

    def finished(self):
        """Yields (class, positions) of every road, wide enough for all that belongs to it."""
        for number, (kind, tags, positions, half) in enumerate(self.roads):
            points = self.metres(positions)
            length = sum(math.dist(a, b) for a, b in zip(points, points[1:]))
            width = 2 * half
            sides = []
            for sign in (1, -1):
                beside = sorted(side * sign for side, _ in self.beside.get(number, ()) if side * sign > 0)
                covered = sum(part for side, part in self.beside.get(number, ()) if side * sign > 0)
                sides.append(max(half, beside[len(beside) // 2] + 1) if covered > 0.3 * length else half)
            width = max(width, sum(sides))
            if tags.get("oneway") == "yes":
                width = max(width, self.distance_to_twin(number, points) + 1)
            widths = ROAD_WIDTHS[kind]
            yield next((k for metres, k in widths if metres >= width - 1), widths[-1][1]), positions

    def distance_to_twin(self, number, points):
        """How far away the lanes in the other direction are, or 0."""
        found = []
        for a, b in zip(points, points[1:]):
            length = math.dist(a, b)
            if not length:
                continue
            found.append((min((abs(side) for other, side, dx, dy
                               in self.near((a[0] + b[0]) / 2, (a[1] + b[1]) / 2)
                               if other != number and abs(side) < self.TWIN
                               and self.roads[other][1].get("oneway") == "yes"
                               and self.roads[other][0] == self.roads[number][0]
                               and (b[0] - a[0]) * dx + (b[1] - a[1]) * dy < -self.PARALLEL * length),
                              default=0.0), length))
        found.sort()
        half = sum(length for _, length in found) / 2
        for distance, length in found:
            half -= length
            if half <= 0:
                return distance
        return 0.0


def road_width(kind, tags):
    """Width of the carriageway in metres."""
    try:
        return min(25.0, max(3.0, float(tags["width"].removesuffix("m"))))
    except (KeyError, ValueError):
        pass
    try:
        return min(25.0, max(1.0, float(tags["lanes"])) * 3.25)
    except (KeyError, ValueError):
        pass
    if kind == ROAD_MAJOR:
        return 4.5 if tags.get("oneway") == "yes" else 7.5
    if tags.get("highway") == "pedestrian":
        return 8.0
    return 3.5 if tags.get("highway") == "service" else 5.5

# ---------------------------------------------------------------- map files


def write_map(path, tiles, info):
    """tiles: {(x, y): packed shapes}"""
    blocks = {}
    for (x, y), data in tiles.items():
        blocks.setdefault((y // BLOCK, x // BLOCK), []).append(((y % BLOCK) * BLOCK + x % BLOCK, data))
    header = json.dumps(info, separators=(",", ":"), ensure_ascii=False).encode()
    offset = len(MAGIC) + 8 + len(header) + INDEX_ENTRY.size * len(blocks)
    index, bodies = bytearray(), []
    for (by, bx) in sorted(blocks):
        entries = sorted(blocks[by, bx])
        raw = struct.pack(">H", len(entries))
        raw += b"".join(struct.pack(">BI", i, len(d)) for i, d in entries)
        raw += b"".join(d for _, d in entries)
        packed = zlib.compress(raw, 9)
        index += INDEX_ENTRY.pack(bx, by, offset, len(packed), len(raw))
        offset += len(packed)
        bodies.append(packed)
    part = path + ".part"
    with open(part, "wb") as f:
        f.write(MAGIC + struct.pack(">I", len(header)) + header)
        f.write(struct.pack(">I", len(blocks)) + index)
        f.writelines(bodies)
    os.replace(part, path)


def read_map(path):
    """Returns (info, {(x, y): packed shapes})."""
    with open(path, "rb") as f:
        data = f.read()
    if not data.startswith(MAGIC):
        raise ValueError("not a map file")
    pos = len(MAGIC)
    size, = struct.unpack_from(">I", data, pos)
    info = json.loads(data[pos + 4:pos + 4 + size])
    pos += 4 + size
    count, = struct.unpack_from(">I", data, pos)
    pos += 4
    tiles = {}
    for i in range(count):
        bx, by, offset, packed, raw_size = INDEX_ENTRY.unpack_from(data, pos + i * INDEX_ENTRY.size)
        raw = zlib.decompress(data[offset:offset + packed])
        if len(raw) != raw_size:
            raise ValueError("damaged block")
        n, = struct.unpack_from(">H", raw, 0)
        body = 2 + 5 * n
        for j in range(n):
            local, length = struct.unpack_from(">BI", raw, 2 + 5 * j)
            tiles[bx * BLOCK + local % BLOCK, by * BLOCK + local // BLOCK] = raw[body:body + length]
            body += length
    return info, tiles

# ----------------------------------------------------------------- pipeline


class MapBuilder:
    def __init__(self, tag_filter, eps_m, bbox=None):
        self.filter = tag_filter
        self.eps = eps_m
        self.tiles = {}            # (x, y) -> {class: bytearray}
        self.counts = Counter()
        self.roads = None
        self.roadside = []         # (class, positions) of what may belong to a road
        self.limits = None
        if bbox:
            west, south, east, north = bbox
            x0, y0 = to_tiles(north * 1e7, west * 1e7)
            x1, y1 = to_tiles(south * 1e7, east * 1e7)
            self.limits = math.floor(x0), math.floor(y0), math.floor(x1), math.floor(y1)

    def _add(self, x, y, kind, data):
        if data and (self.limits is None or (self.limits[0] <= x <= self.limits[2]
                                             and self.limits[1] <= y <= self.limits[3])):
            self.tiles.setdefault((x, y), {}).setdefault(kind, bytearray()).extend(data)
            return True
        return False

    def add_poi(self, tags, lat7, lon7):
        kind = classify_poi(tags)
        if kind is not None:
            x, y = to_tiles(lat7, lon7)
            tx, ty = math.floor(x), math.floor(y)
            if self._add(tx, ty, kind, pack_shape(kind, tx, ty, [(x, y)])):
                self.counts[kind] += 1

    def add_way(self, tags, positions, on_trail=False, on_ferrata=False):
        useful = self.filter.apply(tags)
        if not useful and not on_trail and not on_ferrata or is_out_of_sight(tags):
            return
        if len(positions) < 2:
            return
        if is_square(tags, len(positions) > 3 and positions[0] == positions[-1]):
            self._add_solid(SQUARE, [positions], [])
            return
        kind = classify_way(useful) if useful else OTHER
        # The ways to and from a via ferrata may be in its relation too, but not as something that is just a path.
        hard = FERRATA if on_ferrata and kind in (PATH, OTHER) else difficulty(tags) if "highway" in useful else None
        if hard:                    # more important than being a marked trail
            kind, on_trail = hard, False
        if kind in ROAD_WIDTHS:
            if self.roads is None:
                self.roads = Roads(positions[0][0])
            self.roads.add(kind, tags, positions)
            if not on_trail:
                return
        if on_trail:
            kind = TRAIL
        elif kind in Roads.BESIDE and tags.get("highway") != "steps":
            if len(positions) > 3 and positions[0] == positions[-1]:
                self._add_middle(tags, positions)
            self.roadside.append((kind, positions))
            return
        if len(positions) > 3 and positions[0] == positions[-1]:
            self._add_middle(tags, positions)
            if kind in SOLID:
                self._add_solid(kind, [positions], [])
                return
        self._add_line(SOLID.get(kind, kind), positions)

    def add_area(self, tags, outer, inner):
        """Add a multipolygon with a solid class. outer and inner are lists of lines."""
        kind = area_class(self.filter.apply(tags))
        rings, rest = join_rings(outer)
        holes, _ = join_rings(inner)
        for line in rest:           # the extract holds only a part of it
            self._add_line(SOLID[kind], line)
        if rings:
            self._add_middle(tags, max(rings, key=len))
            self._add_solid(kind, rings, holes)

    def _add_middle(self, tags, ring):
        n = len(ring) - 1
        self.add_poi(tags, sum(p[0] for p in ring[1:]) // n, sum(p[1] for p in ring[1:]) // n)

    def _simplified(self, positions, eps):
        """Points in tile coordinates."""
        scale = METRES_PER_DEG / 1e7
        lon_scale = scale * math.cos(math.radians(positions[0][0] / 1e7))
        lat0, lon0 = positions[0]
        metres = [((lon - lon0) * lon_scale, (lat - lat0) * scale) for lat, lon in positions]
        line = [to_tiles(*positions[i]) for i in simplify(metres, eps)]
        # A ring of less than three corners is smaller than the tolerance.
        return [] if line[0] == line[-1] and len(line) < 4 else line

    def add_roads(self):
        """Call after the last way, because only then it is known what runs along which road."""
        for kind, positions in self.roadside:
            for part in self.roads.without_roadside(kind, positions) if self.roads else [positions]:
                self._add_line(kind, part)
        if self.roads:
            for kind, positions in self.roads.finished():
                self._add_line(kind, positions)
        self.roads, self.roadside = None, []

    def _add_line(self, kind, positions):
        added = False
        eps = min(self.eps, ROAD_EPS_M) if kind in ROADS else self.eps
        for x, y, piece in cut_into_tiles(self._simplified(positions, eps)):
            added |= self._add(x, y, kind, pack_shape(kind, x, y, piece))
        self.counts[kind] += added

    def _add_solid(self, kind, outer, inner):
        eps = min(self.eps, BUILDING_EPS_M) if kind == BUILDING else self.eps
        rings = []
        for lines, sign in ((outer, 1), (inner, -1)):
            for line in lines:
                ring = without_spikes(self._simplified(line, eps)[:-1])
                if ring:
                    rings.append(ring if twice_area(ring) * sign > 0 else ring[::-1])
        added = False
        for x, y, part in cut_area_into_tiles(rings):
            added |= self._add(x, y, kind, pack_area(kind, x, y, part))
        self.counts[kind] += added

    def finish(self):
        for kinds in self.tiles.values():
            if BUILDING in kinds:
                kinds[BUILDING] = biggest_first(bytes(kinds[BUILDING]))
        return {xy: b"".join(bytes(kinds[k]) for k in sorted(kinds, key=RANK.get))
                for xy, kinds in self.tiles.items()}


def step(number, text):
    print("\n== STEP %s: %s" % (number, text), flush=True)


def build(source, target, tag_filter, eps_m=5.0, bbox=None):
    started = time.time()
    builder = MapBuilder(tag_filter, eps_m, bbox)
    timestamp = None
    trails, ferratas, inherited = set(), set(), {}
    areas, area_ways, outlines = [], {}, {}     # multipolygons that are drawn solid
    with open(source, "rb") as f:
        data = mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ)

        step("1/7", "READ nodes, points of interest and relations")
        store = NodeStore(os.path.dirname(os.path.abspath(target)))
        for kind, content in pbf_blobs(data):
            if kind == "OSMHeader":
                timestamp = dict(fields(content)).get(32)
            if kind != "OSMData":
                continue
            block = Primitives(content)
            for ids, lats, lons, tagged in block.nodes():
                store.add(ids, lats, lons)
                for i, tags in tagged:
                    builder.add_poi(tags, lats[i], lons[i])
            for tags, members in block.relations():
                if tags.get("type") == "route" and tags.get("route") in HIKING_ROUTES:
                    trails.update(way for way, _ in members)
                elif tags.get("type") == "route" and tags.get("route") in FERRATA_ROUTES:
                    ferratas.update(way for way, _ in members)
                elif tags.get("type") == "multipolygon":
                    useful = tag_filter.apply(tags)
                    if useful and area_class(useful) in SOLID:
                        areas.append((tags, members))
                        for way, _ in members:
                            area_ways[way] = area_class(useful)
                    elif useful:
                        for way, _ in members:
                            inherited.setdefault(way, useful)
        store.finish()
        print("   %d nodes, %d ways on marked trails, %d areas made of several ways"
              % (store.count, len(trails), len(areas)))

        step("2-5/7", "FILTER, CLASSIFY, SIMPLIFY (%.0f m) and TILE the ways" % eps_m)
        ways = 0
        for kind, content in pbf_blobs(data):
            if kind != "OSMData":
                continue
            for way, tags, refs in Primitives(content).ways():
                ways += 1
                positions = store.lookup(refs)
                useful = tag_filter.apply(tags)
                if way in area_ways:
                    outlines[way] = positions
                    if useful and classify_way(useful) == area_ways[way]:
                        tags = {}           # the area has the same meaning, and knows its holes
                if way in inherited and not useful:
                    tags = inherited[way]
                builder.add_way(tags, positions, way in trails, way in ferratas)
                if ways % 200000 == 0:
                    print("   %d ways read" % ways, flush=True)
        for tags, members in areas:
            builder.add_area(tags, *([outlines[way] for way, hole in members
                                      if hole == inner and way in outlines]
                                     for inner in (False, True)))
        builder.add_roads()
        for kind in PRIORITY:
            if builder.counts[kind]:
                print("   %-15s %9d" % (CLASS_NAMES[kind], builder.counts[kind]))
        print("   kept %d lines and areas from %d ways" % (sum(n for c, n in builder.counts.items() if c < 64), ways))

    step("6/7", "COMPRESS and write")
    tiles = builder.finish()
    if not tiles:
        raise SystemExit("Nothing left to write. Check the input file and --bbox.")
    xs, ys = [x for x, _ in tiles], [y for _, y in tiles]
    info = {
        "name": os.path.basename(target).rsplit(".", 1)[0],
        "bbox": [min(xs) / TILES_PER_DEG - 180, 90 - (max(ys) + 1) / TILES_PER_DEG,
                 (max(xs) + 1) / TILES_PER_DEG - 180, 90 - min(ys) / TILES_PER_DEG],
        "tiles": len(tiles),
        "osm_timestamp": timestamp,
        "created": int(time.time()),
        "eps_m": eps_m,
        "attribution": "© OpenStreetMap contributors",
    }
    write_map(target, tiles, info)

    step("7/7", "VERIFY")
    _, back = read_map(target)
    if back != tiles:
        raise SystemExit("The written file does not match. Please report this.")
    lines = Counter(min(kind, 64) for t in back.values() for kind, _, _ in shapes(t))
    sizes = sorted(len(t) for t in back.values())
    print("   %d tiles, %d pieces of lines and areas, %d points of interest"
          % (len(back), sum(n for k, n in lines.items() if k < 64), lines[64]))
    print("   tile size: half are under %d bytes, the largest is %d"
          % (sizes[len(sizes) // 2], sizes[-1]))
    before, after = os.path.getsize(source), os.path.getsize(target)
    print("   %s: %.2f MB, %.0f%% of the input, took %.0f s"
          % (target, after / 1e6, 100 * after / before, time.time() - started))


def main(argv=None):
    p = argparse.ArgumentParser(description="Turn an .osm.pbf extract into a .nwgmap file.")
    p.add_argument("input", help="OpenStreetMap extract (.osm.pbf)")
    p.add_argument("output", nargs="?", help="map file to write (default: next to the input)")
    p.add_argument("--bbox", help="only this area: west,south,east,north in degrees")
    p.add_argument("--eps-m", type=float, default=5.0, help="simplification in metres (default 5)")
    p.add_argument("--blacklist", help="replace the built-in blacklist: key,key=value,prefix:*")
    p.add_argument("--also-drop", default="", help="add entries to the blacklist, e.g. building")
    p.add_argument("--whitelist", nargs="?", const=",".join(WHITELIST),
                   help="keep only these tags instead of using the blacklist")
    args = p.parse_args(argv)

    def entries(text):
        return [e.strip() for e in text.split(",") if e.strip()]

    if args.whitelist:
        tag_filter = TagFilter(entries(args.whitelist), whitelist=True)
    else:
        base = entries(args.blacklist) if args.blacklist else DEFAULT_BLACKLIST
        tag_filter = TagFilter(base + entries(args.also_drop))
    bbox = None
    if args.bbox:
        try:
            bbox = [float(v) for v in args.bbox.split(",")]
            west, south, east, north = bbox
        except ValueError:
            p.error("--bbox needs four numbers: west,south,east,north")
        if west >= east or south >= north:
            p.error("--bbox order is west,south,east,north")
    target = args.output
    if not target:
        name = os.path.basename(args.input)
        for suffix in (".pbf", ".osm", "-latest"):
            name = name.removesuffix(suffix)
        target = os.path.join(os.path.dirname(args.input), name)
    if not target.endswith(".nwgmap"):
        target += ".nwgmap"
    build(args.input, target, tag_filter, args.eps_m, bbox)


if __name__ == "__main__":
    sys.exit(main())
