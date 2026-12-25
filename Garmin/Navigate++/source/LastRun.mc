import Toybox.Application;
import Toybox.Lang;
import Toybox.System;
import Toybox.Time;

// Remembers how the app ended, because the watch does not say so when it closes an app by itself. The next
// start tells it to the phone.
module LastRun {
    const KEY = "run";

    enum { CRASHED, BACK_BUTTON, CLOSED_BY_WATCH }

    enum { SCREEN_OFF = 1, COMPASS_ON = 2, FROM_GLANCE = 4 }

    var _start as Number = 0;
    var _fromGlance as Boolean = false;

    // Returns how the run before ended as "how,seconds it ran,seconds since then,flags,swipes", or null.
    // After a crash nobody noted the end, then the seconds count from the start.
    function begin(fromGlance as Boolean) as String? {
        var report = null;
        _start = Time.now().value();
        _fromGlance = fromGlance;
        try {
            var run = Application.Storage.getValue(KEY);
            if (run instanceof Array && run.size() == 5) {
                report = run[0] + "," + run[1] + "," + (_start - (run[2] as Number)) + "," + run[3] + "," + run[4];
            }
            store(CRASHED, 0, 0);
        } catch (e) {
            System.println("Last run: " + e.getErrorMessage());
        }
        return report;
    }

    function end(byButton as Boolean, screenOff as Boolean, compassOn as Boolean, swipes as Number) as Void {
        try {
            store(byButton ? BACK_BUTTON : CLOSED_BY_WATCH,
                (screenOff ? SCREEN_OFF : 0) | (compassOn ? COMPASS_ON : 0), swipes);
        } catch (e) {
            System.println("Last run: " + e.getErrorMessage());
        }
    }

    function store(how as Number, flags as Number, swipes as Number) as Void {
        var now = Time.now().value();
        Application.Storage.setValue(KEY, [how, now - _start, now, flags | (_fromGlance ? FROM_GLANCE : 0), swipes]
            as Array<Application.Storage.ValueType>);
    }
}
