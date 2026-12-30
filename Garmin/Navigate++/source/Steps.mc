import Toybox.Application;
import Toybox.Lang;
import Toybox.System;
import Toybox.Time;
import Toybox.WatchUi;

// Remembers the last things the app did and the last things that happened around it, such as touches or the screen
// going off. After the watch has closed the app, the next start shows them.
//
// They are saved when the app ends, which costs nearly nothing. That is enough when the watch closes the app, but
// not for a crash, which gives no time to save. For that they can also be saved with every step.
module Steps {
    const MODE_KEY = "stepMode";
    const LIVE_KEY = "steps";               // of this run, or of the last one if it did not end by the button
    const LAST_KEY = "lastSteps";           // of the last run that did not end by the button
    const COUNT = 10;                       // of each kind
    const SLOW_MS = 20;                     // if saving takes longer, not every step is saved
    const MAX_LOAD = 10;                    // and then saving gets at most one part in this many of the time

    enum { AT_END, EVERY_STEP, OFF }
    const MODES = ["Saved at the end", "Saved with every step", "Off"] as Array<String>;

    var mode as Number = AT_END;
    var _work as Array<Array?> = new [COUNT] as Array<Array?>;
    var _events as Array<Array?> = new [COUNT] as Array<Array?>;
    var _workCount as Number = 0;
    var _eventCount as Number = 0;
    var _savedTime as Number = 0;
    var _saveMs as Number = 0;
    var _hasNews as Boolean = false;        // steps that the person has not seen yet

    // Returns the steps of the run before for the phone, the newest first, or null if it ended by the button.
    function load() as String? {
        var stored = Application.Storage.getValue(MODE_KEY);
        mode = stored instanceof Number && stored >= 0 && stored < MODES.size() ? stored : AT_END;
        var steps = Application.Storage.getValue(LIVE_KEY);
        if (steps == null) {
            return null;
        }
        Application.Storage.setValue(LAST_KEY, steps);
        Application.Storage.deleteValue(LIVE_KEY);
        _hasNews = mode != OFF;
        var text = "";
        var lines = last();
        for (var i = 0; i < lines.size(); i++) {
            text += (i == 0 ? "" : "|") + lines[i][0] + ", " + lines[i][1];
        }
        return text;
    }

    // Call when the app starts to do something, and finish() with the result when it is done.
    function begin(name as String) as Array? {
        if (mode == OFF) {
            return null;
        }
        // When, what, and how long it took: -1 until it is finished, or null if it takes no time.
        // The number keeps the order of steps in the same moment.
        var step = [System.getTimer(), name, -1, _workCount + _eventCount];
        _work[_workCount % COUNT] = step;
        _workCount++;
        saveNow();
        return step;
    }

    function finish(step as Array?) as Void {
        if (step != null) {
            step[2] = System.getTimer() - (step[0] as Number);
            saveNow();
        }
    }

    // Something short that the app did.
    function did(name as String) as Void {
        var step = begin(name);
        if (step != null) {
            step[2] = null;
        }
    }

    // Something that happened around the app. It has its own list, because the work would soon push it out.
    function event(name as String) as Void {
        if (mode != OFF) {
            _events[_eventCount % COUNT] = [System.getTimer(), name, null, _workCount + _eventCount];
            _eventCount++;
            saveNow();
        }
    }

    function saveNow() as Void {
        if (mode == EVERY_STEP && (_saveMs <= SLOW_MS || System.getTimer() - _savedTime >= MAX_LOAD * _saveMs)) {
            save();
        }
    }

    function save() as Void {
        try {
            var start = System.getTimer();
            var steps = [] as Array<Application.Storage.ValueType>;
            for (var i = 0; i < COUNT; i++) {
                if (_work[i] != null) {
                    steps.add(_work[i] as Array<Application.Storage.ValueType>);
                }
                if (_events[i] != null) {
                    steps.add(_events[i] as Array<Application.Storage.ValueType>);
                }
            }
            Application.Storage.setValue(LIVE_KEY, [start, Time.now().value(), _saveMs, steps] as Array<Application.Storage.ValueType>);
            _savedTime = System.getTimer();
            _saveMs = _savedTime - start;
        } catch (e) {
            System.println("Steps: " + e.getErrorMessage());
        }
    }

    function end(byButton as Boolean) as Void {
        if (byButton || mode == OFF) {
            Application.Storage.deleteValue(LIVE_KEY);
        } else {
            save();
        }
    }

    // Two texts for each step of the last run that did not end by the button, the newest first.
    function last() as Array<Array<String>> {
        var lines = [] as Array<Array<String>>;
        var stored = Application.Storage.getValue(LAST_KEY);
        if (!(stored instanceof Array)) {
            return lines;
        }
        var end = stored[0] as Number;
        var steps = stored[3] as Array<Array>;
        while (steps.size() > 0) {
            var newest = steps[0];
            for (var i = 1; i < steps.size(); i++) {
                if ((steps[i][3] as Number) > (newest[3] as Number)) {
                    newest = steps[i];
                }
            }
            steps.remove(newest);
            var took = newest[2] as Number?;
            lines.add([newest[1] as String, before(end - (newest[0] as Number))
                + (took == null ? "" : took < 0 ? ", NOT FINISHED" : ", took " + took + " ms")] as Array<String>);
        }
        return lines;
    }

    function before(ms as Number) as String {
        return ms < 60000 ? (ms / 1000.0).format("%.1f") + " s before" : ms / 60000 + " min before";
    }

    // Shows the steps once after the watch has closed the app or it has crashed.
    function showNews() as Void {
        if (_hasNews) {
            _hasNews = false;
            show();
        }
    }

    function show() as Void {
        var stored = Application.Storage.getValue(LAST_KEY);
        var title = "No steps yet";
        if (stored instanceof Array) {
            var end = Time.Gregorian.info(new Time.Moment(stored[1] as Number), Time.FORMAT_SHORT);
            title = end.day + "." + end.month + ". " + end.hour.format("%02d") + ":" + end.min.format("%02d") + ":" + end.sec.format("%02d");
        }
        var menu = new WatchUi.Menu2({ :title => title });
        var lines = last();
        for (var i = 0; i < lines.size(); i++) {
            menu.addItem(new WatchUi.MenuItem(lines[i][0], lines[i][1], null, null));
        }
        if (stored instanceof Array && (stored[2] as Number) > 0) {
            menu.addItem(new WatchUi.MenuItem("Saving a step", "takes " + stored[2] + " ms", null, null));
        }
        WatchUi.pushView(menu, new StepsDelegate(), WatchUi.SLIDE_IMMEDIATE);
    }
}

class StepsDelegate extends WatchUi.Menu2InputDelegate {
    function initialize() {
        Menu2InputDelegate.initialize();
    }

    function onBack() as Void {
        WatchUi.popView(WatchUi.SLIDE_IMMEDIATE);
    }
}
