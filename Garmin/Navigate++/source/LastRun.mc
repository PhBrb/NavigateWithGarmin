import Toybox.Activity;
import Toybox.Application;
import Toybox.Lang;
import Toybox.System;
import Toybox.Time;

// Remembers how the app ended, because the watch does not say so when it closes an app by itself. The next
// start tells it to the phone.
module LastRun {
    const KEY = "run";
    const NOTE_MS = 60000;
    const HISTORY_KEY = "runs";
    const MAX_HISTORY = 6;

    enum { CRASHED, BACK_BUTTON, CLOSED_BY_WATCH }

    enum { SCREEN_OFF = 1, COMPASS_ON = 2, FROM_GLANCE = 4 }
    const SWITCHES_SHIFT = 3;               // the parts that were off follow, see Switches

    var _start as Number = 0;
    var _fromGlance as Boolean = false;
    var _nextNote as Number = 0;

    // The watch may close apps when it leaves the wrist, and without a wrist there is no pulse.
    var _pulseTime as Number?;
    var _screenTime as Number = 0;          // when the screen went on or off
    var _screenOff as Boolean = false;
    var _quality as Number = 0;             // of the position

    // Returns how the run before ended as two texts, or null. The first is "how,seconds it ran,seconds since
    // then,flags,swipes", the second has the numbers of details(). After a crash nobody noted the end, so this
    // is from the last minute before it.
    function begin(fromGlance as Boolean) as Array<String>? {
        var report = null;
        _start = Time.now().value();
        _fromGlance = fromGlance;
        _screenTime = System.getTimer();
        _nextNote = _screenTime + NOTE_MS;
        try {
            var run = Application.Storage.getValue(KEY);
            if (run instanceof Array && run.size() >= 5) {
                var details = "";
                for (var i = 5; i < run.size(); i++) {
                    details += (i > 5 ? "," : "") + run[i];
                }
                remember(run as Array<Number>);
                report = [run[0] + "," + run[1] + "," + (_start - (run[2] as Number)) + "," + run[3] + "," + run[4],
                    details] as Array<String>;
            }
        } catch (e) {
            System.println("Last run: " + e.getErrorMessage());
        }
        store(CRASHED, flags(false, false), 0);
        return report;
    }

    // Call every second. Notes now and then that the app is still running.
    function check(screenOff as Boolean, compassOn as Boolean, quality as Number, swipes as Number) as Void {
        var now = System.getTimer();
        var pulse = Switches.isOn(Switches.PULSE) ? Activity.getActivityInfo().currentHeartRate : null;
        if (pulse != null && pulse > 0) {
            _pulseTime = now;
        }
        if (screenOff != _screenOff) {
            _screenOff = screenOff;
            _screenTime = now;
        }
        _quality = quality;
        if (now - _nextNote >= 0) {
            _nextNote = now + NOTE_MS;
            if (Switches.isOn(Switches.SAVING)) {
                store(CRASHED, flags(screenOff, compassOn), swipes);
            }
        }
    }

    // Keeps how, seconds, end and flags of the last runs, to show them on the watch.
    function remember(run as Array<Number>) as Void {
        var runs = Application.Storage.getValue(HISTORY_KEY);
        var all = [run.slice(0, 4)] as Array<Array<Number>>;
        if (runs instanceof Array) {
            all.addAll((runs as Array<Array<Number>>).slice(0, MAX_HISTORY - 1));
        }
        Application.Storage.setValue(HISTORY_KEY, all as Array<Application.Storage.ValueType>);
    }

    // Two texts for each run, the newest first: when and how it ended, and what was switched off.
    function history() as Array<Array<String>> {
        var texts = [] as Array<Array<String>>;
        var runs = Application.Storage.getValue(HISTORY_KEY);
        if (!(runs instanceof Array)) {
            return texts;
        }
        for (var i = 0; i < runs.size(); i++) {
            var run = runs[i] as Array<Number>;
            var end = Time.Gregorian.info(new Time.Moment(run[2]), Time.FORMAT_SHORT);
            var off = Switches.describe(run[3] >> SWITCHES_SHIFT);
            texts.add([end.day + "." + end.month + ". " + end.hour.format("%02d") + ":" + end.min.format("%02d") + " "
                + (run[0] == BACK_BUTTON ? "button" : run[0] == CLOSED_BY_WATCH ? "watch" : "crash"),
                run[1] / 60 + " min, " + (off.length() == 0 ? "all on" : "off: " + off)] as Array<String>);
        }
        return texts;
    }

    function end(byButton as Boolean, screenOff as Boolean, compassOn as Boolean, swipes as Number) as Void {
        store(byButton ? BACK_BUTTON : CLOSED_BY_WATCH, flags(screenOff, compassOn), swipes);
    }

    function flags(screenOff as Boolean, compassOn as Boolean) as Number {
        return (screenOff ? SCREEN_OFF : 0) | (compassOn ? COMPASS_ON : 0) | (_fromGlance ? FROM_GLANCE : 0)
            | ((Switches.mask | Switches.failed) << SWITCHES_SHIFT);
    }

    // Seconds since the last pulse or -1, seconds since the screen went on or off, quality of the position,
    // battery in percent, memory in use in kB.
    function details() as Array<Number> {
        var now = System.getTimer();
        var pulse = _pulseTime;
        var stats = System.getSystemStats();
        return [pulse == null ? -1 : (now - pulse) / 1000, (now - _screenTime) / 1000, _quality,
            stats.battery.toNumber(), stats.usedMemory / 1000] as Array<Number>;
    }

    function store(how as Number, flags as Number, swipes as Number) as Void {
        try {
            var now = Time.now().value();
            var run = [how, now - _start, now, flags, swipes] as Array<Application.Storage.ValueType>;
            run.addAll(details() as Array<Application.Storage.ValueType>);
            Application.Storage.setValue(KEY, run);
        } catch (e) {
            System.println("Last run: " + e.getErrorMessage());
        }
    }
}
