import Toybox.Lang;

class Tile {
    var x as Number;
    var y as Number;
    var level as Number;        // 0: everything, higher: less
    var data as ByteArray?;     // null: the phone has nothing here

    // For each layer where its first shape starts and its last one ends. Filled when first drawn.
    var ranges as Array<Number>?;

    function initialize(tileX as Number, tileY as Number, tileLevel as Number, bytes as ByteArray?) {
        x = tileX;
        y = tileY;
        level = tileLevel;
        data = bytes;
    }
}

// The tiles received from the phone. Drops the farthest ones when it gets full.
class TileCache {
    private const MAX_TILES = 50;
    private const MAX_BYTES = 280000;

    // How wide a tile is compared with its height. Without it, far tiles in the north would push out near ones in
    // the east.
    var shape as Double = 1.0d;

    private var _tiles as Dictionary<Long, Tile> = {} as Dictionary<Long, Tile>;
    private var _bytes as Number = 0;

    static function key(x as Number, y as Number) as Long {
        return y.toLong() * 100000 + x;
    }

    function clear() as Void {
        _tiles = {} as Dictionary<Long, Tile>;
        _bytes = 0;
    }

    function get(x as Number, y as Number) as Tile? {
        return _tiles[key(x, y)];
    }

    function covers(x as Number, y as Number, level as Number) as Boolean {
        var tile = _tiles[key(x, y)];
        return tile != null && tile.level <= level;
    }

    // How far the middle of a tile is from a position in tiles, squared.
    function distance(tileX as Number, tileY as Number, x as Double, y as Double) as Double {
        var dx = (tileX + 0.5 - x) * shape;
        var dy = tileY + 0.5 - y;
        return dx * dx + dy * dy;
    }

    // Tiles from this distance on would be dropped as soon as they arrive, or null if all have room.
    function limit(x as Double, y as Double) as Double? {
        if (_tiles.size() < MAX_TILES) {
            return null;
        }
        var last = farthest(x, y);
        return distance(last.x, last.y, x, y);
    }

    // x and y are the current position in tiles.
    function put(tile as Tile, x as Double, y as Double) as Void {
        var id = key(tile.x, tile.y);
        var old = _tiles[id];
        if (old != null) {
            _bytes -= size(old);
        }
        _tiles[id] = tile;
        _bytes += size(tile);
        while (_tiles.size() > MAX_TILES || (_bytes > MAX_BYTES && _tiles.size() > 1)) {
            removeFarthest(x, y);
        }
    }

    // The nearest tiles, up to a number of tiles and bytes.
    function nearest(x as Double, y as Double, maxTiles as Number, maxBytes as Number) as Array<Tile> {
        var rest = _tiles.values() as Array<Tile>;
        var distances = [] as Array<Double>;
        for (var i = 0; i < rest.size(); i++) {
            distances.add(distance(rest[i].x, rest[i].y, x, y));
        }
        var found = [] as Array<Tile>;
        var bytes = 0;
        while (found.size() < maxTiles && rest.size() > 0) {
            var best = 0;
            for (var i = 1; i < distances.size(); i++) {
                if (distances[i] < distances[best]) {
                    best = i;
                }
            }
            bytes += size(rest[best]);
            if (bytes > maxBytes) {
                break;
            }
            found.add(rest[best]);
            rest.remove(rest[best]);
            distances.remove(distances[best]);
        }
        return found;
    }

    private function size(tile as Tile) as Number {
        var data = tile.data;
        return data == null ? 0 : data.size();
    }

    private function farthest(x as Double, y as Double) as Tile {
        var all = _tiles.values() as Array<Tile>;
        var worst = all[0];
        var most = -1.0d;
        for (var i = 0; i < all.size(); i++) {
            var d = distance(all[i].x, all[i].y, x, y);
            if (d > most) {
                most = d;
                worst = all[i];
            }
        }
        return worst;
    }

    private function removeFarthest(x as Double, y as Double) as Void {
        var worst = farthest(x, y);
        _bytes -= size(worst);
        _tiles.remove(key(worst.x, worst.y));
    }
}
