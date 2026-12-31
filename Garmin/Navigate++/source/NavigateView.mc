import Toybox.Graphics;
import Toybox.Lang;
import Toybox.Math;
import Toybox.Position;
import Toybox.Sensor;
import Toybox.System;
import Toybox.Timer;
import Toybox.WatchUi;

class NavigateView extends WatchUi.View {
    private const LOAD_AHEAD_METRES = 700.0;
    private const COMPASS_STEP = 0.07;      // radians, about 4 degrees; the compass never keeps quite still
    private const TICK_MS = 250;            // for turning; everything else happens once a second
    private const GOODBYE_MS = 1000;
    private const CLOSE_MS = 3000;          // for the second press of the back button
    private const SAVED_TILES = 40;
    private const SAVED_BYTES = 80000;
    private const MAX_INFO_LINES = 6;
    private const MAX_DRIFT = 30.0;         // pixels, half of what the larger picture allows

    var locator as Locator;

    private var _cache as TileCache;
    private var _link as PhoneLink;
    private var _renderer as MapRenderer?;
    private var _clock as Timer.Timer;
    private var _drawing as Timer.Timer;
    private var _compassOn as Boolean = false;
    private var _backButton as Boolean = false;
    private var _backTime as Number?;           // of a first press that waits for the second one
    private var _swipes as Number = 0;          // to the right, for the phone's log
    private var _infoOpen as Boolean = false;
    private var _shownInfo as String?;
    private var _isDrawing as Boolean = false;
    private var _mapStep as Array?;
    private var _screenMode as Number?;
    private var _ticks as Number = 0;
    private var _ticksPerSecond as Number = 4;
    private var _redraw as Boolean = true;

    private var _x as Double = 0.0d;        // position in tiles
    private var _y as Double = 0.0d;
    private var _tileWidth as Float = 1.0;  // metres from east to west
    private var _located as Boolean = false;
    private var _accuracy as Number = Position.QUALITY_NOT_AVAILABLE;
    private var _positionTime as Number = 0;
    private var _screen as Number = 0;
    private var _direction as Direction;
    private var _speed as WalkingSpeed = new WalkingSpeed();
    private var _batteryUse as BatteryUse = new BatteryUse();
    private var _hasTurned as Boolean = false;
    private var _isScreenOff as Boolean = false;
    private var _zoom as Number = 0;
    private var _styles as StyleSheet?;     // from the phone, there is no map without it
    private var _northUp as Boolean = false;

    // What the screen shows. It is only refreshed when this changes.
    private var _shownX as Double = 0.0d;
    private var _shownY as Double = 0.0d;
    private var _shownMinute as Number = -1;
    private var _shownTime as String = "";
    private var _shownStatus as String?;
    private var _shownReading as Float?;
    private var _shownNotice as String?;
    private var _shownTurn as String?;

    private var _arrived as String;
    private var _pressAgain as String;
    private var _waitingForGps as String;
    private var _waitingForPhone as String;
    private var _loadingMap as String;
    private var _battery as String;
    private var _yes as String;
    private var _no as String;
    private var _shownWay as Number = 0;
    private var _shownArrival as Boolean = false;

    function initialize() {
        View.initialize();
        locator = new Locator(method(:setPosition));
        _direction = new Direction();
        _cache = new TileCache();
        _link = new PhoneLink(_cache, method(:onTile), locator.method(:onPhoneFix));
        _arrived = WatchUi.loadResource(Rez.Strings.Arrived) as String;
        _pressAgain = WatchUi.loadResource(Rez.Strings.PressAgain) as String;
        _waitingForGps = WatchUi.loadResource(Rez.Strings.WaitingForGps) as String;
        _waitingForPhone = WatchUi.loadResource(Rez.Strings.WaitingForPhone) as String;
        _loadingMap = WatchUi.loadResource(Rez.Strings.LoadingMap) as String;
        _battery = WatchUi.loadResource(Rez.Strings.Battery) as String;
        _yes = WatchUi.loadResource(Rez.Strings.Yes) as String;
        _no = WatchUi.loadResource(Rez.Strings.No) as String;
        _clock = new Timer.Timer();
        _drawing = new Timer.Timer();
    }

    function save() as Void {
        var step = Steps.begin("Saving the map");
        var state = new SavedState();
        if (Switches.isOn(Switches.SAVING) && _located && _link.saveTo(state)) {
            state.lat = 90.0d - _y / Shapes.TILES_PER_DEGREE;
            state.lon = _x / Shapes.TILES_PER_DEGREE - 180.0d;
            state.zoom = _zoom;
            state.northUp = _northUp;
            state.tiles = _cache.nearest(_x, _y, SAVED_TILES, SAVED_BYTES);
            state.save();
        }
        _link.turns.savePlace();
        Steps.finish(step);
    }

    // Shows what the app showed when it was closed. The arrow is grey until there is a new position.
    // Returns when that was, in seconds, or 0.
    function restore() as Number {
        var state = new SavedState();
        _northUp = !Switches.isOn(Switches.TURNING);
        if (!Switches.isOn(Switches.SAVING) || !state.load()) {
            return 0;
        }
        setPosition(state.lat, state.lon, Position.QUALITY_NOT_AVAILABLE, null, null);
        _link.restore(state);
        takeStyles();
        var styles = _styles;
        if (styles != null && state.zoom < styles.metresPerPixel.size()) {
            _zoom = state.zoom;
        }
        _northUp = _northUp || state.northUp;
        return state.time;
    }

    function onLayout(dc as Dc) as Void {
        _screen = dc.getWidth();
        if (Switches.isOn(Switches.PICTURE)) {
            _renderer = new MapRenderer(_cache, _screen);
        }
    }

    // Call when the back button is pressed on the map. Only a second press closes the app, because the first may
    // be an accident.
    function onBackButton() as Boolean {
        if (_backButton || isClosing()) {
            return close();
        }
        _backTime = System.getTimer();
        WatchUi.requestUpdate();
        return true;
    }

    private function isClosing() as Boolean {
        var time = _backTime;
        return time != null && System.getTimer() - time < CLOSE_MS;
    }

    // Closes the app because the person wants it.
    // Tells the phone, so that it does not offer to open the app again. This closes the app as soon as the phone
    // has heard it, or after a moment, or when this is called again.
    function close() as Boolean {
        if (_backButton) {
            exit();
            return true;
        }
        _backButton = true;
        if (_link.sayGoodbye(method(:exit))) {
            _clock.stop();
            _clock.start(method(:exit), GOODBYE_MS, false);
        } else {
            exit();         // while recording, the watch leaves closing the app to the app
        }
        return true;
    }

    function exit() as Void {
        System.exit();
    }

    // The info page covers the map, which goes on loading and following below it.
    function openInfo() as Void {
        _swipes++;
        setInfoOpen(true);
    }

    // Returns false if it was not open.
    function closeInfo() as Boolean {
        var wasOpen = _infoOpen;
        setInfoOpen(false);
        return wasOpen;
    }

    function isInfoOpen() as Boolean {
        return _infoOpen;
    }

    private function setInfoOpen(isOpen as Boolean) as Void {
        if (isOpen != _infoOpen) {
            _infoOpen = isOpen;
            _link.setInfoOpen(isOpen);
            WatchUi.requestUpdate();
        }
    }

    function isAsking() as Boolean {
        return _link.turns.isAsking() || _link.wayBack.isAsking();
    }

    // Returns false if there is no question. The one at the destination comes before the one about a way back.
    function answerQuestion(isYes as Boolean) as Boolean {
        if (!isAsking()) {
            return false;
        }
        _backTime = null;               // this press does not count for closing the app
        if (_link.turns.isAsking()) {
            _link.turns.choose(isYes);
            onClock();                  // hides the route
            WatchUi.requestUpdate();
        } else {
            chooseWay(isYes);
        }
        return true;
    }

    function tapQuestion(x as Number, y as Number) as Void {
        var choice = _link.wayBack.tapped(x, y, _screen);
        if (choice != null) {
            answerQuestion(choice == WayBack.YES);
        }
    }

    // Asks for a way back without having been asked, or removes the one that is shown.
    function toggleWay() as Void {
        chooseWay(!_link.wayBack.hasWay());
        closeInfo();
    }

    private function chooseWay(isYes as Boolean) as Void {
        _link.wayBack.choose(isYes ? WayBack.YES : WayBack.NO);
        onClock();                      // sends it, unless another request is on its way
        WatchUi.requestUpdate();
    }

    private function notice() as String? {
        var text = _link.wayBack.notice();
        text = text == null ? _link.notice() : text;
        return text == null ? Stay.title() : text;
    }

    // Names and values in turn, the first value is the time.
    private function infoTexts() as Array<String> {
        var time = System.getClockTime();
        var hour = time.hour;
        if (!System.getDeviceSettings().is24Hour) {
            hour = hour % 12 == 0 ? 12 : hour % 12;
        }
        var texts = [hour + ":" + time.min.format("%02d"),
            _battery, batteryText()] as Array<String>;
        texts.addAll(_link.infoLines);
        return texts;
    }

    // Such as "82 %, 6.1 %/h", or only the level while the use is not known yet.
    private function batteryText() as String {
        var text = Math.round(System.getSystemStats().battery).format("%d") + " %";
        var use = _batteryUse.perHour();
        return use == null ? text : text + ", " + use.format("%.1f") + " %/h";
    }

    // Everything the info page shows in one text, to notice changes.
    private function infoState() as String {
        return infoTexts().toString() + _link.isInfoCurrent();
    }

    private function drawInfo(dc as Dc) as Void {
        var texts = infoTexts();
        var middle = dc.getWidth() / 2;
        var axis = middle * 88 / 100;       // values are wider than names
        var height = dc.getHeight();
        var justify = Graphics.TEXT_JUSTIFY_VCENTER;
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_TRANSPARENT);
        dc.drawText(middle, height * 22 / 100, Graphics.FONT_NUMBER_MEDIUM, texts[0], justify | Graphics.TEXT_JUSTIFY_CENTER);
        var step = texts.size() / 2 < MAX_INFO_LINES ? 11 : 10;
        for (var i = 0; i < MAX_INFO_LINES && 2 * i + 2 < texts.size(); i++) {
            var y = height * (41 + step * i) / 100;
            dc.setColor(Graphics.COLOR_LT_GRAY, Graphics.COLOR_TRANSPARENT);
            dc.drawText(axis - 8, y, Graphics.FONT_XTINY, texts[2 * i + 1], justify | Graphics.TEXT_JUSTIFY_RIGHT);
            // Grey values are old, like the arrow on the map. The battery is from the watch.
            dc.setColor(i == 0 || _link.isInfoCurrent() ? Graphics.COLOR_WHITE : Graphics.COLOR_DK_GRAY, Graphics.COLOR_TRANSPARENT);
            // What fits to the right at this height of the round screen.
            var fromMiddle = y - height / 2;
            var room = Math.sqrt(height * height / 4 - fromMiddle * fromMiddle) + middle - axis - 16;
            var value = texts[2 * i + 2];
            var font = dc.getTextWidthInPixels(value, Graphics.FONT_TINY) > room ? Graphics.FONT_XTINY : Graphics.FONT_TINY;
            dc.drawText(axis + 8, y, font, value, justify | Graphics.TEXT_JUSTIFY_LEFT);
        }
    }

    function setLastRun(lastRun as Array<String>?) as Void {
        _link.lastRun = lastRun;
    }

    function noteEnd() as Void {
        LastRun.end(_backButton, isDark(), _compassOn, _swipes);
        Steps.end(_backButton);
    }

    // Without a listener the watch may keep returning the same old compass reading, which Direction notices.
    // But with one, a vivoactive 5 may close apps at random, without an error (forums.garmin.com, "App Quits
    // Unexpectedly"). So there only is one while the person wants to see the compass itself.
    private function setCompass(on as Boolean) as Void {
        if (on != _compassOn) {
            _compassOn = on;
            Steps.event(on ? "Compass on" : "Compass off");
            Sensor.enableSensorEvents(on ? method(:onSensor) : null);
        }
    }

    function onShow() as Void {
        Steps.event("Map shown");
        LastRun.onShown();
        locator.resume();
        if (_backButton) {
            return;         // back from the switches, only waiting for the goodbye
        }
        Stay.shown();
        _link.resume();
        setCompass(showsCompass());
        _direction.onCompass(heading());
        _direction.jump();
        if (!Switches.isOn(Switches.FAST_TIMER)) {
            _ticksPerSecond = 1;
        }
        if (Switches.isOn(Switches.TIMER)) {        // without it there is no map, and nothing is current
            _clock.start(method(:onTick), _ticksPerSecond == 1 ? 1000 : TICK_MS, true);
        }
    }

    function onHide() as Void {
        Steps.event("Map hidden");
        Stay.gone();
        if (!Stay._isSwitching) {       // the test only covers the map for a moment
            locator.pause();
            if (!_backButton) {
                LastRun.onHidden(_isScreenOff, _compassOn, _swipes);
            }
        }
        stop();
    }

    // Notes when the screen goes on, dim or off.
    function noteScreen() as Void {
        if (Switches.isOn(Switches.SCREEN_STATE)) {
            var mode = System.getDisplayMode();
            if (mode != _screenMode) {
                _screenMode = mode;
                Steps.event(mode == System.DISPLAY_MODE_OFF ? "Screen off" : mode == System.DISPLAY_MODE_LOW_POWER ? "Screen dim" : "Screen on");
            }
        }
    }

    // Without reading it, the app goes on as if the screen were on.
    private function isDark() as Boolean {
        return Switches.isOn(Switches.SCREEN_STATE) && System.getDisplayMode() == System.DISPLAY_MODE_OFF;
    }

    private function heading() as Float? {
        if (_direction.ignoresCompass && !_compassOn) {
            return null;        // not even needed to show the compass itself
        }
        return Switches.isOn(Switches.COMPASS) ? Sensor.getInfo().heading : null;
    }

    function openSwitches() as Void {
        WatchUi.pushView(Switches.menu(), new SwitchesDelegate(self), WatchUi.SLIDE_IMMEDIATE);
    }

    function onSensor(info as Sensor.Info) as Void {
        _direction.onCompass(info.heading);
    }

    function stop() as Void {
        setCompass(false);
        _clock.stop();
        _drawing.stop();
        if (_isDrawing) {
            Steps.finish(_mapStep);
        }
        _isDrawing = false;
        _redraw = true;
    }

    function setPosition(lat as Double, lon as Double, accuracy as Number, speed as Float?, course as Float?) as Void {
        Steps.did("New position");
        _x = (lon + 180.0d) * Shapes.TILES_PER_DEGREE;
        _y = (90.0d - lat) * Shapes.TILES_PER_DEGREE;
        _tileWidth = (Shapes.TILE_METRES * Math.cos(Math.toRadians(lat))).toFloat();
        _accuracy = accuracy;
        _positionTime = System.getTimer();
        _speed.add(speed);
        _link.walkingSpeed = _speed.average;
        _direction.onPosition(speed, course, _x, _y, _tileWidth);
        _located = true;
    }

    function zoomBy(steps as Number) as Void {
        var styles = _styles;
        var zoom = _zoom + steps;
        if (styles != null && zoom >= 0 && zoom < styles.metresPerPixel.size()) {
            _zoom = zoom;
            _redraw = true;
            onClock();
            WatchUi.requestUpdate();
        }
    }

    function toggleNorthUp() as Void {
        _northUp = !_northUp || !Switches.isOn(Switches.TURNING);
        WatchUi.requestUpdate();
    }

    // A tile arrived, or all tiles were dropped (null). Tiles loaded ahead do not change the picture.
    function onTile(tile as Tile?) as Void {
        var renderer = _renderer;
        if (tile == null) {
            takeStyles();
            _redraw = true;
        } else if (tile.data != null && !_redraw && renderer != null && renderer.covers(tile.x, tile.y)) {
            renderer.add(tile);
            draw();
        }
    }

    private function metresPerPixel() as Float {
        var styles = _styles;
        return styles == null ? 1.0 : styles.metresPerPixel[_zoom];
    }

    private function scaleX() as Float {
        return _tileWidth / metresPerPixel();
    }

    private function scaleY() as Float {
        return Shapes.TILE_METRES / metresPerPixel();
    }

    // Keeps the zoom when the phone sends its styles again.
    private function takeStyles() as Void {
        var styles = _link.styles;
        if (styles != null && styles != _styles) {
            if (_styles == null || _zoom >= styles.metresPerPixel.size()) {
                _zoom = styles.startZoom;
            }
            _styles = styles;
            locator.setSource(styles.positionSource);
            _direction.ignoresCompass = styles.ignoresCompass;
            _redraw = true;
        }
    }

    // Looks for a new direction often, but only refreshes the screen when something has changed.
    function onTick() as Void {
        noteScreen();
        Steps.showNews();
        var wasOff = _isScreenOff;
        _isScreenOff = isDark();
        if (!hasPosition()) {
            _direction.onPositionLost();
        }
        setCompass(!_isScreenOff && showsCompass());
        _direction.onCompass(heading());
        if (_isScreenOff) {
            _direction.jump();
        } else if (_direction.tick()) {
            _hasTurned = true;
        }
        if (_isScreenOff != wasOff) {
            _link.setIdle(_isScreenOff);
            if (_isScreenOff) {
                setInfoOpen(false);     // a sleeve may have opened it, the map is what one expects to see
            }
            // Going off, this leaves a black screen, because the watch shows its last picture for a
            // moment when it lights up again.
            if (!_isScreenOff || Switches.isOn(Switches.BLACK_SCREEN)) {
                WatchUi.requestUpdate();
            }
        }
        _ticks = (_ticks + 1) % _ticksPerSecond;
        if (_ticks == 0) {
            Stay.onSecond();
            onClock();
        } else {
            refresh();
        }
    }

    private function refresh() as Void {
        if ((_link.wayBack.version() != _shownWay || _link.turns.isAsking() != _shownArrival) && !_isScreenOff) {
            WatchUi.requestUpdate();
            return;
        }
        if (_infoOpen) {
            if (!infoState().equals(_shownInfo)) {
                WatchUi.requestUpdate();
            }
            return;
        }
        var renderer = _renderer;
        if (renderer != null && renderer.isAdding()) {
            return;     // the finished tile refreshes the screen in a moment
        }
        // Drawing keeps the watch busy, and nobody looks closely at a dim screen.
        if (_screenMode == System.DISPLAY_MODE_LOW_POWER && _ticks != 0) {
            return;
        }
        if (!_isScreenOff && hasChanged()) {
            WatchUi.requestUpdate();
        }
    }

    function onClock() as Void {
        var step = Steps.begin("Calculating");
        LastRun.check(_isScreenOff, _compassOn, hasPosition() ? _accuracy : 0, _swipes);
        _batteryUse.check();
        _link.wayBack.isPositionGood = hasPosition() && _accuracy >= Position.QUALITY_USABLE;
        if (hasPosition()) {
            _link.turns.follow(_x, _y, _tileWidth, _link.wayBack.isPositionGood, _isScreenOff);
        }
        takeStyles();
        locator.check(_isScreenOff, _link.answerTime);
        var renderer = _renderer;
        var styles = _styles;
        if (!_located || renderer == null || styles == null) {
            _link.update(_located, _x, _y, 0.0d, 0.0d, 0.0d, 0);
        } else {
            var level = styles.level[_zoom];
            var reach = renderer.size() / 2 * metresPerPixel();
            if (reach < LOAD_AHEAD_METRES) {
                reach = LOAD_AHEAD_METRES;
            }
            if (renderer.drift(_x, _y) > MAX_DRIFT) {
                _redraw = true;
            }
            _link.update(true, _x, _y, (reach / _tileWidth).toDouble(), (reach / Shapes.TILE_METRES).toDouble(),
                (_screen / 2 * metresPerPixel() / reach).toDouble(), level);
            if (!_link.loadingVisible && renderer.isPatched()) {
                _redraw = true;
            }
            if (_redraw && !_isDrawing) {
                _redraw = false;
                renderer.start(_x, _y, scaleX(), scaleY(), styles, level);
                draw();
            }
        }
        refresh();
        Steps.finish(step);
    }

    private function hasCompassMoved() as Boolean {
        var reading = _direction.reading;
        var shown = _shownReading;
        if (reading == null || shown == null) {
            return reading != shown;
        }
        return Direction.between(shown, reading).abs() >= COMPASS_STEP;
    }

    private function hasChanged() as Boolean {
        return _hasTurned
            || (showsCompass() && hasCompassMoved())
            || ((_x - _shownX) * scaleX()).abs() >= 1
            || ((_y - _shownY) * scaleY()).abs() >= 1
            || System.getClockTime().min != _shownMinute
            || !same(status(), _shownStatus)
            || !same(_link.turns.state(), _shownTurn)
            || !same(notice(), _shownNotice);
    }

    private function same(a as String?, b as String?) as Boolean {
        return a == null || b == null ? a == b : a.equals(b);
    }

    private function draw() as Void {
        if (!_isDrawing) {
            _isDrawing = true;
            _mapStep = Steps.begin("Drawing the map");
            _drawing.start(method(:onDrawing), 50, true);
        }
    }

    function onDrawing() as Void {
        var renderer = _renderer as MapRenderer;
        if (renderer.step() && !_isScreenOff && !_infoOpen) {
            WatchUi.requestUpdate();
        }
        if (!renderer.isBusy()) {
            _drawing.stop();
            _isDrawing = false;
            Steps.finish(_mapStep);
        }
    }

    function onUpdate(dc as Dc) as Void {
        var step = Steps.begin("Drawing the screen");
        drawAll(dc);
        Steps.finish(step);
    }

    private function drawAll(dc as Dc) as Void {
        _shownX = _x;
        _shownY = _y;
        _hasTurned = false;
        var minute = System.getClockTime().min;
        if (minute != _shownMinute) {
            _shownMinute = minute;
            _shownTime = infoTexts()[0];
        }
        _shownStatus = status();
        _shownReading = _direction.reading;
        _shownNotice = notice();
        _shownTurn = _link.turns.state();
        _shownWay = _link.wayBack.version();
        _shownArrival = _link.turns.isAsking();
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_BLACK);
        dc.clear();
        if (isDark()) {
            return;
        }
        if (isAsking()) {
            _link.wayBack.drawQuestion(dc, _shownArrival ? _arrived : _link.wayBack.question(), _yes, _no);
            return;
        }
        if (_infoOpen) {
            _shownInfo = infoState();
            drawInfo(dc);
            return;
        }
        if (_located && _renderer != null) {
            var angle = _northUp ? 0.0 : -_direction.shown;
            (_renderer as MapRenderer).show(dc, _x, _y, scaleX(), angle);
            _link.wayBack.draw(dc, _x, _y, scaleX(), scaleY(), angle);
            var isTurning = hasPosition() && _link.turns.text() != null;
            if (isTurning) {
                _link.turns.drawCircle(dc, _x, _y, scaleX(), scaleY(), angle);
            }
            drawPosition(dc);
            if (isTurning) {
                _link.turns.draw(dc, _northUp);     // in the place of the scale
            } else if (_styles != null) {
                drawScale(dc, _styles.scaleBar[_zoom]);
            }
            drawNorth(dc);
        }
        var reading = _direction.reading;
        if (showsCompass() && reading != null) {
            drawCompassNorth(dc, reading);      // on top of the triangle, whose corners stay visible
        }
        drawStatus(dc);
        drawNotice(dc);
    }

    // An arrow in walking direction, or where the watch points while standing. It is grey while the position is uncertain.
    private function drawPosition(dc as Dc) as Void {
        drawShape(dc, [[0, -16], [11, 12], [0, 6], [-11, 12]] as Array<Array<Number>>,
            _northUp ? _direction.shown : 0.0, hasPosition() ? 0x00FF00 : 0xAAAAAA);
    }

    // Fills a shape with a black border. Its points count from the middle of the screen, around which it is turned.
    private function drawShape(dc as Dc, shape as Array<Array<Number>>, angle as Float, color as Number) as Void {
        var cos = Math.cos(angle);
        var sin = Math.sin(angle);
        var points = [] as Array<Point2D>;
        for (var i = 0; i < shape.size(); i++) {
            var x = shape[i][0];
            var y = shape[i][1];
            points.add([dc.getWidth() / 2 + x * cos - y * sin, dc.getHeight() / 2 + x * sin + y * cos] as Point2D);
        }
        dc.setColor(color, Graphics.COLOR_TRANSPARENT);
        dc.fillPolygon(points);
        dc.setColor(Graphics.COLOR_BLACK, Graphics.COLOR_TRANSPARENT);
        dc.setPenWidth(2);
        for (var i = 0; i < points.size(); i++) {
            var a = points[i];
            var b = points[(i + 1) % points.size()];
            dc.drawLine(a[0], a[1], b[0], b[1]);
        }
    }

    private function showsCompass() as Boolean {
        var styles = _styles;
        return styles != null && styles.showsCompass;
    }

    // A red diamond where the compass alone sees north, whichever way the map is turned. It is the triangle of
    // drawNorth and its mirror image, but smaller, so that it ends above the clock.
    private function drawCompassNorth(dc as Dc, reading as Float) as Void {
        var y = 15 - dc.getHeight() / 2;
        drawShape(dc, [[0, y - 14], [6, y], [0, y + 14], [-6, y]] as Array<Array<Number>>, -reading, 0xFF0000);
    }

    // A red triangle at the edge of the screen that points north. It is slim, because one with equal sides seems
    // to point elsewhere when it is turned.
    private function drawNorth(dc as Dc) as Void {
        var tip = 3 - dc.getHeight() / 2;
        drawShape(dc, [[0, tip], [8, tip + 23], [-8, tip + 23]] as Array<Array<Number>>,
            _northUp ? 0.0 : -_direction.shown, 0xFF0000);
    }

    private function drawScale(dc as Dc, metres as Number) as Void {
        var half = metres / metresPerPixel() / 2;
        var x = dc.getWidth() / 2;
        var y = dc.getHeight() - 21;
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_BLACK);
        dc.setPenWidth(2);
        dc.drawLine(x - half, y, x + half, y);
        dc.drawLine(x - half, y - 5, x - half, y + 1);
        dc.drawLine(x + half, y - 5, x + half, y + 1);
        dc.drawText(x, y - 4 - dc.getFontHeight(Graphics.FONT_XTINY), Graphics.FONT_XTINY,
            metres + " m", Graphics.TEXT_JUSTIFY_CENTER);
    }

    private function hasPosition() as Boolean {
        return _accuracy >= Position.QUALITY_POOR && System.getTimer() - _positionTime < locator.lostAfter();
    }

    private function status() as String? {
        if (isClosing()) {
            return _pressAgain;
        }
        if (!hasPosition() && (_link.connected || locator.isSearching())) {
            return _waitingForGps;
        }
        if (!_link.connected) {
            // The number helps to find out what is wrong, see Toybox.Communications.
            return _link.error == null ? _waitingForPhone : _waitingForPhone + "\n(" + _link.error + ")";
        }
        return _link.loadingVisible ? _loadingMap : null;
    }

    // The time of day, and below it what the app is waiting for.
    private function drawStatus(dc as Dc) as Void {
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_BLACK);
        if (Switches.isOn(Switches.TIMER)) {        // without it the time would stand still
            dc.drawText(dc.getWidth() / 2, 30, Graphics.FONT_TINY, _shownTime, Graphics.TEXT_JUSTIFY_CENTER);
        }
        var text = _shownStatus;
        if (text != null) {
            dc.drawText(dc.getWidth() / 2, 30 + dc.getFontHeight(Graphics.FONT_TINY), Graphics.FONT_XTINY, text,
                Graphics.TEXT_JUSTIFY_CENTER);
        }
    }

    // A text from the phone. It may have several lines.
    private function drawNotice(dc as Dc) as Void {
        var text = _shownNotice;
        if (text != null) {
            dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_BLACK);
            dc.drawText(dc.getWidth() / 2, dc.getHeight() / 4, Graphics.FONT_TINY, text,
                Graphics.TEXT_JUSTIFY_CENTER | Graphics.TEXT_JUSTIFY_VCENTER);
        }
    }
}

// Tap twice on the upper half to zoom in and on the lower half to zoom out. A single tap does nothing,
// because it may just be there to light up the screen. The button switches between
// north up and walking direction up.
class NavigateDelegate extends WatchUi.InputDelegate {
    private const DOUBLE_TAP_MS = 700;

    private var _view as NavigateView;
    private var _tapTime as Number?;        // of a first tap that waits for the second one
    private var _tapUpper as Boolean = false;

    function initialize(view as NavigateView) {
        InputDelegate.initialize();
        _view = view;
    }

    // Only for the log. The watch also sends these when it uses the button or the touch itself.
    function onKeyPressed(event as KeyEvent) as Boolean {
        var key = event.getKey();
        Stay.restart();
        Steps.event(key == WatchUi.KEY_ENTER ? "Upper button" : key == WatchUi.KEY_ESC ? "Lower button" : "Button " + key);
        return false;
    }

    function onDrag(event as DragEvent) as Boolean {
        if (event.getType() == WatchUi.DRAG_TYPE_START) {
            Steps.event("Finger moving");
            Stay.restart();
        }
        return false;
    }

    function onTap(event as ClickEvent) as Boolean {
        Steps.event("Touch");
        Stay.restart();
        if (_view.isAsking()) {
            _view.tapQuestion(event.getCoordinates()[0], event.getCoordinates()[1]);
            return true;
        }
        if (_view.isInfoOpen()) {
            return true;
        }
        var upper = event.getCoordinates()[1] < System.getDeviceSettings().screenHeight / 2;
        var now = System.getTimer();
        var before = _tapTime;
        if (before != null && now - before <= DOUBLE_TAP_MS && upper == _tapUpper) {
            _tapTime = null;
            _view.zoomBy(upper ? -1 : 1);
        } else {
            _tapTime = now;
            _tapUpper = upper;
        }
        return true;
    }

    // Unless it is handled here, a swipe to the right closes the app, which a sleeve can do on a walk.
    function onSwipe(event as SwipeEvent) as Boolean {
        Steps.event("Swipe " + (["up", "right", "down", "left"] as Array<String>)[event.getDirection()]);
        if (_view.isAsking()) {
            return true;        // needs a clear answer
        }
        if (event.getDirection() == WatchUi.SWIPE_RIGHT) {
            _view.openInfo();
            return true;
        }
        if (event.getDirection() == WatchUi.SWIPE_LEFT) {
            return _view.closeInfo();
        }
        return false;
    }

    // For looking for errors, so it takes a swipe to the info page and a long touch there.
    function onHold(event as ClickEvent) as Boolean {
        Steps.event("Long touch");
        Stay.restart();
        if (_view.isInfoOpen()) {
            _view.openSwitches();
        }
        return true;
    }

    function onKey(event as KeyEvent) as Boolean {
        if (event.getKey() == WatchUi.KEY_ESC && (_view.answerQuestion(false) || _view.closeInfo())) {
            return true;
        }
        if (event.getKey() == WatchUi.KEY_ESC) {
            return _view.onBackButton();
        }
        if (event.getKey() == WatchUi.KEY_ENTER) {
            if (_view.answerQuestion(true)) {
                return true;
            }
            if (_view.isInfoOpen()) {
                _view.toggleWay();
            } else {
                _view.toggleNorthUp();
            }
            return true;
        }
        return false;
    }
}
