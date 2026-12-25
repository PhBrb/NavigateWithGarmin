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
    private const MAX_TILES = 100;
    private const MAX_BYTES = 280000;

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
            var dx = rest[i].x + 0.5 - x;
            var dy = rest[i].y + 0.5 - y;
            distances.add(dx * dx + dy * dy);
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

    private function removeFarthest(x as Double, y as Double) as Void {
        var all = _tiles.values() as Array<Tile>;
        var worst = all[0];
        var distance = -1.0d;
        for (var i = 0; i < all.size(); i++) {
            var dx = all[i].x + 0.5 - x;
            var dy = all[i].y + 0.5 - y;
            var d = dx * dx + dy * dy;
            if (d > distance) {
                distance = d;
                worst = all[i];
            }
        }
        _bytes -= size(worst);
        _tiles.remove(key(worst.x, worst.y));
    }
}
