import Toybox.Graphics;
import Toybox.Lang;
import Toybox.Math;
import Toybox.StringUtil;
import Toybox.System;

// A symbol or text and its place in the picture.
class Symbol {
    var x as Float;
    var y as Float;
    private var _style as Style;
    private var _text as String?;
    var picture as BufferedBitmap?;     // null if draw is needed
    var middle as Number;

    function initialize(style as Style, atX as Float, atY as Float, text as String?) {
        _style = style;
        x = atX;
        y = atY;
        _text = text;
        picture = text == null ? style.picture() : null;
        middle = style.middle;
    }

    function draw(dc as Dc, screenX as Number, screenY as Number) as Void {
        var text = _text;
        if (text == null) {
            _style.draw(dc, screenX, screenY);
        } else {
            dc.setColor(_style.color, Graphics.COLOR_TRANSPARENT);
            dc.drawText(screenX, screenY, Graphics.FONT_XTINY, text, Graphics.TEXT_JUSTIFY_CENTER);
        }
    }
}

// Draws the map, north up, into an off-screen picture that is larger than the screen. The view then
// only has to move and turn that picture. Texts and a few kinds of symbols are kept apart, so that they stay
// upright. All others are a part of the picture and turn with it, which costs no time later. A map is drawn in small steps, because the watch stops apps that compute for too long.
//
// The two pictures take 1 MB of the 2 MB graphics pool. Pictures with a palette would be smaller, but
// the watch cannot turn those.
class MapRenderer {
    // A step may take as long as the watch stays responsive. The system stops the app somewhere above
    // MAX_POINTS * 2, measured in the simulator in a city centre.
    private const MIN_POINTS = 400;
    private const MAX_POINTS = 1400;
    private const MARGIN = 20;          // pixels, half of the widest line
    private const STEP_MS = 60;
    private const ROUND_FROM = 5;       // pixels
    private const MAX_SYMBOLS = 150;

    private var _cache as TileCache;
    private var _front as BufferedBitmapReference?;
    private var _back as BufferedBitmapReference?;
    private var _size as Number;

    // What the finished picture shows: its centre in tiles and pixels per tile.
    private var _x as Double = 0.0d;
    private var _y as Double = 0.0d;
    private var _scaleX as Float = 1.0;
    private var _scaleY as Float = 1.0;
    private var _ready as Boolean = false;
    private var _symbols as Array<Symbol> = [] as Array<Symbol>;

    // The picture in progress.
    private var _tiles as Array<Tile> = [] as Array<Tile>;
    private var _busy as Boolean = false;
    private var _styles as StyleSheet?;
    private var _layer as Number = 0;
    private var _tile as Number = 0;
    private var _points as Number = 800;                        // per step, adapts to the speed of the watch
    private var _added as Array<Tile> = [] as Array<Tile>;      // to be put into the finished picture
    private var _isAdding as Boolean = false;
    private var _isPatched as Boolean = false;
    private var _pos as Number = 0;
    private var _level as Number = 0;
    private var _nextSymbols as Array<Symbol> = [] as Array<Symbol>;
    private var _nextX as Double = 0.0d;
    private var _nextY as Double = 0.0d;
    private var _nextScaleX as Float = 1.0;
    private var _nextScaleY as Float = 1.0;

    function initialize(cache as TileCache, screen as Number) {
        _cache = cache;
        _size = screen * 13 / 10;
    }

    function size() as Number {
        return _size;
    }

    // Whether the picture was put together from tiles that came one by one. Lines may then have small
    // notches where two tiles meet, which a new picture does not have.
    function isPatched() as Boolean {
        return _isPatched;
    }

    function isBusy() as Boolean {
        return _busy;
    }

    // True while the picture on the screen has an unfinished tile. Do not refresh the screen then.
    function isAdding() as Boolean {
        return _busy && _isAdding;
    }

    // Whether a tile lies in the newest picture, finished or not.
    function covers(tileX as Number, tileY as Number) as Boolean {
        var reachX = _size / 2 / _nextScaleX;
        var reachY = _size / 2 / _nextScaleY;
        return tileX + 1 > _nextX - reachX && tileX < _nextX + reachX
            && tileY + 1 > _nextY - reachY && tileY < _nextY + reachY;
    }

    // Starts a new picture. The old one stays visible until this one is finished.
    function start(x as Double, y as Double, scaleX as Float, scaleY as Float,
            styles as StyleSheet, level as Number) as Void {
        _nextX = x;
        _nextY = y;
        _nextScaleX = scaleX;
        _nextScaleY = scaleY;
        _styles = styles;
        _level = level;
        _added = [] as Array<Tile>;
        _isPatched = false;
        _isAdding = false;
        _tiles = [] as Array<Tile>;
        _nextSymbols = [] as Array<Symbol>;
        var reachX = _size / 2 / scaleX;
        var reachY = _size / 2 / scaleY;
        var lastX = Math.floor(x + reachX).toNumber();
        var lastY = Math.floor(y + reachY).toNumber();
        for (var ty = Math.floor(y - reachY).toNumber(); ty <= lastY; ty++) {
            for (var tx = Math.floor(x - reachX).toNumber(); tx <= lastX; tx++) {
                var tile = _cache.get(tx, ty);
                if (tile != null && tile.data != null) {
                    _tiles.add(tile);
                }
            }
        }
        if (_back == null) {
            _back = Graphics.createBufferedBitmap({ :width => _size, :height => _size });
        }
        var bitmap = (_back as BufferedBitmapReference).get() as BufferedBitmap?;
        if (bitmap == null) {       // the system took the memory back
            _back = null;
            _busy = false;
            return;
        }
        var dc = bitmap.getDc();
        dc.clearClip();     // left behind if the app was hidden while a tile was added
        dc.setColor(styles.background, styles.background);
        dc.clear();
        _layer = 0;
        _tile = 0;
        _pos = 0;
        _busy = true;
    }

    // Puts a tile that has just arrived into the picture, without drawing the others again. It may be there
    // already with less in it. Everything it had comes again, so it needs no clearing and does not go blank.
    function add(tile as Tile) as Void {
        _added.add(tile);
        if (!_busy) {
            addNext();
        }
    }

    private function addNext() as Void {
        var bitmap = _front == null ? null : (_front as BufferedBitmapReference).get() as BufferedBitmap?;
        if (_added.size() == 0 || bitmap == null) {
            return;
        }
        var tile = _added[0];
        _added = _added.slice(1, null);
        _tiles = [tile] as Array<Tile>;
        var left = Math.floor((tile.x - _x) * _scaleX + _size / 2).toNumber();
        var top = Math.floor((tile.y - _y) * _scaleY + _size / 2).toNumber();
        var right = Math.floor((tile.x + 1 - _x) * _scaleX + _size / 2).toNumber();
        var bottom = Math.floor((tile.y + 1 - _y) * _scaleY + _size / 2).toNumber();
        // The clip keeps the neighbours as they are.
        left = left < 0 ? 0 : left;
        top = top < 0 ? 0 : top;
        right = right > _size ? _size : right;
        bottom = bottom > _size ? _size : bottom;
        if (right <= left || bottom <= top) {
            addNext();
            return;
        }
        var dc = bitmap.getDc();
        dc.setClip(left, top, right - left, bottom - top);
        var symbols = [] as Array<Symbol>;
        for (var i = 0; i < _symbols.size(); i++) {
            var symbol = _symbols[i];
            if (symbol.x < left || symbol.x >= right || symbol.y < top || symbol.y >= bottom) {
                symbols.add(symbol);
            }
        }
        _nextSymbols = symbols;
        _layer = 0;
        _tile = 0;
        _pos = 0;
        _isAdding = true;
        _isPatched = true;
        _busy = true;
    }

    // Draws a part of the picture. Returns true when the picture or an added tile is finished.
    function step() as Boolean {
        if (!_busy) {
            return false;
        }
        var target = _isAdding ? _front : _back;
        var bitmap = target == null ? null : target.get() as BufferedBitmap?;
        if (bitmap == null) {
            if (_isAdding) {
                _front = null;
                _ready = false;
            } else {
                _back = null;
            }
            _busy = false;
            return false;
        }
        var began = System.getTimer();
        var finished = drawPart(bitmap.getDc());
        var took = System.getTimer() - began;
        if (took > STEP_MS && _points > MIN_POINTS) {
            _points = _points * 2 / 3;
        } else if (took < STEP_MS / 2 && _points < MAX_POINTS) {
            _points = _points * 3 / 2;
        }
        return finished;
    }

    private function drawPart(dc as Dc) as Boolean {
        var layers = (_styles as StyleSheet).layers.size();
        var budget = _points;
        while (budget > 0) {
            if (_tile >= _tiles.size()) {
                _tile = 0;
                _layer++;
                if (_layer >= layers) {
                    finish(dc);
                    return true;        // to show it before the next added tile is begun
                }
                budget -= 10;
                continue;
            }
            budget = drawTile(dc, _tiles[_tile], budget);
        }
        return false;
    }

    private function finish(dc as Dc) as Void {
        if (_isAdding) {
            dc.clearClip();
        } else {
            var old = _front;
            _front = _back;
            _back = old;
            _x = _nextX;
            _y = _nextY;
            _scaleX = _nextScaleX;
            _scaleY = _nextScaleY;
            _ready = true;
        }
        _symbols = _nextSymbols;
        _tiles = [] as Array<Tile>;
        _isAdding = false;
        _busy = false;
        addNext();
    }

    // Draws from _pos on and returns what is left of the budget.
    private function drawTile(dc as Dc, tile as Tile, budget as Number) as Number {
        var data = tile.data as ByteArray;
        var styles = (_styles as StyleSheet).layers[_layer];
        var ranges = tile.ranges;
        if (ranges == null) {
            var cost = data.size() / 2;
            if (cost > budget && budget < _points) {
                return 0;       // not in what is left of this step
            }
            ranges = (_styles as StyleSheet).rangesOf(data);
            tile.ranges = ranges;
            budget -= cost;
            if (budget <= 0) {
                return 0;
            }
        }
        if (_pos < ranges[2 * _layer]) {
            _pos = ranges[2 * _layer];
        }
        var end = ranges[2 * _layer + 1];
        if (end > data.size()) {
            end = data.size();      // the last shape is damaged
        }
        var stepX = _nextScaleX / Shapes.GRID;
        var stepY = _nextScaleY / Shapes.GRID;
        var left = ((tile.x - _nextX) * _nextScaleX + _size / 2).toFloat();
        var top = ((tile.y - _nextY) * _nextScaleY + _size / 2).toFloat();
        // The part of the tile inside the picture, on its grid, with a margin for wide lines.
        var west = ((-MARGIN - left) / stepX).toNumber();
        var north = ((-MARGIN - top) / stepY).toNumber();
        var east = ((_size + MARGIN - left) / stepX).toNumber();
        var south = ((_size + MARGIN - top) / stepY).toNumber();
        var pos = _pos;
        while (pos + 1 < end && budget > 0) {
            var kind = data[pos];
            var count = data[pos + 1];
            var next = pos + 2 + 2 * count;
            budget -= 1;
            if (next > end) {
                pos = end;      // damaged, skip the rest
                break;
            }
            var style = kind < styles.size() ? styles[kind] : null;
            if (style != null && _level <= style.maxLevel && count > 0) {
                if (style.type == Draw.LINE) {
                    var x = data[pos + 2];
                    var y = data[pos + 3];
                    dc.setColor(style.color, Graphics.COLOR_TRANSPARENT);
                    var width = style.pixels(Shapes.TILE_METRES / _nextScaleY);
                    dc.setPenWidth(width);
                    // Wide lines have flat ends, which would leave gaps in every bend and crossing.
                    var radius = width >= ROUND_FROM ? width / 2 : 0;
                    if (radius > 0) {
                        budget -= count;
                    }
                    for (var i = pos + 4; i < next; i += 2) {
                        var x2 = data[i];
                        var y2 = data[i + 1];
                        if ((x >= west || x2 >= west) && (x <= east || x2 <= east)
                                && (y >= north || y2 >= north) && (y <= south || y2 <= south)) {
                            dc.drawLine(left + x * stepX, top + y * stepY, left + x2 * stepX, top + y2 * stepY);
                            if (radius > 0) {
                                if (i == pos + 4) {
                                    dc.fillCircle(left + x * stepX, top + y * stepY, radius);
                                }
                                dc.fillCircle(left + x2 * stepX, top + y2 * stepY, radius);
                            }
                        }
                        x = x2;
                        y = y2;
                    }
                    budget -= count;
                } else if (style.type == Draw.AREA) {
                    var points = style.fine ? fineCorners(data, pos + 2, count) : data.slice(pos + 2, next);
                    var unit = style.fine ? Shapes.FINE : 1;
                    budget -= count;
                    if (isInside(points, west * unit, north * unit, east * unit, south * unit)) {
                        var corners = new Array<Point2D>[points.size() / 2];
                        for (var i = 0; i < corners.size(); i++) {
                            corners[i] = [left + points[2 * i] * stepX / unit, top + points[2 * i + 1] * stepY / unit];
                        }
                        dc.setColor(style.color, Graphics.COLOR_TRANSPARENT);
                        dc.fillPolygon(corners);
                        budget -= count;
                    }
                } else {
                    var x = left + data[pos + 2] * stepX;
                    var y = top + data[pos + 3] * stepY;
                    if (style.type == Draw.SYMBOL && !style.upright) {
                        drawSymbol(dc, style, x, y);
                    } else if (x >= 0 && x < _size && y >= 0 && y < _size && _nextSymbols.size() < MAX_SYMBOLS) {
                        var text = style.type == Draw.TEXT ? textOf(data, pos + 4, next) : null;
                        _nextSymbols.add(new Symbol(style, x, y, text));
                    }
                    budget -= 5;
                }
            }
            pos = next;
        }
        if (pos + 1 >= end) {
            _tile++;
            _pos = 0;
        } else {
            _pos = pos;
        }
        return budget;
    }

    private function drawSymbol(dc as Dc, style as Style, x as Float, y as Float) as Void {
        if (x <= -MARGIN || x >= _size + MARGIN || y <= -MARGIN || y >= _size + MARGIN) {
            return;
        }
        var picture = style.picture();
        if (picture != null) {
            dc.drawBitmap(Math.round(x).toNumber() - style.middle, Math.round(y).toNumber() - style.middle, picture);
        } else {
            style.draw(dc, Math.round(x).toNumber(), Math.round(y).toNumber());
        }
    }

    // Texts are padded with zeros or spaces to an even number of bytes.
    private function textOf(data as ByteArray, from as Number, to as Number) as String {
        while (to > from && data[to - 1] == 0) {
            to--;
        }
        try {
            return StringUtil.convertEncodedString(data.slice(from, to), {
                :fromRepresentation => StringUtil.REPRESENTATION_BYTE_ARRAY,
                :toRepresentation => StringUtil.REPRESENTATION_STRING_PLAIN_TEXT,
                :encoding => StringUtil.CHAR_ENCODING_UTF8
            }) as String;
        } catch (e) {
            return "?";
        }
    }

    // The first corner has two bytes for x and y each, the others are steps from the one before.
    private function fineCorners(data as ByteArray, pos as Number, count as Number) as Array<Number> {
        var x = data[pos] * 256 + data[pos + 1];
        var y = data[pos + 2] * 256 + data[pos + 3];
        var corners = new Array<Number>[2 * count - 2];
        corners[0] = x;
        corners[1] = y;
        for (var i = 2; i < count; i++) {
            var dx = data[pos + 2 * i];
            var dy = data[pos + 2 * i + 1];
            x += dx > 127 ? dx - 256 : dx;
            y += dy > 127 ? dy - 256 : dy;
            corners[2 * i - 2] = x;
            corners[2 * i - 1] = y;
        }
        return corners;
    }

    // False if all points lie beyond the same side.
    private function isInside(points as Array<Number> or ByteArray, west as Number, north as Number,
            east as Number, south as Number) as Boolean {
        var outside = 15;
        for (var i = 0; i + 1 < points.size() && outside != 0; i += 2) {
            var x = points[i];
            var y = points[i + 1];
            outside &= (x < west ? 1 : 0) | (x > east ? 2 : 0) | (y < north ? 4 : 0) | (y > south ? 8 : 0);
        }
        return outside == 0;
    }

    // How far the position has moved away from the middle of the picture, in pixels.
    function drift(x as Double, y as Double) as Float {
        if (!_ready) {
            return 100000.0;
        }
        var dx = (x - _x) * _scaleX;
        var dy = (y - _y) * _scaleY;
        return Math.sqrt(dx * dx + dy * dy).toFloat();
    }

    // Puts the picture on the screen with the position in the centre, turned by the angle in
    // radians and scaled to the wanted zoom while a new picture is still being drawn.
    function show(dc as Dc, x as Double, y as Double, scaleX as Float, angle as Float) as Void {
        var front = _front;
        if (!_ready || front == null) {
            return;
        }
        var bitmap = front.get() as BufferedBitmap?;
        if (bitmap == null) {
            _front = null;
            _ready = false;
            return;
        }
        var zoom = scaleX / _scaleX;
        var cos = Math.cos(angle).toFloat() * zoom;
        var sin = Math.sin(angle).toFloat() * zoom;
        // The point of the picture that belongs in the centre of the screen.
        var px = ((x - _x) * _scaleX + _size / 2).toFloat();
        var py = ((y - _y) * _scaleY + _size / 2).toFloat();
        var left = dc.getWidth() / 2 - cos * px + sin * py;
        var top = dc.getHeight() / 2 - sin * px - cos * py;
        if (cos == 1.0 && sin == 0.0) {      // north up, this is much less work than turning the picture
            dc.drawBitmap(Math.round(left).toNumber(), Math.round(top).toNumber(), bitmap);
        } else {
            var transform = new Graphics.AffineTransform();
            transform.setMatrix([
                cos, -sin, left,
                sin, cos, top
            ] as [Float, Float, Float, Float, Float, Float]);
            dc.drawBitmap2(0, 0, bitmap, {
                :transform => transform,
                :filterMode => Graphics.FILTER_MODE_BILINEAR
            });
        }
        var right = dc.getWidth() + 10;
        var bottom = dc.getHeight() + 10;
        var symbols = _symbols;
        var count = symbols.size();
        for (var i = 0; i < count; i++) {
            var symbol = symbols[i];
            var screenX = (left + cos * symbol.x - sin * symbol.y).toNumber();
            if (screenX <= -10 || screenX >= right) {
                continue;
            }
            var screenY = (top + sin * symbol.x + cos * symbol.y).toNumber();
            if (screenY <= -10 || screenY >= bottom) {
                continue;
            }
            var picture = symbol.picture;
            if (picture != null) {
                dc.drawBitmap(screenX - symbol.middle, screenY - symbol.middle, picture);
            } else {
                symbol.draw(dc, screenX, screenY);
            }
        }
    }
}
