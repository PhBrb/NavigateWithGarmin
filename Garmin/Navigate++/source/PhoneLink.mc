import Toybox.Attention;
import Toybox.Communications;
import Toybox.Lang;
import Toybox.Math;
import Toybox.PersistedContent;
import Toybox.StringUtil;
import Toybox.System;

// Asks the phone for missing tiles, one request at a time. Because the watch asks for exactly what
// it lacks, a lost message needs no special handling: the tile is simply still missing next time.
//
// There are two ways to ask, a web request to the phone app and a message. Which of them works depends
// on the version of Garmin Connect, so the link tries both until one has worked and then stays with it.
// Web requests are preferred. They also fail when the phone app is closed for a while, so a link that has
// changed to messages tries a web request now and then.
//
// The first answer brings the styles. Without them the watch does not know how to draw a map.
class PhoneLink {
    private const PROTOCOL = 4;
    private const URL = "http://127.0.0.1:28517/tiles";
    private const MAX_TILES = 12;
    private const IDLE_SECONDS = 30;        // between questions while the screen is off
    private const TIMEOUT_MS = 20000;
    private const RETRY_MS = 1000;          // doubles with every failure in a row
    private const MAX_RETRY_MS = 8000;
    private const FAILURES_TO_REPORT = 2;   // a single failure is nothing to worry the user with
    private const FAILURES_TO_CHANGE = 4;   // before giving up on a way that has worked

    private const INFO_LEVEL = 8;           // instead of a level, asks for the lines of the info page
    private const INFO_MS = 5000;
    private const WAY_LEVEL = 7;            // instead of a level, asks for the way back to the route
    private const WAY_RETRY_MS = 4000;
    private const TURNS_LEVEL = 6;          // instead of a level, asks for the turns of the route
    private const ENDED_LEVEL = 5;          // instead of a level, tells which route is finished

    private const PROBE_TIMEOUT_MS = 8000;
    private const PROBE_PAUSE_MS = 60000;   // doubles with every failure in a row
    private const MAX_PROBE_PAUSE_MS = 960000;

    // How the app ended before, for the phone's log, until the phone has it. Only goes by web request.
    var lastRun as Array<String>?;
    private var _webStep as Array?;

    // The lines that the phone adds to the info page, names and values in turn. It may send any number.
    var infoLines as Array<String> = [] as Array<String>;
    var walkingSpeed as Float?;             // metres per second, for the time of arrival
    private var _infoTime as Number = 0;
    private var _infoOpen as Boolean = false;
    private var _nextInfo as Number = 0;

    var wayBack as WayBack = new WayBack();
    var turns as Turns = new Turns();

    private var _cache as TileCache;
    private var _onTile as Method(tile as Tile?) as Void;
    private var _onPosition as Method(data as Array) as Void;
    private var _isIdle as Boolean = false;
    private var _dataId as Number = 0;      // 0: ask for the styles
    private var _waiting as Boolean = false;
    private var _useWeb as Boolean = true;
    private var _hasWorked as Boolean = false;      // the way in use
    private var _failures as Number = 0;            // in a row
    private var _isProbing as Boolean = false;      // waiting for a web request while messages work
    private var _probePause as Number = PROBE_PAUSE_MS;
    private var _nextProbe as Number = 0;
    private var _webError as Number = 0;            // of the last web request that failed, for the phone's log
    private var _tilesPerRequest as Number = MAX_TILES;
    private var _notBefore as Number;       // while waiting this is the timeout
    private var _nextCheck as Number;
    private var _x as Double = 0.0d;
    private var _y as Double = 0.0d;
    private var _reachX as Double = 0.0d;
    private var _reachY as Double = 0.0d;
    private var _visible as Double = 0.0d;
    private var _level as Number = 0;

    var styles as StyleSheet?;
    private var _styleBytes as ByteArray?;
    private var _isRouteHidden as Boolean = false;

    // A text from the phone and the time until which it is shown.
    private var _notice as String?;
    private var _noticeEnd as Number = 0;

    // True after the phone has answered and until several requests stay without an answer.
    var connected as Boolean = false;
    var answerTime as Number?;              // of the last answer that confirmed the styles
    private var _onGoodbye as (Method() as Void)?;
    var error as Number?;                   // of the last failure, a code of Toybox.Communications
    var loading as Boolean = false;         // also true for tiles that are only loaded ahead
    var loadingVisible as Boolean = false;

    function initialize(cache as TileCache, onTile as Method(tile as Tile?) as Void,
            onPosition as Method(data as Array) as Void) {
        _cache = cache;
        _onPosition = onPosition;
        _onTile = onTile;
        _notBefore = System.getTimer();
        _nextCheck = _notBefore;
        _useWeb = Switches.isOn(Switches.WEB);
        if (Switches.isOn(Switches.MESSAGES)) {
            Communications.registerForPhoneAppMessages(method(:onPhone) as Communications.PhoneMessageCallback);
        }
    }

    function notice() as String? {
        return _notice != null && System.getTimer() - _noticeEnd < 0 ? _notice : null;
    }

    // While the info page is open, this asks the phone for its lines every few seconds.
    function setInfoOpen(isOpen as Boolean) as Void {
        _infoOpen = isOpen;
        _nextInfo = System.getTimer();
    }

    function isInfoCurrent() as Boolean {
        return infoLines.size() > 0 && System.getTimer() - _infoTime < 6 * INFO_MS;
    }

    // Call regularly. The position and the reach around it are in tiles. Without a position this only
    // gets the styles.
    function update(located as Boolean, x as Double, y as Double, reachX as Double, reachY as Double,
            visible as Double, level as Number) as Void {
        _x = x;
        _y = y;
        _reachX = reachX;
        _reachY = reachY;
        _visible = visible;
        _level = level;
        var now = System.getTimer();
        if (_styleBytes != null && turns.isEnded() != _isRouteHidden) {
            makeStyles(_styleBytes as ByteArray);
        }
        if (now - _notBefore < 0) {
            return;
        }
        if (_waiting) {
            onFailure(Communications.BLE_CONNECTION_UNAVAILABLE);
            return;
        }
        if (!_useWeb && !Switches.isOn(Switches.MESSAGES)) {
            return;             // both ways are switched off
        }
        if (canChange() && !_useWeb && _hasWorked && !_isIdle && now - _nextProbe >= 0) {
            // Without tiles the answer is short, so that a failure does not take long to notice.
            _isProbing = true;
            _waiting = true;
            _notBefore = now + PROBE_TIMEOUT_MS;
            askByWeb([PROTOCOL, _dataId, level, -1, -1] as Array<Number>);
            return;
        }
        _isProbing = false;
        var ended = turns.endToTell();
        if (ended != null && connected && _dataId != 0) {
            turns.onTelling();
            _waiting = _useWeb;         // an older phone app ignores it as a message
            _notBefore = now + (_useWeb ? TIMEOUT_MS : WAY_RETRY_MS);
            var news = header(ENDED_LEVEL, located);
            news.add(ended);
            ask(news);
            return;
        }
        var answer = wayBack.answerToSend();
        if (answer != null && located && _dataId != 0) {
            wayBack.onSent();
            _waiting = _useWeb;         // an older phone app ignores it as a message
            _notBefore = now + (_useWeb ? TIMEOUT_MS : WAY_RETRY_MS);
            var reply = header(WAY_LEVEL, true);
            reply.add(answer);
            ask(reply);
            return;
        }
        if (_infoOpen && _dataId != 0 && now - _nextInfo >= 0) {
            _nextInfo = now + INFO_MS;
            // Phone apps before 2.11 ignore this as a message, which must not look like a lost phone.
            _waiting = _useWeb;
            _notBefore = now + (_useWeb ? TIMEOUT_MS : RETRY_MS);
            var question = header(INFO_LEVEL, located);
            var speed = walkingSpeed;
            question.add(speed == null ? 0 : (speed * 100).toNumber());
            ask(question);
            return;
        }
        var styles = self.styles;
        var missing = [] as Array<Number>;
        loadingVisible = false;
        if (located && _dataId != 0) {
            if (reachX > 0) {
                _cache.shape = reachY / reachX;
            }
            missing = findMissing(reachX, reachY, level);
        }
        loading = missing.size() > 0;
        if (_dataId != 0 && !loadingVisible) {
            var from = turns.question(_dataId);
            if (from != null) {
                turns.onSent();
                _waiting = _useWeb;     // an older phone app ignores it as a message
                _notBefore = now + (_useWeb ? TIMEOUT_MS : WAY_RETRY_MS);
                var request = header(TURNS_LEVEL, located);
                request.add(from);
                ask(request);
                return;
            }
        }
        if (!loading && _dataId != 0 && now - _nextCheck < 0) {
            return;
        }
        // As a message, a question without tiles gets no answer when nothing is new. To find out whether
        // messages work, ask for a tile again.
        if (!loading && located && _dataId != 0 && !_useWeb && !_hasWorked) {
            missing = [Math.floor(x).toNumber(), Math.floor(y).toNumber()] as Array<Number>;
            level = 0;              // so that it does not replace a tile with more in it
        }
        // Without tiles this only asks whether the route, the maps and the styles are still the same.
        // The phone does not need the position for the tiles, but may use it for texts.
        var numbers = header(level, located);
        numbers.addAll(missing);
        if (_webError != 0) {
            numbers.add(_webError);     // an odd number of values after the header, older phone apps ignore it
        }
        if (loading || _dataId == 0 || _useWeb || !_hasWorked) {
            _waiting = true;
            _notBefore = now + TIMEOUT_MS;
        }
        var pause = styles == null ? 60 : styles.checkSeconds;
        // Close to a turn, the watch may need the position from the phone also while the screen is off.
        _nextCheck = now + (_isIdle && pause < IDLE_SECONDS && !turns.isNear() ? IDLE_SECONDS : pause) * 1000;
        ask(numbers);
    }

    private function header(level as Number, located as Boolean) as Array<Number> {
        return [PROTOCOL, _dataId, level,
            located ? (_x * 256).toNumber() : -1, located ? (_y * 256).toNumber() : -1] as Array<Number>;
    }

    private function ask(numbers as Array<Number>) as Void {
        if (_useWeb) {
            askByWeb(numbers);
        } else {
            Steps.did("Asking by message");
            var message = ["q"] as Array<Communications.TransmitType>;
            message.addAll(numbers);
            Communications.transmit(message, null, new SendListener(method(:onSendFailed)));
        }
    }

    private function askByWeb(numbers as Array<Number>) as Void {
        var query = numbers[0].toString();
        for (var i = 1; i < numbers.size(); i++) {
            query += "," + numbers[i];
        }
        var parameters = { "q" => query };
        var report = lastRun;
        if (report != null) {
            parameters["e"] = report[0];
            parameters["d"] = report[1];
            if (report.size() > 2) {
                parameters["s"] = report[2];
            }
        }
        _webStep = Steps.begin("Asking by web");
        Communications.makeWebRequest(URL, parameters, {
            :method => Communications.HTTP_REQUEST_METHOD_GET,
            :responseType => Communications.HTTP_RESPONSE_CONTENT_TYPE_JSON
        }, method(:onWeb));
    }

    // Tells the phone that the person closes the app, and calls onDone when it knows. Returns false if there is
    // nobody to tell.
    function sayGoodbye(onDone as Method() as Void) as Boolean {
        // An answer may be missing for a moment, but the phone still has to know.
        if (!(connected || System.getDeviceSettings().phoneConnected)
                || !(Switches.isOn(Switches.WEB) || Switches.isOn(Switches.MESSAGES))) {
            return false;
        }
        _onGoodbye = onDone;
        if (_useWeb) {
            Communications.makeWebRequest(URL, { "q" => PROTOCOL + "," + _dataId + ",0,-1,-1", "b" => "1" }, {
                :method => Communications.HTTP_REQUEST_METHOD_GET,
                :responseType => Communications.HTTP_RESPONSE_CONTENT_TYPE_JSON
            }, method(:onGoodbye));
        } else {
            Communications.transmit(["b"] as Array<Communications.TransmitType>, null, new GoodbyeListener(onDone));
        }
        return true;
    }

    function onGoodbye(code as Number, data as Dictionary or String or PersistedContent.Iterator or Null) as Void {
        var onDone = _onGoodbye;
        if (onDone != null) {
            onDone.invoke();
        }
    }

    // The nearest missing tiles as x, y, x, y, ... Those in the corners of the square around the position are left
    // out, because the screen is round.
    private function findMissing(reachX as Double, reachY as Double, level as Number) as Array<Number> {
        var found = [] as Array<Number>;
        var distances = [] as Array<Double>;
        var lastX = Math.floor(_x + reachX).toNumber();
        var lastY = Math.floor(_y + reachY).toNumber();
        var limit = null as Double?;
        var knowsLimit = false;
        for (var ty = Math.floor(_y - reachY).toNumber(); ty <= lastY; ty++) {
            for (var tx = Math.floor(_x - reachX).toNumber(); tx <= lastX; tx++) {
                if (_cache.covers(tx, ty, level)) {
                    continue;
                }
                if (reachX > 0) {
                    var outX = outside(tx, _x) / reachX;
                    var outY = outside(ty, _y) / reachY;
                    if (outX * outX + outY * outY >= 1) {
                        continue;
                    }
                }
                if (!knowsLimit) {
                    limit = _cache.limit(_x, _y);
                    knowsLimit = true;
                }
                var d = _cache.distance(tx, ty, _x, _y);
                if (limit != null && d >= limit && _cache.get(tx, ty) == null) {
                    continue;
                }
                if (tx + 1 > _x - reachX * _visible && tx < _x + reachX * _visible
                        && ty + 1 > _y - reachY * _visible && ty < _y + reachY * _visible) {
                    loadingVisible = true;
                }
                var i = distances.size();
                if (i == _tilesPerRequest) {
                    if (d >= distances[i - 1]) {
                        continue;
                    }
                    i--;
                } else {
                    distances.add(d);
                    found.addAll([tx, ty] as Array<Number>);
                }
                while (i > 0 && distances[i - 1] > d) {
                    distances[i] = distances[i - 1];
                    found[2 * i] = found[2 * i - 2];
                    found[2 * i + 1] = found[2 * i - 1];
                    i--;
                }
                distances[i] = d;
                found[2 * i] = tx;
                found[2 * i + 1] = ty;
            }
        }
        return found;
    }

    // How far a place is from the nearer edge of a tile, along one direction.
    private function outside(tile as Number, place as Double) as Double {
        return place < tile ? tile - place : (place > tile + 1 ? place - tile - 1 : 0.0d);
    }

    // The view notices new styles and draws the map again.
    private function makeStyles(bytes as ByteArray) as Void {
        var sheet = new StyleSheet(bytes);
        _isRouteHidden = turns.isEnded();
        if (_isRouteHidden) {
            sheet.hideRoute();
        }
        styles = sheet;
        _styleBytes = bytes;
    }

    // Adds what this knows, or returns false if the phone has not answered yet.
    function saveTo(state as SavedState) as Boolean {
        var bytes = _styleBytes;
        if (bytes == null || _dataId == 0) {
            return false;
        }
        state.styles = bytes;
        state.dataId = _dataId;
        state.useWeb = _useWeb;
        return true;
    }

    // If the phone has other data by now, its first answer replaces all this.
    function restore(state as SavedState) as Void {
        try {
            makeStyles(state.styles);
        } catch (e) {
            return;
        }
        _dataId = state.dataId;
        _useWeb = canChange() ? state.useWeb : Switches.isOn(Switches.WEB);
        _hasWorked = true;
        _nextProbe = System.getTimer();
        turns.restore(_dataId);
        for (var i = 0; i < state.tiles.size(); i++) {
            _cache.put(state.tiles[i], _x, _y);
        }
    }

    // Call when the app is on the screen again. Meanwhile the clock stood still and answers may have got
    // lost, which says nothing about the phone.
    function resume() as Void {
        _waiting = false;
        _failures = 0;
        _notBefore = System.getTimer();
    }

    // While the screen is off, there is no hurry to get the position from the phone.
    function setIdle(isIdle as Boolean) as Void {
        _isIdle = isIdle;
        if (!isIdle) {
            _nextCheck = System.getTimer();
        }
    }

    function onSendFailed() as Void {
        if (!_waiting) {
            return;     // the answer has come, or none was expected
        }
        onFailure(Communications.UNKNOWN_ERROR);
    }

    private function canChange() as Boolean {
        return Switches.isOn(Switches.WEB) && Switches.isOn(Switches.MESSAGES);
    }

    private function onFailure(code as Number) as Void {
        System.println("No answer: " + code + (_useWeb || _isProbing ? " web" : " message"));
        Steps.did("No answer, " + code);
        if (_useWeb || _isProbing) {
            _webError = code;
            var report = lastRun;
            if (report != null && report.size() > 2) {
                lastRun = report.slice(0, 2);       // in case the long text was the reason
            }
        }
        if (_isProbing) {               // messages still work
            _isProbing = false;
            _waiting = false;
            _notBefore = System.getTimer();
            _nextProbe = _notBefore + _probePause;
            _probePause = _probePause * 2 > MAX_PROBE_PAUSE_MS ? MAX_PROBE_PAUSE_MS : _probePause * 2;
            return;
        }
        error = code;
        _waiting = false;
        _failures++;
        if (_failures >= FAILURES_TO_REPORT) {
            connected = false;
        }
        if (code == Communications.NETWORK_RESPONSE_TOO_LARGE || code == Communications.NETWORK_RESPONSE_OUT_OF_MEMORY) {
            _tilesPerRequest = _tilesPerRequest > 1 ? _tilesPerRequest / 2 : 1;
        }
        var pause = RETRY_MS;
        for (var i = 1; i < _failures && pause < MAX_RETRY_MS; i++) {
            pause *= 2;
        }
        if (!_hasWorked || _failures >= FAILURES_TO_CHANGE) {
            _useWeb = canChange() ? !_useWeb : _useWeb;
            _hasWorked = false;
            _nextProbe = System.getTimer() + _probePause;
        }
        _notBefore = System.getTimer() + pause;
        _nextCheck = _notBefore;    // try again even if no tiles are missing
    }

    private function onAnswer() as Void {
        connected = true;
        error = null;
        _failures = 0;
        _hasWorked = true;
    }

    function onWeb(code as Number, data as Dictionary or String or PersistedContent.Iterator or Null) as Void {
        Steps.finish(_webStep);
        if (code == 200 && data instanceof Dictionary && data["m"] instanceof Array) {
            if (!_useWeb) {
                System.println("Back to web requests");
            }
            _useWeb = true;
            _isProbing = false;
            lastRun = null;
            _probePause = PROBE_PAUSE_MS;
            receive(data["m"] as Array);
            if (data["p"] instanceof Array) {
                _onPosition.invoke(data["p"] as Array);
            }
            if (data["w"] instanceof Array) {
                onWay(data["w"] as Array, false);
            }
        } else if (_useWeb || _isProbing) {
            onFailure(code);
        }                               // otherwise it is late, and messages are in use by now
    }

    private function onWay(data as Array, isAnswer as Boolean) as Void {
        try {
            wayBack.onState(data, isAnswer);
        } catch (e) {
            System.println("Ignored way: " + e.getErrorMessage());
            return;
        }
        var pause = wayBack.checkPause(_isIdle);
        var next = System.getTimer() + (pause == null ? 0 : pause);
        if (pause != null && next - _nextCheck < 0) {
            _nextCheck = next;
        }
    }

    function onPhone(message as Communications.PhoneAppMessage) as Void {
        receive(message.data as Array);
    }

    private function receive(data as Array) as Void {
        var step = Steps.begin("Reading an answer");
        try {
            read(data);
        } catch (e) {
            // A damaged message is as good as a lost one.
            System.println("Ignored message: " + e.getErrorMessage());
        }
        if (_dataId != 0) {
            answerTime = System.getTimer();
        }
        Steps.finish(step);
    }

    private function read(data as Array) as Void {
        var type = data[0] as String;
        if (type.equals("m")) {
            _notice = data[1] as String;
            _noticeEnd = System.getTimer() + (data[2] as Number) * 1000;
            if ((data[3] as Number) == 1) {
                Attention.vibrate([new Attention.VibeProfile(75, 500)] as Array<Attention.VibeProfile>);
            }
            connected = true;
            return;
        }
        if (type.equals("p")) {
            onAnswer();
            _onPosition.invoke(data.slice(1, null));
            return;
        }
        if (type.equals("w")) {
            onAnswer();
            _waiting = false;
            _notBefore = System.getTimer();
            onWay(data.slice(1, null), true);
            return;
        }
        var dataId = data[1] as Number;
        if (type.equals("s")) {
            turns.onData(dataId);
            makeStyles(decode(data[2] as String));
            _dataId = dataId;
            _cache.clear();
            _onTile.invoke(null);
        } else if (type.equals("t")) {
            if (dataId == _dataId) {
                for (var i = 3; i + 2 < data.size(); i += 3) {
                    var text = data[i + 2] as String;
                    var tile = new Tile(data[i] as Number, data[i + 1] as Number, data[2] as Number,
                        text.length() > 0 ? decode(text) : null);
                    _cache.put(tile, _x, _y);
                    _onTile.invoke(tile);
                }
            } else {
                _dataId = 0;
            }
        } else if (type.equals("i")) {
            if (dataId == _dataId) {
                infoLines = data.slice(2, null) as Array<String>;
                _infoTime = System.getTimer();
            }
            if (!_useWeb) {             // the answer for a tile may still be on its way
                onAnswer();
                return;
            }
        } else if (type.equals("n")) {
            if (dataId == _dataId) {
                var part = data[4] as String;
                turns.onPart(dataId, data[2] as Number, data[3] as Number, part.length() > 0 ? decode(part) : []b);
            }
        } else if (type.equals("e")) {
            turns.onTold();
            _nextCheck = System.getTimer();     // the phone has other data in a moment
        } else if (type.equals("r")) {
            // The phone sends this by itself, so it does not tell whether the watch reaches the phone.
            connected = true;
            if (dataId != _dataId) {
                _dataId = 0;
            }
            return;
        } else {
            return;
        }
        onAnswer();
        _waiting = false;
        _notBefore = System.getTimer();
        if (type.equals("t") && loading) {      // ask for the next tiles at once
            update(true, _x, _y, _reachX, _reachY, _visible, _level);
        }
    }

    private function decode(text as String) as ByteArray {
        return StringUtil.convertEncodedString(text, {
            :fromRepresentation => StringUtil.REPRESENTATION_STRING_BASE64,
            :toRepresentation => StringUtil.REPRESENTATION_BYTE_ARRAY
        }) as ByteArray;
    }
}

class GoodbyeListener extends Communications.ConnectionListener {
    private var _onDone as Method() as Void;

    function initialize(onDone as Method() as Void) {
        ConnectionListener.initialize();
        _onDone = onDone;
    }

    function onComplete() as Void {
        _onDone.invoke();
    }

    function onError() as Void {
        _onDone.invoke();
    }
}

class SendListener extends Communications.ConnectionListener {
    private var _onFailure as Method() as Void;

    function initialize(onFailure as Method() as Void) {
        ConnectionListener.initialize();
        _onFailure = onFailure;
    }

    function onError() as Void {
        _onFailure.invoke();
    }
}
