import Toybox.Lang;
import Toybox.System;

// How fast the battery of the watch has emptied on average since the app was opened. This is what the whole
// watch uses. Charging starts it again.
class BatteryUse {
    private const MIN_MS = 600000;          // before that, the steps of the battery level are too coarse
    private const MS_PER_HOUR = 3600000.0;

    private var _startTime as Number = 0;
    private var _startLevel as Float = 0.0;

    function initialize() {
        restart(System.getSystemStats());
    }

    private function restart(stats as System.Stats) as Void {
        _startTime = System.getTimer();
        _startLevel = stats.battery;
    }

    // Call every second, also while nobody looks, to notice that the watch was charged.
    function check() as Void {
        var stats = System.getSystemStats();
        if (stats.charging) {
            restart(stats);
        }
    }

    // In percent per hour, or null if it is not known yet.
    function perHour() as Float? {
        var time = System.getTimer() - _startTime;
        var used = _startLevel - System.getSystemStats().battery;
        return time < MIN_MS || used <= 0 ? null : used * MS_PER_HOUR / time;
    }
}
