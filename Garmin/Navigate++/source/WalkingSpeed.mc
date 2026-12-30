import Toybox.Lang;
import Toybox.System;

// The average speed of the last seconds of walking. It keeps its value while standing still.
class WalkingSpeed {
    private const AVERAGE_MS = 20000;
    private const WALKING = 0.5;            // metres per second
    private const MIN_SAMPLES = 3;

    private var _times as Array<Number> = [] as Array<Number>;
    private var _speeds as Array<Float> = [] as Array<Float>;

    var average as Float?;

    function add(speed as Float?) as Void {
        if (speed == null || speed < WALKING) {
            return;
        }
        var now = System.getTimer();
        while (_times.size() > 0 && now - _times[0] > AVERAGE_MS) {
            _times = _times.slice(1, null);
            _speeds = _speeds.slice(1, null);
        }
        _times.add(now);
        _speeds.add(speed);
        if (_speeds.size() >= MIN_SAMPLES) {
            var sum = 0.0;
            for (var i = 0; i < _speeds.size(); i++) {
                sum += _speeds[i];
            }
            average = sum / _speeds.size();
        }
    }
}
