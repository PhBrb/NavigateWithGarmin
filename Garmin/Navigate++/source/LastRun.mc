import Toybox.Activity;
import Toybox.Application;
import Toybox.Lang;
import Toybox.System;
import Toybox.Time;

// Remembers how the app ended, because the watch does not say so when it closes an app by itself. The next
// start tells it to the phone.
module LastRun {
    const KEY = "run";
    const VERSION = 237;                    // of the phone app that this belongs to, 236 is 2.36
    const ENDS = ["no end noted", "back button", "told to stop", "map hidden"] as Array<String>;
    const NOTE_MS = 60000;
    const HISTORY_KEY = "runs";
    const MAX_HISTORY = 6;

    // What was noted about the end, not why it came: nothing, the back button, or that the watch told the app to stop.
    // HIDDEN_FIRST is only for the list of runs: the map was hidden before, and nothing else is known or matters.
    enum { NOT_NOTED, BACK_BUTTON, TOLD_TO_STOP, HIDDEN_FIRST }

    enum { SCREEN_OFF = 1, COMPASS_ON = 2, FROM_GLANCE = 4 }
    const SWITCHES_SHIFT = 3;               // the parts that were off follow, see Switches

    const TYPE_SHIFT = 24;                  // the type of the recorded activity follows, plus 1, or 0 without one
    const USED = 10;                        // where a run has the battery it used, which the phone does not get
    const RAN_VERSION = 12;                 // where a run has the version of the watch app
    const HIDDEN = 11;                      // where a run has how long the app was in the background
    const MIN_SECONDS = 600;                // before that, the steps of the battery level are too coarse

    var _start as Number = 0;
    var _startLevel as Float = 0.0;
    var _fromGlance as Boolean = false;
    var _nextNote as Number = 0;

    // The watch may close apps when it leaves the wrist, and without a wrist there is no pulse.
    var _pulseTime as Number?;
    var _screenTime as Number = 0;          // when the screen went on or off
    var _screenOff as Boolean = false;
    var _quality as Number = 0;             // of the position
    var _hiddenTime as Number?;             // when the app went to the background, null while it is in front
    var _hadPulse as Boolean = false;
    var _notifications as Number = -1;
    var _hadPhone as Boolean = false;

    // Returns how the run before ended as two texts, or null. The first is "how,seconds it ran,seconds since
    // then,flags,swipes", the second has the numbers of details(). Without a noted end, this
    // is from the last minute before it.
    function begin(fromGlance as Boolean) as Array<String>? {
        var report = null;
        _start = Time.now().value();
        _startLevel = System.getSystemStats().battery;
        _fromGlance = fromGlance;
        _screenTime = System.getTimer();
        _nextNote = _screenTime + NOTE_MS;
        try {
            var run = Application.Storage.getValue(KEY);
            if (run instanceof Array && run.size() >= 5) {
                var details = "";
                for (var i = 5; i < run.size() && i < USED; i++) {
                    details += (i > 5 ? "," : "") + run[i];
                }
                if (run.size() > HIDDEN) {
                    details += "," + run[HIDDEN];
                    details += run.size() > RAN_VERSION ? "," + run[RAN_VERSION] : "";
                }
                remember(run as Array<Number>);
                report = [run[0] + "," + run[1] + "," + (_start - (run[2] as Number)) + "," + run[3] + "," + run[4],
                    details] as Array<String>;
            }
        } catch (e) {
            System.println("Last run: " + e.getErrorMessage());
        }
        store(NOT_NOTED, flags(false, false), 0);
        return report;
    }

    // Call every second. Notes now and then that the app is still running.
    function check(screenOff as Boolean, compassOn as Boolean, quality as Number, swipes as Number) as Void {
        var now = System.getTimer();
        var pulse = Switches.isOn(Switches.PULSE) ? Activity.getActivityInfo().currentHeartRate : null;
        if (pulse != null && pulse > 0) {
            _pulseTime = now;
        }
        if ((pulse != null && pulse > 0) != _hadPulse) {
            _hadPulse = !_hadPulse;
            Steps.event(_hadPulse ? "Pulse found" : "Pulse lost");
        }
        var settings = System.getDeviceSettings();
        if (settings.notificationCount != _notifications) {
            _notifications = settings.notificationCount;
            Steps.event("Notifications: " + _notifications);
        }
        if (settings.phoneConnected != _hadPhone) {
            _hadPhone = settings.phoneConnected;
            Steps.event(_hadPhone ? "Phone connected" : "Phone lost");
        }
        if (screenOff != _screenOff) {
            _screenOff = screenOff;
            _screenTime = now;
        }
        _quality = quality;
        if (now - _nextNote >= 0) {
            _nextNote = now + NOTE_MS;
            if (Switches.isOn(Switches.SAVING)) {
                store(NOT_NOTED, flags(screenOff, compassOn), swipes);
            }
        }
    }

    // The watch only stops an app in the background when it is opened again, so the end alone would come much too
    // late. And the end may never come, so this is noted at once.
    function onHidden(screenOff as Boolean, compassOn as Boolean, swipes as Number) as Void {
        _hiddenTime = System.getTimer();
        if (Switches.isOn(Switches.SAVING)) {
            store(NOT_NOTED, flags(screenOff, compassOn), swipes);
        }
    }

    function onShown() as Void {
        _hiddenTime = null;
    }

    // At least 1, or 0 while the app is in front.
    function hiddenSeconds() as Number {
        var since = _hiddenTime;
        return since == null ? 0 : (System.getTimer() - since) / 1000 + 1;
    }

    // Keeps how, seconds, end, flags and used battery of the last runs, to show them on the watch. The end is
    // when the app went to the background, because it did nothing after that.
    function remember(run as Array<Number>) as Void {
        var runs = Application.Storage.getValue(HISTORY_KEY);
        var short = run.slice(0, 4) as Array<Number>;
        short.add(run.size() > USED ? run[USED] : 0);
        if (run.size() > HIDDEN) {
            short[1] = short[1] > run[HIDDEN] ? short[1] - run[HIDDEN] : 0;
            short[2] -= run[HIDDEN];
            if (run[HIDDEN] > 0 && short[0] != BACK_BUTTON) {
                short[0] = HIDDEN_FIRST;
            }
        }
        var all = [short] as Array<Array<Number>>;
        if (runs instanceof Array) {
            all.addAll((runs as Array<Array<Number>>).slice(0, MAX_HISTORY - 1));
        }
        Application.Storage.setValue(HISTORY_KEY, all as Array<Application.Storage.ValueType>);
    }

    // Two texts for each run, the newest first: when and how it ended, and how long it was, the battery that the
    // whole watch used per hour, the type of activity and what was switched off.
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
            var type = (run[3] >> TYPE_SHIFT) & 7;
            var text = run[1] / 60 + " min";
            if (run.size() > 4 && run[4] > 0 && run[1] >= MIN_SECONDS) {
                text += ", " + (run[4] * 360.0 / run[1]).format("%.1f") + " %/h";
            }
            if (type > 0 && type <= Recording.TYPES.size()) {
                text += ", " + Recording.TYPES[type - 1];
            }
            texts.add([end.day + "." + end.month + ". " + end.hour.format("%02d") + ":" + end.min.format("%02d") + " "
                + (ENDS[run[0]]),
                text + (off.length() == 0 ? "" : ", off: " + off)] as Array<String>);
        }
        return texts;
    }

    function end(byButton as Boolean, screenOff as Boolean, compassOn as Boolean, swipes as Number) as Void {
        store(byButton ? BACK_BUTTON : TOLD_TO_STOP, flags(screenOff, compassOn), swipes);
    }

    function flags(screenOff as Boolean, compassOn as Boolean) as Number {
        return (screenOff ? SCREEN_OFF : 0) | (compassOn ? COMPASS_ON : 0) | (_fromGlance ? FROM_GLANCE : 0)
            | ((Switches.mask | Switches.failed) << SWITCHES_SHIFT) | (recorded() << TYPE_SHIFT);
    }

    function recorded() as Number {
        return ((Switches.mask | Switches.failed) & (1 << Switches.RECORDING)) != 0 ? 0 : Recording.type + 1;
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
            // In 0.1 percent. It is negative after charging.
            run.add(((_startLevel - System.getSystemStats().battery) * 10).toNumber());
            run.add(hiddenSeconds());
            run.add(VERSION);
            Application.Storage.setValue(KEY, run);
        } catch (e) {
            System.println("Last run: " + e.getErrorMessage());
        }
    }
}
