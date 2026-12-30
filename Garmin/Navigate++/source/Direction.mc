import Toybox.Lang;
import Toybox.Math;
import Toybox.System;

// Decides which way is up on the map. While walking this is the direction of travel from GPS, because the
// arm with the watch points anywhere. GPS knows no direction while standing still, then the compass counts.
//
// The watch may report a direction or speed that is stuck, so this compares them with the way between the
// positions, which shows a turn later but cannot be stuck. A compass that works never gives the same reading
// for long. If it does, the last direction stays.
class Direction {
    private const WALKING = 0.8;            // metres per second
    private const STANDING = 0.4;
    private const STANDING_MS = 3500;       // below that speed, before the compass takes over
    private const START_TURN = 0.14;        // radians, about 8 degrees; smaller changes are mostly noise
    private const STOP_TURN = 0.035;        // about 2 degrees
    private const COMPASS_WEIGHT = 0.3;     // of a new reading, the rest is the average so far
    private const COURSE_WEIGHT = 0.8;
    private const COMPASS_STUCK_MS = 3000;
    private const TURN_PER_TICK = 0.5;      // part of the remaining turn, so that the map swings gently

    private const WAY = 8.0;                // metres, long enough to tell a direction from inexact positions
    private const WAY_MS = 12000;           // in which a walker gets that far
    private const DISAGREE_ANGLE = 1.05;    // 60 degrees
    private const DISAGREE_MS = 5000;       // longer than it takes to go around a corner

    // The latest positions, oldest first: time, x and y in tiles.
    private var _trail as Array<[Number, Double, Double]> = [] as Array<[Number, Double, Double]>;
    private var _disagreesSince as Number?;

    private var _isWalking as Boolean = false;
    private var _slowSince as Number?;
    private var _course as Float?;
    private var _compass as Float?;         // null while it is stuck
    private var _compassTime as Number = 0; // when the reading changed
    private var _isTurning as Boolean = false;

    // Without the compass, the map stays as it is while standing.
    var ignoresCompass as Boolean = false;
    private var _wasFast as Boolean = false;

    // The latest reading of the compass, not smoothed, for checking it.
    var reading as Float?;

    // The direction to show, in radians from north.
    var shown as Float = 0.0;

    function onPositionLost() as Void {
        _trail = [] as Array<[Number, Double, Double]>;
        _disagreesSince = null;
        _isWalking = false;
        _wasFast = false;
    }

    // The position is in tiles, which are tileWidth metres wide.
    function onPosition(speed as Float?, course as Float?, x as Double, y as Double, tileWidth as Float) as Void {
        var way = wayTo(x, y, tileWidth);
        if (way == null) {
            _disagreesSince = null;
        } else if (speed == null || course == null || isWrong(speed, course, way)) {
            speed = WALKING;
            course = way;
        }
        if (speed == null || course == null) {
            _isWalking = false;
            return;
        }
        // Garmin says that standing still, the course may come from the compass. So the first one after a stop
        // does not count.
        var isFirst = ignoresCompass && !_isWalking && !_wasFast;
        _wasFast = speed >= WALKING;
        if (_wasFast && isFirst) {
            return;
        }
        if (_wasFast) {
            _course = _isWalking ? mix(_course, course, COURSE_WEIGHT) : course;
            _isWalking = true;
            _slowSince = null;
        } else if (_isWalking && speed < STANDING) {
            var since = _slowSince;
            if (since == null) {
                _slowSince = System.getTimer();
            } else {
                _isWalking = System.getTimer() - since < STANDING_MS;
            }
        }
    }

    // The direction of the last metres walked, or null if there was no walking.
    private function wayTo(x as Double, y as Double, tileWidth as Float) as Float? {
        var now = System.getTimer();
        while (_trail.size() > 0 && now - _trail[0][0] > WAY_MS) {
            _trail = _trail.slice(1, null);
        }
        var way = null;
        for (var i = _trail.size() - 1; i >= 0 && way == null; i--) {
            var east = (x - _trail[i][1]) * tileWidth;
            var south = (y - _trail[i][2]) * Shapes.TILE_METRES;
            if (east * east + south * south >= WAY * WAY) {
                way = Math.atan2(east, -south).toFloat();
            }
        }
        _trail.add([now, x, y] as [Number, Double, Double]);
        return way;
    }

    // Whether what the watch reports has not matched the way for a while.
    private function isWrong(speed as Float, course as Float, way as Float) as Boolean {
        if (speed >= STANDING && between(course, way).abs() < DISAGREE_ANGLE) {
            _disagreesSince = null;
            return false;
        }
        var since = _disagreesSince;
        if (since == null) {
            _disagreesSince = System.getTimer();
            return false;
        }
        return System.getTimer() - since > DISAGREE_MS;
    }

    function onCompass(heading as Float?) as Void {
        var before = reading;
        reading = heading;
        var now = System.getTimer();
        if (heading != null && before != null && heading != before) {
            _compassTime = now;
            _compass = mix(_compass, heading, COMPASS_WEIGHT);
        } else if (now - _compassTime > COMPASS_STUCK_MS) {
            _compass = null;
        }
    }

    private function target() as Float? {
        return (_isWalking && _course != null) || ignoresCompass ? _course : _compass;
    }

    // Moves the shown direction on. Returns true when it has changed.
    function tick() as Boolean {
        var target = target();
        if (target == null) {
            _isTurning = false;
            return false;
        }
        var rest = between(shown, target);
        if (rest.abs() > START_TURN) {
            _isTurning = true;
        } else if (rest.abs() < STOP_TURN) {
            _isTurning = false;
        }
        if (_isTurning) {
            shown = normal(shown + rest * TURN_PER_TICK);
        }
        return _isTurning;
    }

    // Shows the current direction without swinging there, for a screen that was off.
    function jump() as Void {
        var target = target();
        if (target != null) {
            shown = target;
        }
    }

    private function mix(old as Float?, new_ as Float, weight as Float) as Float {
        return old == null ? new_ : normal(old + between(old, new_) * weight);
    }

    // The shorter way from one direction to another, also across north.
    private function between(from as Float, to as Float) as Float {
        return normal(to - from);
    }

    private function normal(angle as Float) as Float {
        while (angle > Math.PI) {
            angle -= 2 * Math.PI;
        }
        while (angle < -Math.PI) {
            angle += 2 * Math.PI;
        }
        return angle.toFloat();
    }
}
