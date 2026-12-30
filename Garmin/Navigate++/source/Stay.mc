import Toybox.Activity;
import Toybox.ActivityRecording;
import Toybox.Application;
import Toybox.Attention;
import Toybox.Lang;
import Toybox.System;
import Toybox.Timer;
import Toybox.WatchUi;

// Only for a test: finds a way to stay in front of the watch face without recording an activity. It tries one way
// after another while the app does everything it normally does. A way fails when the watch hides the app, and works
// when the app is still in front after STAY_S.
module Stay {
    enum { NOTHING, ALL, LIGHT, LONG_LIGHT, VIBRATION, VIEW, UNSTARTED, REDRAW, WAYS }

    const NAMES = ["Nothing", "All together", "Short light", "Long light", "Vibration", "New view",
        "Unstarted act.", "Redraw"] as Array<String>;

    const KEY = "ways";
    const STAY_S = 360;
    const EVERY_S = 45;
    const LONG_S = 8;
    const TOO_EARLY_S = 60;                 // hidden before that, it was a palm or something else, not the timeout

    // For each way: 0 not tried yet, positive the seconds after which it was hidden, negative it stayed.
    var results as Array<Number> = [0, 0, 0, 0, 0, 0, 0, 0] as Array<Number>;
    var way as Number = WAYS;
    var _began as Number = 0;
    var _seconds as Number = 0;
    var _lightOff as Number = -1;
    var _isSwitching as Boolean = false;    // the app covers the map itself for a moment
    var _refused as Boolean = false;
    var _session as ActivityRecording.Session?;

    function load() as Void {
        var saved = Application.Storage.getValue(KEY);
        if (saved instanceof Array && saved.size() == WAYS) {
            results = saved as Array<Number>;
        }
    }

    function isPossible() as Boolean {
        return !Switches.isOn(Switches.RECORDING) && Switches.isOn(Switches.TIMER);
    }

    function does(what as Number) as Boolean {
        return way == what || way == ALL;
    }

    function shown() as Void {
        if (_isSwitching) {
            _isSwitching = false;
        } else {
            begin();
        }
    }

    function gone() as Void {
        if (_isSwitching) {
            return;
        }
        if (way < WAYS && seconds() >= TOO_EARLY_S) {
            finish(seconds());
        }
        way = WAYS;
        endSession();
    }

    // Starts the next way that has no result.
    function begin() as Void {
        endSession();
        way = 0;
        while (way < WAYS && results[way] != 0) {
            way++;
        }
        // If all of them together do not help, none of them does alone.
        if (way > ALL && results[ALL] > 0) {
            way = WAYS;
        }
        if (!isPossible()) {
            way = WAYS;
        }
        restart();
        if (does(UNSTARTED)) {
            try {
                _session = ActivityRecording.createSession({ :name => "Navigate++", :sport => Activity.SPORT_GENERIC });
            } catch (e) {
                Steps.event("Stay: no activity");
            }
        }
    }

    // A touch or a button keeps every app in front, so the time starts again.
    function restart() as Void {
        _began = System.getTimer();
        _seconds = 0;
        _lightOff = -1;
    }

    function clear() as Void {
        results = [0, 0, 0, 0, 0, 0, 0, 0] as Array<Number>;
        save();
        begin();
    }

    function seconds() as Number {
        return (System.getTimer() - _began) / 1000;
    }

    // Call every second while the map is in front.
    function onSecond() as Void {
        if (way >= WAYS) {
            return;
        }
        _seconds++;
        if (_seconds == _lightOff) {
            light(false);
        }
        if (_seconds % EVERY_S == 0) {
            act();
        }
        if (does(REDRAW)) {
            WatchUi.requestUpdate();
        }
        if (seconds() >= STAY_S) {
            if (way == NOTHING) {
                restart();          // there is nothing to compare with until the watch hides the app once
            } else {
                finish(-seconds());
                begin();
            }
        }
    }

    function act() as Void {
        if (does(LIGHT) || does(LONG_LIGHT)) {
            light(true);
            _lightOff = _seconds + (way == LIGHT ? 1 : LONG_S);
        }
        if (does(VIBRATION) && Attention has :vibrate) {
            Attention.vibrate([new Attention.VibeProfile(50, 100)] as Array<Attention.VibeProfile>);
        }
        if (does(VIEW)) {
            _isSwitching = true;
            WatchUi.pushView(new StayView(), null, WatchUi.SLIDE_IMMEDIATE);
        }
    }

    function light(on as Boolean) as Void {
        try {
            Attention.backlight(on);
        } catch (e) {
            _refused = true;
            Steps.event("Stay: light refused");
        }
    }

    function finish(result as Number) as Void {
        results[way] = result;
        save();
        Steps.event("Stay: " + NAMES[way] + " " + result);
    }

    function save() as Void {
        Application.Storage.setValue(KEY, results as Array<Application.Storage.ValueType>);
    }

    function endSession() as Void {
        var session = _session;
        _session = null;
        if (session != null) {
            try {
                session.discard();
            } catch (e) {
                System.println("Stay: " + e.getErrorMessage());
            }
        }
    }

    // What the map shows, without the running time, so that it does not cause drawing.
    function title() as String {
        if (!isPossible()) {
            return "Test: choose\nNo activity";
        }
        if (way >= WAYS) {
            return "Test finished";
        }
        return "Test " + (way + 1) + "/" + WAYS + "\n" + NAMES[way];
    }

    function describe(i as Number) as String {
        var result = results[i];
        return result > 0 ? "gone after " + result / 60 + ":" + (result % 60).format("%02d") : result < 0 ? "stayed"
            : i == way ? "now" : "-";
    }
}

// Covers the map for a moment.
class StayView extends WatchUi.View {
    private var _timer as Timer.Timer = new Timer.Timer();

    function initialize() {
        View.initialize();
    }

    function onShow() as Void {
        _timer.start(method(:onTimer), 100, false);
    }

    function onTimer() as Void {
        WatchUi.popView(WatchUi.SLIDE_IMMEDIATE);
    }
}
