import Toybox.Graphics;
import Toybox.Lang;
import Toybox.System;

// The types of styles.
module Draw {
    const LINE = 0;
    const AREA = 1;
    const SYMBOL = 2;
    const TEXT = 3;
}

// How one class of shapes looks.
class Style {
    var type as Number;             // one of Draw
    var fine as Boolean;            // corners as steps on the finer grid
    var maxLevel as Number;         // hidden at higher levels
    var color as Number;
    var width as Number;
    var upright as Boolean;         // a symbol that does not turn with the map
    var inMetres as Boolean;        // the width is in units of 0.1 m on the ground, not in pixels
    var parts as Array<Part> = [] as Array<Part>;

    // A symbol as a small picture with its place in the middle, because placing that is much faster than drawing the
    // parts each time. All symbols together take a few kB of the graphics pool, so the pictures are kept.
    private var _picture as BufferedBitmap?;
    var middle as Number = 0;

    function initialize(reader as ByteReader) {
        var flags = reader.byte();
        type = flags & 3;
        fine = (flags & 4) != 0;
        inMetres = (flags & 8) != 0;
        upright = (flags & 16) != 0;
        maxLevel = reader.byte();
        color = reader.color();
        width = reader.byte();
        var count = reader.byte();
        for (var i = 0; i < count; i++) {
            parts.add(new Part(reader));
        }
    }

    function pixels(metresPerPixel as Float) as Number {
        if (!inMetres) {
            return width;
        }
        var result = (width / 10.0 / metresPerPixel + 0.5).toNumber();
        return result < 2 ? 2 : result;
    }

    // Null if there is no memory for it, then the parts have to be drawn.
    function picture() as BufferedBitmap? {
        if (_picture == null) {
            for (var i = 0; i < parts.size(); i++) {
                var reach = parts[i].reach();
                middle = reach > middle ? reach : middle;
            }
            try {
                var size = 2 * middle + 1;
                var picture = Graphics.createBufferedBitmap({ :width => size, :height => size,
                    :alphaBlending => Graphics.ALPHA_BLENDING_FULL }).get() as BufferedBitmap?;
                if (picture != null) {
                    var dc = picture.getDc();
                    dc.setColor(Graphics.COLOR_TRANSPARENT, Graphics.COLOR_TRANSPARENT);
                    dc.clear();
                    draw(dc, middle, middle);
                }
                _picture = picture;
            } catch (e) {
                System.println("No picture of a symbol: " + e.getErrorMessage());
            }
        }
        return _picture;
    }

    function draw(dc as Dc, x as Number, y as Number) as Void {
        for (var i = 0; i < parts.size(); i++) {
            parts[i].draw(dc, x, y);
        }
    }
}

// A piece of a symbol. Its points are pixels from the place of the symbol.
class Part {
    private var _shape as Number;   // 0 polygon, 1 line, 2 disc, 3 circle; for the last two: centre, radius
    private var _color as Number;
    private var _width as Number;
    private var _points as Array<Number> = [] as Array<Number>;

    function initialize(reader as ByteReader) {
        _shape = reader.byte();
        _color = reader.color();
        _width = reader.byte();
        var count = 2 * reader.byte();
        for (var i = 0; i < count; i++) {
            _points.add(reader.signedByte());
        }
    }

    // How far it may extend from the place of the symbol, in pixels.
    function reach() as Number {
        var reach = 0;
        for (var i = 0; i < _points.size(); i++) {
            var value = _points[i].abs();
            reach = value > reach ? value : reach;
        }
        if (_shape >= 2) {
            reach = (_points[0].abs() > _points[1].abs() ? _points[0].abs() : _points[1].abs()) + _points[2];
        }
        return reach + _width / 2 + 2;
    }

    function draw(dc as Dc, x as Number, y as Number) as Void {
        dc.setColor(_color, Graphics.COLOR_TRANSPARENT);
        dc.setPenWidth(_width > 0 ? _width : 1);
        var p = _points;
        if (_shape == 0) {
            var corners = [] as Array<Point2D>;
            for (var i = 0; i + 1 < p.size(); i += 2) {
                corners.add([x + p[i], y + p[i + 1]] as Point2D);
            }
            dc.fillPolygon(corners);
        } else if (_shape == 1) {
            for (var i = 2; i + 1 < p.size(); i += 2) {
                dc.drawLine(x + p[i - 2], y + p[i - 1], x + p[i], y + p[i + 1]);
            }
        } else if (_shape == 2) {
            dc.fillCircle(x + p[0], y + p[1], p[2]);
        } else if (_shape == 3) {
            dc.drawCircle(x + p[0], y + p[1], p[2]);
        }
    }
}

// The look of the whole map. It comes from the phone, so that a new look or a new class of shapes needs
// no new watch app. docs/FORMATS.md describes the bytes.
class StyleSheet {
    private const VERSION = 1;
    private const CLASSES = 128;
    private const COMPASS_NORTH = 120;
    private const ROUTE = 1;

    var background as Number;
    var checkSeconds as Number;
    var startZoom as Number;
    var metresPerPixel as Array<Float> = [] as Array<Float>;
    var scaleBar as Array<Number> = [] as Array<Number>;    // metres
    var level as Array<Number> = [] as Array<Number>;       // how much a tile holds, 0 is everything

    // Whether to show where the compass sees north, only for checking the compass.
    var showsCompass as Boolean = false;

    // Which GPS to use, see Locator.
    var positionSource as Number = 0;

    // Whether the map must not turn by the compass, see Direction.
    var ignoresCompass as Boolean = false;

    // For each layer, first to last, the style of every class or null.
    var layers as Array<Array<Style?>> = [] as Array<Array<Style?>>;

    // Call before drawing with these styles.
    function hideRoute() as Void {
        for (var i = 0; i < layers.size(); i++) {
            layers[i][ROUTE] = null;
        }
    }

    // Finds out which part of a tile each layer has to look at.
    function rangesOf(data as ByteArray) as Array<Number> {
        var ranges = [] as Array<Number>;
        for (var i = 0; i < layers.size(); i++) {
            ranges.addAll([0, 0] as Array<Number>);
        }
        var pos = 0;
        while (pos + 1 < data.size()) {
            var kind = data[pos];
            var next = pos + 2 + 2 * data[pos + 1];
            if (kind < CLASSES) {
                for (var i = 0; i < layers.size(); i++) {
                    if (layers[i][kind] != null) {
                        if (ranges[2 * i + 1] == 0) {
                            ranges[2 * i] = pos;
                        }
                        ranges[2 * i + 1] = next;
                    }
                }
            }
            pos = next;
        }
        return ranges;
    }

    // Throws an exception if the bytes are damaged.
    function initialize(bytes as ByteArray) {
        var reader = new ByteReader(bytes);
        if (reader.byte() != VERSION) {
            throw new InvalidValueException("Styles of a newer version");
        }
        var count = reader.byte();
        for (var i = 0; i < count; i++) {
            layers.add(new Array<Style?>[CLASSES]);
        }
        background = reader.color();
        checkSeconds = reader.short();
        startZoom = reader.byte();
        count = reader.byte();
        for (var i = 0; i < count; i++) {
            metresPerPixel.add(reader.short() / 100.0);
            scaleBar.add(reader.short());
            level.add(reader.byte());
        }
        if (startZoom >= count) {
            throw new InvalidValueException("No such zoom level");
        }
        count = reader.byte();
        for (var i = 0; i < count; i++) {
            var kind = reader.byte();
            var layer = reader.byte();
            var style = new Style(reader);
            if (kind == COMPASS_NORTH) {
                showsCompass = true;
            } else {
                layers[layer][kind] = style;
            }
        }
        if (reader.hasMore()) {
            positionSource = reader.byte();
        }
        if (reader.hasMore()) {
            ignoresCompass = (reader.byte() & 1) != 0;
        }
    }
}

class ByteReader {
    private var _bytes as ByteArray;
    private var _pos as Number = 0;

    function initialize(bytes as ByteArray) {
        _bytes = bytes;
    }

    function hasMore() as Boolean {
        return _pos < _bytes.size();
    }

    function byte() as Number {
        _pos++;
        return _bytes[_pos - 1];
    }

    function signedByte() as Number {
        var value = byte();
        return value > 127 ? value - 256 : value;
    }

    function short() as Number {
        return byte() * 256 + byte();
    }

    function color() as Number {
        return short() * 256 + byte();
    }
}
