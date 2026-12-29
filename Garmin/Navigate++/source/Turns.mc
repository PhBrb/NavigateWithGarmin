import Toybox.Application;
import Toybox.Attention;
import Toybox.Graphics;
import Toybox.Lang;
import Toybox.Math;
import Toybox.System;
import Toybox.Time;

// Announces the turns of the route. The phone finds them once and sends them together with the line of the route,
// and the watch keeps both. So it needs only its position to know what comes next, also without the phone and
// after the app was closed. docs/FORMATS.md describes the bytes.
class Turns {
    private const KEY = "turns";
    private const PLACE_KEY = "turnsAt";
    private const CHUNK_BYTES = 8000;       // like in SavedState
    private const KEEP_SECONDS = 10800;     // after a longer break the walk starts anew

    private const MAX_TRIES = 3;            // phone apps before 2.27 do not understand the question
    private const RETRY_MS = 5000;

    private const STEPS = 2048.0d;          // parts of a tile that the points are counted in
    private const HEADER = 11;              // bytes before the steps from point to point
    private const POINT = 6;                // bytes for each of them
    private const TURN = 9;
    private const NO_ANGLE = -128;

    // In metres.
    private const SHOW = 200;
    private const ALERT = 40;
    private const PASSED = 10;              // behind a turn, before the next one counts
    private const OFF_ROUTE = 40.0;
    private const FAR = 100.0;              // OFF_ROUTE and the most that a jump costs, farther parts do not matter
    private const BACK = 40;                // walked against the route, before that is certain
    private const FORWARD = 30;
    private const LOOK_BACK = 300;
    private const LOOK_AHEAD = 500;
    private const JUMP_COST = 0.1;          // see RouteProgress.kt
    private const MAX_JUMP_COST = 50.0;
    private const SEARCH_MS = 15000;        // between searches along the whole route
    private const MIN_MOVE = 3.0;

    private var _dataId as Number = 0;      // of the route that all this belongs to
    private var _isComplete as Boolean = false;
    private var _bytes as ByteArray = []b;
    private var _tries as Number = 0;
    private var _notBefore as Number = 0;

    // The route: places in parts of a tile, and decimetres from the start.
    private var _x as Array<Number> = [] as Array<Number>;
    private var _y as Array<Number> = [] as Array<Number>;
    private var _along as Array<Number> = [] as Array<Number>;

    // The turns: decimetres from the start, whether to the left, and the angles in degrees, first where the route
    // goes on and then the other paths.
    private var _turnAlong as Array<Number> = [] as Array<Number>;
    private var _isLeft as Array<Boolean> = [] as Array<Boolean>;
    private var _angles as Array<Array<Number> > = [] as Array<Array<Number> >;

    // The walk. All in metres.
    private var _place as Float?;           // from the start of the route, null while unknown
    private var _away as Float = 0.0;       // from the route
    private var _segment as Number = 0;     // where the place is
    private var _peak as Float = 0.0;       // the farthest place, or while walking backwards the nearest
    private var _isBackwards as Boolean = false;
    private var _lastX as Double = 0.0d;
    private var _lastY as Double = 0.0d;
    private var _hasLast as Boolean = false;
    private var _nextSearch as Number = 0;
    private var _checkAt as Number = 0;
    private var _next as Number = 0;        // turn
    private var _alerted as Number = -1;

    function initialize() {
        _nextSearch = System.getTimer();
        _checkAt = _nextSearch;
        _notBefore = _nextSearch;
    }

    // ------------------------------------------------------------ from the phone

    // The first byte that is missing, or null if there is nothing to ask for. dataId is the current one of the phone.
    function question(dataId as Number) as Number? {
        if (dataId != _dataId) {
            clear();
            restore(dataId);                // the app may have been closed without saving the map
            _dataId = dataId;
        }
        if (_isComplete || _tries >= MAX_TRIES || System.getTimer() - _notBefore < 0) {
            return null;
        }
        return _bytes.size();
    }

    // Call when the question was sent.
    function onSent() as Void {
        _tries++;
        _notBefore = System.getTimer() + RETRY_MS;
    }

    // total: how many bytes there are, or -1 if the phone is still looking for the turns.
    function onPart(dataId as Number, total as Number, offset as Number, bytes as ByteArray) as Void {
        if (dataId != _dataId || _isComplete) {
            return;
        }
        _tries = 0;
        if (total < 0) {
            return;                         // ask again later
        }
        _notBefore = System.getTimer();
        if (offset != _bytes.size()) {
            _bytes = []b;                   // these were others
            return;
        }
        _bytes.addAll(bytes);
        if (_bytes.size() < total) {
            return;
        }
        _isComplete = true;
        read();
        store();
        _bytes = []b;
    }

    private function clear() as Void {
        _isComplete = false;
        _bytes = []b;
        _tries = 0;
        _notBefore = System.getTimer();
        _x = [] as Array<Number>;
        _y = [] as Array<Number>;
        _along = [] as Array<Number>;
        _turnAlong = [] as Array<Number>;
        _isLeft = [] as Array<Boolean>;
        _angles = [] as Array<Array<Number> >;
        _place = null;
        _segment = 0;
        _hasLast = false;
        _isBackwards = false;
        _next = 0;
        _alerted = -1;
        _nextSearch = System.getTimer();
        _checkAt = _nextSearch;
    }

    private function read() as Void {
        var bytes = _bytes;
        if (bytes.size() < HEADER || bytes[0] != 1) {
            return;                         // there are no turns, or a newer phone app describes them in another way
        }
        var count = short(bytes, 1) & 0xFFFF;
        var x = (short(bytes, 3) << 16) | (short(bytes, 5) & 0xFFFF);
        var y = (short(bytes, 7) << 16) | (short(bytes, 9) & 0xFFFF);
        var along = 0;
        var xs = [x] as Array<Number>;
        var ys = [y] as Array<Number>;
        var alongs = [0] as Array<Number>;
        var end = HEADER + (count - 1) * POINT;
        for (var i = HEADER; i < end; i += POINT) {
            x += short(bytes, i);
            y += short(bytes, i + 2);
            along += short(bytes, i + 4) & 0xFFFF;
            xs.add(x);
            ys.add(y);
            alongs.add(along);
        }
        for (var i = end; i + TURN <= bytes.size(); i += TURN) {
            _turnAlong.add((short(bytes, i) << 16) | (short(bytes, i + 2) & 0xFFFF));
            _isLeft.add(bytes[i + 5] == 1);
            var angles = [signed(bytes[i + 4]) * 2] as Array<Number>;
            for (var j = i + 6; j < i + TURN; j++) {
                if (signed(bytes[j]) != NO_ANGLE) {
                    angles.add(signed(bytes[j]) * 2);
                }
            }
            _angles.add(angles);
        }
        _x = xs;
        _y = ys;
        _along = alongs;
    }

    private function signed(byte as Number) as Number {
        return byte < 128 ? byte : byte - 256;
    }

    private function short(bytes as ByteArray, i as Number) as Number {
        return (signed(bytes[i]) << 8) | bytes[i + 1];
    }

    // ------------------------------------------------------------ kept while the app is closed

    private function store() as Void {
        if (!Switches.isOn(Switches.SAVING)) {
            return;
        }
        try {
            // Written last, because without it the others do not count.
            Application.Storage.deleteValue(KEY);
            var chunks = 0;
            for (var i = 0; i < _bytes.size(); i += CHUNK_BYTES) {
                var end = i + CHUNK_BYTES < _bytes.size() ? i + CHUNK_BYTES : _bytes.size();
                Application.Storage.setValue(KEY + chunks, _bytes.slice(i, end));
                chunks++;
            }
            Application.Storage.setValue(KEY, [_dataId, chunks] as Array<Application.Storage.ValueType>);
        } catch (e) {
            System.println("Turns not saved: " + e.getErrorMessage());
        }
    }

    // Takes the kept turns if they belong to dataId. No hint appears before the first position.
    function restore(dataId as Number) as Void {
        if (!Switches.isOn(Switches.SAVING)) {
            return;
        }
        try {
            var fields = Application.Storage.getValue(KEY);
            if (!(fields instanceof Array) || fields.size() != 2 || !dataId.equals(fields[0])) {
                return;
            }
            clear();
            for (var i = 0; i < (fields[1] as Number); i++) {
                _bytes.addAll(Application.Storage.getValue(KEY + i) as ByteArray);
            }
            read();
            _bytes = []b;
            _dataId = dataId;
            _isComplete = true;
            var place = Application.Storage.getValue(PLACE_KEY);
            if (place instanceof Array && place.size() == 4 && dataId.equals(place[0])
                    && Time.now().value() - (place[1] as Number) < KEEP_SECONDS) {
                _place = (place[2] as Number).toFloat();
                _peak = _place as Float;
                _alerted = place[3] as Number;
            }
        } catch (e) {
            System.println("Turns not restored: " + e.getErrorMessage());
            clear();
            _dataId = 0;
        }
    }

    // Keeps the place, so that the right part of the route counts where it passes a place twice.
    function savePlace() as Void {
        var place = _place;
        if (place == null || !Switches.isOn(Switches.SAVING)) {
            return;
        }
        try {
            Application.Storage.setValue(PLACE_KEY, [_dataId, Time.now().value(), place.toNumber(), _alerted]
                as Array<Application.Storage.ValueType>);
        } catch (e) {
            System.println("Place not saved: " + e.getErrorMessage());
        }
    }

    // ------------------------------------------------------------ on the walk

    // Call every second. The position is in tiles, which are tileWidth metres wide.
    function follow(x as Double, y as Double, tileWidth as Float, isGood as Boolean, isScreenOff as Boolean) as Void {
        var now = System.getTimer();
        if (_turnAlong.size() == 0 || (isScreenOff && now - _checkAt < 0)) {
            return;
        }
        var east = ((x - _lastX) * tileWidth).toFloat();
        var south = ((y - _lastY) * Shapes.TILE_METRES).toFloat();
        var moved = _hasLast ? Math.sqrt(east * east + south * south).toFloat() : 0.0;
        if (_hasLast && moved < MIN_MOVE) {
            return;
        }
        _lastX = x;
        _lastY = y;
        _hasLast = true;
        var expected = ((_place == null ? 0.0 : _place as Float) + moved).toFloat();
        var isSearch = false;
        if (_place != null) {
            locate(x, y, tileWidth, expected, false);
        }
        if ((_place == null || _away > OFF_ROUTE) && now - _nextSearch >= 0) {
            _nextSearch = now + SEARCH_MS;
            isSearch = true;
            locate(x, y, tileWidth, expected, true);
        }
        if (_place == null) {
            return;
        }
        watchDirection(_place as Float, isSearch);
        findNext(_place as Float);
        var left = distance();
        if (left == null) {
            _checkAt = now + SEARCH_MS;
            return;
        }
        // While the screen is off, there is nothing to do long before a turn.
        var pause = (left - 2 * ALERT) * 300;
        _checkAt = now + (pause > SEARCH_MS ? SEARCH_MS : pause);
        if (left <= ALERT && isGood && _alerted != _next) {
            _alerted = _next;
            alert(_isLeft[_next]);
            savePlace();
        }
    }

    // Finds the place on the route that is closest, near the last place or along all of it. The last place counts too,
    // because the route may pass here twice. Without a close one, the place stays as it was.
    private function locate(x as Double, y as Double, tileWidth as Float, expected as Float, isSearch as Boolean) as Void {
        var hereX = (x * STEPS).toNumber();
        var hereY = (y * STEPS).toNumber();
        var scaleX = tileWidth / STEPS.toFloat();
        var scaleY = (Shapes.TILE_METRES / STEPS).toFloat();
        var first = 0;
        var last = _x.size() - 1;
        if (!isSearch) {
            var from = ((expected - LOOK_BACK) * 10).toNumber();
            var to = ((expected + LOOK_AHEAD) * 10).toNumber();
            first = _segment;
            while (first > 0 && _along[first] > from) {
                first--;
            }
            last = _segment + 1;
            while (last < _x.size() - 1 && _along[last] < to) {
                last++;
            }
        }
        var least = FAR;
        _away = 2 * FAR;
        for (var i = first; i < last; i++) {
            var length = _along[i + 1] - _along[i];
            if (length == 0) {
                continue;                   // a gap, where nobody walks
            }
            var ax = (_x[i] - hereX) * scaleX;
            var ay = (_y[i] - hereY) * scaleY;
            // Skips most of the route quickly. The watch stops an app that calculates for too long.
            var reach = FAR + length / 10;
            if (ax > reach || ax < -reach || ay > reach || ay < -reach) {
                continue;
            }
            var dx = (_x[i + 1] - _x[i]) * scaleX;
            var dy = (_y[i + 1] - _y[i]) * scaleY;
            var square = dx * dx + dy * dy;
            var t = square == 0 ? 0.0 : -(ax * dx + ay * dy) / square;
            t = t < 0 ? 0.0 : t > 1 ? 1.0 : t;
            ax += t * dx;
            ay += t * dy;
            var place = (_along[i] + t * length) / 10.0;
            var jump = (place - expected).abs() * JUMP_COST;
            var away = Math.sqrt(ax * ax + ay * ay).toFloat();
            var cost = away + (jump > MAX_JUMP_COST ? MAX_JUMP_COST : jump);
            if (cost < least) {
                least = cost;
                _away = away;
                _place = place;
                _segment = i;
            }
        }
    }

    // Notices when somebody walks against the route, where all turns would be wrong.
    private function watchDirection(place as Float, isSearch as Boolean) as Void {
        if (_away > OFF_ROUTE) {
            return;
        }
        if (isSearch) {
            _isBackwards = false;
            _peak = place;
        } else if (_isBackwards) {
            _peak = place < _peak ? place : _peak;
            if (place > _peak + FORWARD) {
                _isBackwards = false;
                _peak = place;
            }
        } else {
            _peak = place > _peak ? place : _peak;
            if (place < _peak - BACK) {
                _isBackwards = true;
                _peak = place;
                _alerted = -1;
            }
        }
    }

    private function findNext(place as Float) as Void {
        var next = _next < _turnAlong.size() ? _next : _turnAlong.size();
        while (next > 0 && !isPassed(next - 1, place)) {
            next--;
        }
        while (next < _turnAlong.size() && isPassed(next, place)) {
            next++;
        }
        _next = next;
    }

    private function isPassed(turn as Number, place as Float) as Boolean {
        var margin = PASSED.toFloat();
        if (turn + 1 < _turnAlong.size()) {
            var gap = (_turnAlong[turn + 1] - _turnAlong[turn]) / 30.0;
            margin = gap < margin ? gap : margin;
        }
        return place > _turnAlong[turn] / 10.0 + margin;
    }

    // Metres to the next turn, or null if there is none or the person does not follow the route.
    private function distance() as Number? {
        var place = _place;
        if (place == null || !_hasLast || _away > OFF_ROUTE || _isBackwards || _next >= _turnAlong.size()) {
            return null;
        }
        var left = (_turnAlong[_next] / 10.0 - place).toNumber();
        return left < 0 ? 0 : left;
    }

    // While this is true, the position matters also with the screen off.
    function isNear() as Boolean {
        var left = distance();
        return left != null && left < SHOW;
    }

    // One long vibration for left, two short ones for right.
    private function alert(isLeft as Boolean) as Void {
        System.println("Turn " + _next + (isLeft ? " left" : " right"));
        Attention.vibrate(isLeft ? [new Attention.VibeProfile(100, 800)] as Array<Attention.VibeProfile>
            : [new Attention.VibeProfile(100, 200), new Attention.VibeProfile(0, 200), new Attention.VibeProfile(100, 200)]
                as Array<Attention.VibeProfile>);
    }

    // What the hint says, or null without one.
    function text() as String? {
        var left = distance();
        if (left == null || left > SHOW) {
            return null;
        }
        return left < PASSED ? "Now" : (left + 5) / 10 * 10 + " m";
    }

    // Changes whenever the hint has to be drawn again.
    function state() as String? {
        var text = text();
        return text == null ? null : _next + " " + text;
    }

    // The junction as one arrives there from below, with the way of the route and the other paths, and the distance.
    // This is below the position, where the map shows what lies behind.
    function draw(dc as Dc) as Void {
        var text = text();
        if (text == null) {
            return;
        }
        var width = dc.getWidth();
        var font = Graphics.FONT_TINY;
        var y = width * 72 / 100;
        var textWidth = dc.getTextWidthInPixels(text, font);
        var left = (width - textWidth - 2 * RADIUS - 14) / 2;
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
        dc.fillRoundedRectangle(left - 12, y - RADIUS - 4, textWidth + 2 * RADIUS + 38, 2 * RADIUS + 8, 14);
        dc.setPenWidth(1);
        dc.setColor(Graphics.COLOR_DK_GRAY, Graphics.COLOR_TRANSPARENT);
        dc.drawRoundedRectangle(left - 12, y - RADIUS - 4, textWidth + 2 * RADIUS + 38, 2 * RADIUS + 8, 14);
        var x = left + RADIUS;
        var angles = _angles[_next];
        // A way that goes back down needs more length to stand apart from the one that comes up.
        var lift = angles[0].abs() > 115 ? 14 : 0;
        var top = y - lift;
        dc.setPenWidth(5);
        dc.setColor(0x787878, Graphics.COLOR_TRANSPARENT);
        for (var i = 1; i < angles.size(); i++) {
            var end = pointAt(x, top, angles[i], RADIUS - 2 - lift);
            dc.drawLine(x, top, end[0], end[1]);
        }
        dc.setColor(0xFF00AA, Graphics.COLOR_TRANSPARENT);
        dc.setPenWidth(6);
        var base = pointAt(x, top, angles[0], RADIUS - 12 + lift);
        dc.drawLine(x, y + RADIUS - 2, x, top);
        dc.fillCircle(x, top, 3);
        dc.drawLine(x, top, base[0], base[1]);
        var a = pointAt(base[0], base[1], angles[0] - 90, 8);
        var b = pointAt(base[0], base[1], angles[0] + 90, 8);
        dc.fillPolygon([pointAt(x, top, angles[0], RADIUS + 2 + lift), a, b] as Array<Point2D>);
        dc.setPenWidth(1);
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_TRANSPARENT);
        dc.drawText(left + 2 * RADIUS + 14, y, font, text, Graphics.TEXT_JUSTIFY_LEFT | Graphics.TEXT_JUSTIFY_VCENTER);
    }

    private const RADIUS = 28;

    // A point in a direction, in degrees to the right of up.
    private function pointAt(x as Numeric, y as Numeric, degrees as Number, length as Number) as Point2D {
        var angle = Math.toRadians(degrees);
        return [x + length * Math.sin(angle), y - length * Math.cos(angle)] as Point2D;
    }
}
