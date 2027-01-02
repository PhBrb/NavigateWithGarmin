import Toybox.Application;
import Toybox.Attention;
import Toybox.Graphics;
import Toybox.Lang;
import Toybox.Math;
import Toybox.System;
import Toybox.Time;

// Announces the turns of the route, and asks at the destination whether to remove it. The phone finds them once and sends them together with the line of the route,
// and the watch keeps both. So it needs only its position to know what comes next, also without the phone and
// after the app was closed. docs/FORMATS.md describes the bytes.
class Turns {
    private const KEY = "turns";
    private const PLACE_KEY = "turnsAt";
    private const ENDED_KEY = "ended";
    private const CHUNK_BYTES = 8000;       // like in SavedState
    private const KEEP_SECONDS = 10800;     // after a longer break the walk starts anew

    private const MAX_TRIES = 3;            // phone apps before 2.27 do not understand the question
    private const RETRY_MS = 5000;

    private const STEPS = 2048.0d;          // parts of a tile that the points are counted in
    private const VERSION = 3;
    private const HEADER = 11;              // bytes before the steps from point to point
    private const POINT = 6;                // bytes for each of them
    private const HINT = 10;                // bytes of a hint before its points

    // The picture of a hint, in pixels.
    private const SMALL = 39;
    private const LARGE = 45;               // for several turns
    private const HEAD = 15;
    private const CORNER = 14;              // radius of the corners of the hint
    private const EDGE = 4;                 // free pixels between them and the edge of the screen
    private const CIRCLE = 18;              // radius around the turns on the map
    private const SIZE = 115.0;             // of the points, see HintPicture.kt
    private const MAX_PARTS = 8;            // of a vibration, the watch allows no more

    // In metres.
    private const SHOW = 200;
    private const ALERT = 40;
    private const CIRCLE_METRES = 15;       // at least, because the place is not exact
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

    private const OTHER_LEG = 10.0;         // how much farther another part of the route may be, see takeOtherLeg

    // The destination, in metres. Being near it is not enough, because a loop starts there, and another route may
    // pass it early.
    private const ARRIVED = 20;
    private const APPROACH = 50.0;          // to walk along the route right before
    private const COVERED = 300.0;          // to walk along the route at all, or half of a shorter one
    private const ASK_MS = 600000;          // without an answer, the route stays
    private const TELL_MS = 5000;
    private const MAX_TELLS = 10;           // phone apps before 2.34 do not understand it

    private var _dataId as Number = 0;      // of the route that all this belongs to
    private var _isComplete as Boolean = false;
    private var _bytes as ByteArray = []b;
    private var _tries as Number = 0;
    private var _notBefore as Number = 0;

    // The route: places in parts of a tile, and decimetres from the start.
    private var _x as Array<Number> = [] as Array<Number>;
    private var _y as Array<Number> = [] as Array<Number>;
    private var _along as Array<Number> = [] as Array<Number>;

    // The hints, each for one turn or several close ones: where they begin and end in decimetres from the start, and
    // where their bytes are. Those stay as they came, because arrays would need much more memory.
    private var _from as Array<Number> = [] as Array<Number>;
    private var _to as Array<Number> = [] as Array<Number>;
    private var _offsets as Array<Number> = [] as Array<Number>;
    private var _data as ByteArray = []b;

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
    private var _covered as Float = 0.0;    // walked along the route
    private var _approach as Float = 0.0;   // the same since the place jumped

    private var _askEnd as Number?;         // while the watch asks

    // The route that the person has removed, see routeId, or null. It stays hidden until the phone has other data.
    private var _ended as Number?;
    private var _endedData as Number = 0;   // dataId
    private var _isTold as Boolean = false; // whether the phone knows
    private var _tells as Number = 0;
    private var _nextTell as Number = 0;
    private var _next as Number = 0;        // hint
    private var _alerted as Number = -1;
    private var _circled as Number = -1;    // the hint that the ends belong to
    private var _ends as Array<Number> = [] as Array<Number>;   // x and y of its first and last turn

    function initialize() {
        _nextSearch = System.getTimer();
        _checkAt = _nextSearch;
        _notBefore = _nextSearch;
        _nextTell = _nextSearch;
        restoreEnd();
    }

    // ------------------------------------------------------------ from the phone

    // The first byte that is missing, or null if there is nothing to ask for. dataId is the current one of the phone.
    function question(dataId as Number) as Number? {
        if (dataId != _dataId) {
            clear();
            restore(dataId);                // the app may have been closed without saving the map
            _dataId = dataId;
            onData(dataId);
        }
        if (_isComplete || _tries >= MAX_TRIES || System.getTimer() - _notBefore < 0) {
            return null;
        }
        return _bytes.size();
    }

    // Call as soon as the phone has other data.
    function onData(dataId as Number) as Void {
        if (_isTold && dataId != _endedData) {
            _ended = null;                  // also when the same route is selected again
        }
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
        _from = [] as Array<Number>;
        _to = [] as Array<Number>;
        _offsets = [] as Array<Number>;
        _data = []b;
        _place = null;
        _segment = 0;
        _hasLast = false;
        _isBackwards = false;
        _next = 0;
        _alerted = -1;
        _circled = -1;
        _covered = 0.0;
        _approach = 0.0;
        _askEnd = null;
        _nextSearch = System.getTimer();
        _checkAt = _nextSearch;
    }

    private function read() as Void {
        var bytes = _bytes;
        if (bytes.size() < HEADER || bytes[0] != VERSION) {
            _ended = null;
            return;                         // there is no route, or another phone app describes it in another way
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
        if (_ended != null) {
            if ((_ended as Number) == idOf(xs, ys, alongs)) {
                return;
            }
            _ended = null;                  // the phone has another route by now
        }
        _data = bytes.slice(end, null);
        for (var i = 0; i + HINT <= _data.size();) {
            var from = (short(_data, i) << 16) | (short(_data, i + 2) & 0xFFFF);
            _from.add(from);
            _to.add(from + (short(_data, i + 4) & 0xFFFF));
            _offsets.add(i);
            i += HINT + 2 * _data[i + 8] + 4 * _data[i + 9];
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
            if (_bytes.size() == 0 || _bytes[0] != VERSION) {
                clear();                    // from an older app, the phone has better ones
                return;
            }
            read();
            _bytes = []b;
            _dataId = dataId;
            _isComplete = true;
            var place = Application.Storage.getValue(PLACE_KEY);
            if (place instanceof Array && place.size() == 5 && dataId.equals(place[0])
                    && Time.now().value() - (place[1] as Number) < KEEP_SECONDS) {
                _place = (place[2] as Number).toFloat();
                _peak = _place as Float;
                _alerted = place[3] as Number;
                _covered = (place[4] as Number).toFloat();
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
            Application.Storage.setValue(PLACE_KEY, [_dataId, Time.now().value(), place.toNumber(), _alerted, _covered.toNumber()]
                as Array<Application.Storage.ValueType>);
        } catch (e) {
            System.println("Place not saved: " + e.getErrorMessage());
        }
    }

    // ------------------------------------------------------------ the destination

    // The same number as in TurnGuide.kt. It stays the same when the maps or the styles change.
    private function routeId() as Number {
        return idOf(_x, _y, _along);
    }

    private function idOf(x as Array<Number>, y as Array<Number>, along as Array<Number>) as Number {
        var middle = x.size() / 2;
        return (x[middle] ^ y[middle]) ^ along[along.size() - 1];
    }

    // Counts what was walked along the route, and returns true at the destination. before is the place before moved.
    private function hasArrived(before as Float?, moved as Float) as Boolean {
        var place = _place as Float;
        if (before != null) {
            var step = place - before;
            if (step.abs() > 1.5 * moved + 50) {
                _approach = 0.0;            // jumped, for example to the other end of a loop
                _isBackwards = false;
                _peak = place;
            } else {
                // Steps back count too, or an inexact position would walk far while one stands.
                _covered = _covered + step < 0 ? 0.0 : _covered + step;
                _approach = _approach + step < 0 ? 0.0 : _approach + step;
            }
        }
        var last = _x.size() - 1;
        var total = _along[last] / 10.0;
        if (_away > OFF_ROUTE || total - place > ARRIVED) {
            return false;
        }
        var needed = total / 2 < COVERED ? total / 2 : COVERED;
        return _covered >= needed && _approach >= (needed < APPROACH ? needed : APPROACH);
    }

    private function ask() as Void {
        System.println("Destination reached");
        Steps.event("Destination reached");
        _askEnd = System.getTimer() + ASK_MS;
        // So it does not ask again before somebody has walked the route again.
        _covered = 0.0;
        _approach = 0.0;
        savePlace();
        Attention.vibrate([new Attention.VibeProfile(100, 400), new Attention.VibeProfile(0, 200),
            new Attention.VibeProfile(100, 400), new Attention.VibeProfile(0, 200),
            new Attention.VibeProfile(100, 400)] as Array<Attention.VibeProfile>);
    }

    // While this is true, the watch asks whether to remove the route.
    function isAsking() as Boolean {
        var end = _askEnd;
        return end != null && System.getTimer() - end < 0;
    }

    // Call with the answer.
    function choose(isYes as Boolean) as Void {
        _askEnd = null;
        if (isYes && _x.size() > 0) {
            remove();
        }
    }

    private function remove() as Void {
        _ended = routeId();
        _endedData = _dataId;
        _isTold = false;
        _tells = 0;
        _nextTell = System.getTimer();
        clear();
        _isComplete = true;
        storeEnd();
    }

    // The phone may be away or the app may be closed before it knows, so this has to be kept.
    private function storeEnd() as Void {
        if (!Switches.isOn(Switches.SAVING)) {
            return;
        }
        try {
            Application.Storage.deleteValue(PLACE_KEY);         // the next walk on this route begins at its start
            Application.Storage.setValue(ENDED_KEY, [_ended, _endedData, _isTold ? 1 : 0, Time.now().value()]
                as Array<Application.Storage.ValueType>);
        } catch (e) {
            System.println("End not saved: " + e.getErrorMessage());
        }
    }

    private function restoreEnd() as Void {
        if (!Switches.isOn(Switches.SAVING)) {
            return;
        }
        try {
            var fields = Application.Storage.getValue(ENDED_KEY);
            // Later, somebody may want to walk the same route again.
            if (fields instanceof Array && fields.size() == 4 && fields[0] != null
                    && Time.now().value() - (fields[3] as Number) < KEEP_SECONDS) {
                _ended = fields[0] as Number;
                _endedData = fields[1] as Number;
                _isTold = (fields[2] as Number) == 1;
            }
        } catch (e) {
            System.println("End not restored: " + e.getErrorMessage());
        }
    }

    // While this is true, the map must not show the route.
    function isEnded() as Boolean {
        return _ended != null;
    }

    // Which route the phone has to deselect, or null.
    function endToTell() as Number? {
        return _isTold || _tells >= MAX_TELLS || System.getTimer() - _nextTell < 0 ? null : _ended;
    }

    // Call when that was sent.
    function onTelling() as Void {
        _tells++;
        _nextTell = System.getTimer() + TELL_MS;
    }

    // Call when the phone has confirmed it.
    function onTold() as Void {
        if (_ended != null && !_isTold) {
            _isTold = true;
            storeEnd();
        }
    }

    // ------------------------------------------------------------ on the walk

    // Call every second. The position is in tiles, which are tileWidth metres wide.
    function follow(x as Double, y as Double, tileWidth as Float, isGood as Boolean, isScreenOff as Boolean) as Void {
        var now = System.getTimer();
        if (_x.size() < 2 || (isScreenOff && now - _checkAt < 0)) {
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
        var before = _place;
        if (_place != null) {
            locate(x, y, tileWidth, expected, false, false);
        }
        if ((_place == null || _away > OFF_ROUTE) && now - _nextSearch >= 0) {
            _nextSearch = now + SEARCH_MS;
            isSearch = true;
            locate(x, y, tileWidth, expected, true, false);
        }
        if (_place == null) {
            return;
        }
        if (hasArrived(before, moved)) {
            ask();
        }
        watchDirection(_place as Float, isSearch);
        if (_isBackwards && _away <= OFF_ROUTE && now - _nextSearch >= 0) {
            _nextSearch = now + SEARCH_MS;
            takeOtherLeg(x, y, tileWidth);
        }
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
            alert(_data[_offsets[_next] + 6], _data[_offsets[_next] + 7]);
            savePlace();
        }
    }

    // Finds the place on the route that is closest, near the last place or along all of it. The last place counts too,
    // because the route may pass here twice. Without a close one, the place stays as it was. With isOther, only parts
    // count that run against the one of the last place and are hardly farther away.
    private function locate(x as Double, y as Double, tileWidth as Float, expected as Float, isSearch as Boolean,
            isOther as Boolean) as Void {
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
        var farthest = isOther ? _away + OTHER_LEG : 2 * FAR;
        var againstX = (_x[_segment + 1] - _x[_segment]) * scaleX;
        var againstY = (_y[_segment + 1] - _y[_segment]) * scaleY;
        var against = Math.sqrt(againstX * againstX + againstY * againstY);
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
            if (isOther && dx * againstX + dy * againstY > -0.7 * against * Math.sqrt(square)) {
                continue;
            }
            var t = square == 0 ? 0.0 : -(ax * dx + ay * dy) / square;
            t = t < 0 ? 0.0 : t > 1 ? 1.0 : t;
            ax += t * dx;
            ay += t * dy;
            var place = (_along[i] + t * length) / 10.0;
            var jump = (place - expected).abs() * JUMP_COST;
            var away = Math.sqrt(ax * ax + ay * ay).toFloat();
            var cost = away + (jump > MAX_JUMP_COST ? MAX_JUMP_COST : jump);
            if (cost < least && away <= farthest) {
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

    // Somebody who walks against the route may be on another part of it, where it comes back the same way. The first
    // position does not tell which of the two it is, and one may also turn back early.
    private function takeOtherLeg(x as Double, y as Double, tileWidth as Float) as Void {
        var away = _away;
        var place = _place as Float;
        locate(x, y, tileWidth, place, true, true);
        if (_away > FAR) {
            _away = away;                   // there is none
            return;
        }
        System.println("Other leg, from " + place.toNumber() + " to " + (_place as Float).toNumber());
        _isBackwards = false;
        _peak = _place as Float;
        _approach = 0.0;
    }

    private function findNext(place as Float) as Void {
        var next = _next < _from.size() ? _next : _from.size();
        while (next > 0 && !isPassed(next - 1, place)) {
            next--;
        }
        while (next < _from.size() && isPassed(next, place)) {
            next++;
        }
        _next = next;
    }

    private function isPassed(hint as Number, place as Float) as Boolean {
        var margin = PASSED.toFloat();
        if (hint + 1 < _from.size()) {
            var gap = (_from[hint + 1] - _to[hint]) / 30.0;
            margin = gap < margin ? gap : margin;
        }
        return place > _to[hint] / 10.0 + margin;
    }

    // Metres to the next turn, or null if there is none or the person does not follow the route.
    private function distance() as Number? {
        var place = _place;
        if (place == null || !_hasLast || _away > OFF_ROUTE || _isBackwards || _next >= _from.size()) {
            return null;
        }
        var left = (_from[_next] / 10.0 - place).toNumber();
        return left < 0 ? 0 : left;
    }

    // While this is true, the position matters also with the screen off.
    function isNear() as Boolean {
        var place = _place;
        if (place != null && _x.size() > 0 && _away <= OFF_ROUTE && _along[_along.size() - 1] / 10.0 - place < SHOW) {
            return true;                    // the destination
        }
        var left = distance();
        return left != null && left < SHOW;
    }

    // The turns in their order: one long vibration for left, two short ones for right. mask has a bit for each left one.
    private function alert(count as Number, mask as Number) as Void {
        var parts = [] as Array<Attention.VibeProfile>;
        var names = "";
        for (var i = 0; i < count; i++) {
            var isLeft = (mask >> i) & 1 == 1;
            var next = [] as Array<Attention.VibeProfile>;
            if (i > 0) {
                next.add(new Attention.VibeProfile(0, 700));
            }
            next.add(new Attention.VibeProfile(100, isLeft ? 800 : 200));
            if (!isLeft) {
                next.add(new Attention.VibeProfile(0, 200));
                next.add(new Attention.VibeProfile(100, 200));
            }
            if (parts.size() + next.size() > MAX_PARTS) {
                break;
            }
            parts.addAll(next);
            names += isLeft ? " left" : " right";
        }
        System.println("Hint " + _next + names);
        Attention.vibrate(parts);
    }

    // The place on the route, in parts of a tile.
    private function placeAt(along as Number) as Array<Number> {
        var i = 1;
        while (i < _along.size() - 1 && _along[i] < along) {
            i++;
        }
        var length = _along[i] - _along[i - 1];
        var t = length == 0 ? 0.0 : (along - _along[i - 1]) / length.toFloat();
        return [(_x[i - 1] + (_x[i] - _x[i - 1]) * t).toNumber(), (_y[i - 1] + (_y[i] - _y[i - 1]) * t).toNumber()] as Array<Number>;
    }

    // A circle on the map around the turns that the hint is about. Position, scales and angle are those of the map.
    function drawCircle(dc as Dc, x as Double, y as Double, scaleX as Float, scaleY as Float, angle as Float) as Void {
        if (text() == null) {
            return;
        }
        if (_circled != _next) {
            _circled = _next;
            _ends = placeAt(_from[_next]);
            _ends.addAll(placeAt(_to[_next]));
        }
        var firstX = ((_ends[0] / STEPS - x) * scaleX).toFloat();
        var firstY = ((_ends[1] / STEPS - y) * scaleY).toFloat();
        var lastX = ((_ends[2] / STEPS - x) * scaleX).toFloat();
        var lastY = ((_ends[3] / STEPS - y) * scaleY).toFloat();
        var least = CIRCLE_METRES * scaleY / Shapes.TILE_METRES;
        var apart = Math.sqrt((lastX - firstX) * (lastX - firstX) + (lastY - firstY) * (lastY - firstY));
        var radius = (least > CIRCLE ? least : CIRCLE) + apart / 2;
        var east = (firstX + lastX) / 2;
        var south = (firstY + lastY) / 2;
        var middle = dc.getWidth() / 2;
        var atX = middle + east * Math.cos(angle) - south * Math.sin(angle);
        var atY = middle + east * Math.sin(angle) + south * Math.cos(angle);
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
        dc.setPenWidth(8);
        dc.drawCircle(atX, atY, radius);
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_TRANSPARENT);
        dc.setPenWidth(4);
        dc.drawCircle(atX, atY, radius);
        dc.setPenWidth(1);
    }

    // The direction of the way to the first turn of a hint, in radians from north.
    private function arrival(offset as Number) as Float {
        var first = offset + HINT;
        // The first other path begins at that turn.
        var turn = _data[offset + 9] > 0 ? first + 2 * _data[offset + 8] : first + 2;
        var east = signed(_data[turn]) - signed(_data[first]);
        var south = signed(_data[turn + 1]) - signed(_data[first + 1]);
        return east == 0 && south == 0 ? 0.0 : Math.atan2(east, -south).toFloat();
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

    // The shape of the route at the turns with the other paths there, and the distance. North is up like on the map, or
    // while the map turns, one arrives from below. This is below the position, where the map shows what lies behind.
    function draw(dc as Dc, northUp as Boolean) as Void {
        var text = text();
        if (text == null) {
            return;
        }
        var offset = _offsets[_next];
        var radius = _data[offset + 6] > 1 ? LARGE : SMALL;
        var width = dc.getWidth();
        var font = Graphics.FONT_SMALL;
        // Always wide enough for the longest text, so that it does not move, and as low as the round screen allows.
        var textWidth = dc.getTextWidthInPixels(SHOW + " m", font);
        var left = (width - textWidth - 2 * radius - 14) / 2;
        var side = width / 2 - left + 12 - CORNER;
        var reach = width / 2 - EDGE - CORNER;
        var y = (dc.getHeight() / 2 + Math.sqrt(reach * reach - side * side)).toNumber() + CORNER - 4 - radius;
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
        dc.fillRoundedRectangle(left - 12, y - radius - 4, textWidth + 2 * radius + 38, 2 * radius + 8, CORNER);
        dc.setPenWidth(1);
        dc.setColor(Graphics.COLOR_DK_GRAY, Graphics.COLOR_TRANSPARENT);
        dc.drawRoundedRectangle(left - 12, y - radius - 4, textWidth + 2 * radius + 38, 2 * radius + 8, CORNER);
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_TRANSPARENT);
        dc.drawText(left + 2 * radius + 14 + textWidth / 2, y, font, text, Graphics.TEXT_JUSTIFY_CENTER | Graphics.TEXT_JUSTIFY_VCENTER);

        var count = _data[offset + 8];
        var angle = northUp ? 0.0 : -arrival(offset);
        var points = [] as Array<Point2D>;
        var cos = Math.cos(angle) * radius / SIZE;
        var sin = Math.sin(angle) * radius / SIZE;
        var end = offset + HINT + 2 * count + 4 * _data[offset + 9];
        for (var i = offset + HINT; i < end; i += 2) {
            var east = signed(_data[i]);
            var south = signed(_data[i + 1]);
            points.add([left + radius + east * cos - south * sin, y + east * sin + south * cos] as Point2D);
        }
        dc.setPenWidth(5);
        dc.setColor(0x787878, Graphics.COLOR_TRANSPARENT);
        for (var i = count; i + 1 < points.size(); i += 2) {
            dc.drawLine(points[i][0], points[i][1], points[i + 1][0], points[i + 1][1]);
        }
        // The last part of the route is the arrow.
        var tip = points[count - 1];
        var before = points[count - 2];
        var dx = tip[0] - before[0];
        var dy = tip[1] - before[1];
        var length = Math.sqrt(dx * dx + dy * dy);
        if (length < 1) {
            length = 1.0;
        }
        dx = dx * HEAD / length;
        dy = dy * HEAD / length;
        var base = [tip[0] - dx, tip[1] - dy] as Point2D;
        points[count - 1] = base;
        dc.setColor(0xFF00AA, Graphics.COLOR_TRANSPARENT);
        dc.setPenWidth(6);
        for (var i = 0; i + 1 < count; i++) {
            dc.drawLine(points[i][0], points[i][1], points[i + 1][0], points[i + 1][1]);
            if (i > 0) {
                dc.fillCircle(points[i][0], points[i][1], 3);
            }
        }
        dc.fillPolygon([tip, [base[0] - dy * 0.6, base[1] + dx * 0.6], [base[0] + dy * 0.6, base[1] - dx * 0.6]] as Array<Point2D>);
        dc.setPenWidth(1);
    }
}
