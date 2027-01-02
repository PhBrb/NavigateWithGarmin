import Toybox.Application;
import Toybox.Lang;
import Toybox.Math;
import Toybox.Position;
import Toybox.System;

// A position from one of the two receivers.
class Fix {
    var lat as Double;
    var lon as Double;
    var quality as Number;          // like Position.Info.accuracy
    var metres as Float;            // how far off it may be
    var speed as Float?;            // metres per second
    var course as Float?;           // radians from north
    var time as Number;             // when it was measured, System.getTimer()

    function initialize(atLat as Double, atLon as Double, itsQuality as Number, itsMetres as Float,
            itsSpeed as Float?, itsCourse as Float?, itsTime as Number) {
        lat = atLat;
        lon = atLon;
        quality = itsQuality;
        metres = itsMetres;
        speed = itsSpeed;
        course = itsCourse;
        time = itsTime;
    }
}

// Finds the position with the GPS of the watch, of the phone, or both. The phone says which, together
// with the styles. The GPS of the watch needs much of its battery, so it only comes on when the phone wants it, or
// when the phone has not answered for a minute. A phone that answers but knows no position is no reason: it says
// so itself if it cannot find one.
class Locator {
    enum {
        WATCH = 0,
        PHONE = 1,
        BOTH = 2
    }

    private const STORAGE_KEY = "source";
    private const PHONE_LOST_MS = 60000;
    private const MAX_AGE_MS = 10000;       // of a position that is combined with a newer one
    private const METRES_PER_DEGREE = 111320.0d;

    private var _onFix as Method(lat as Double, lon as Double, quality as Number, speed as Float?, course as Float?) as Void;
    private var _source as Number = WATCH;
    private var _gpsOn as Boolean = false;
    private var _answerTime as Number?;     // of the last answer, null until the phone has confirmed the source
    private var _phoneDeadline as Number = 0;
    private var _wasScreenOff as Boolean = false;
    private var _watch as Fix?;
    private var _phone as Fix?;

    function initialize(onFix as Method(lat as Double, lon as Double, quality as Number, speed as Float?, course as Float?) as Void) {
        _onFix = onFix;
    }

    // knownTime: when the app last knew a position, in seconds, or 0.
    function start(knownTime as Number) as Void {
        var stored = Application.Storage.getValue(STORAGE_KEY);
        if (stored instanceof Number) {
            _source = stored;
        }
        _phoneDeadline = System.getTimer() + PHONE_LOST_MS;
        // The last known position lets the map load while GPS is still searching.
        var info = Position.getInfo();
        var time = info.when;
        if (knownTime == 0 || (time != null && time.value() > knownTime)) {
            onPosition(info);
        }
    }

    // The app is hidden and does not use the position. After that, the phone gets time again to answer.
    function pause() as Void {
        switchGps(false);
    }

    function resume() as Void {
        _phoneDeadline = System.getTimer() + PHONE_LOST_MS;
    }

    // Whether the watch looks for its position itself.
    function isSearching() as Boolean {
        return _gpsOn;
    }

    function stop() as Void {
        switchGps(false);
    }

    function setSource(source as Number) as Void {
        if (source != _source) {
            _source = source;
            Application.Storage.setValue(STORAGE_KEY, source);
            _phone = null;
        }
    }

    // After this time without a new position the last one is no longer the current one.
    function lostAfter() as Number {
        return _source == PHONE ? 40000 : 15000;
    }

    // Call regularly, with the time of the last answer from a phone whose styles the watch has, or null.
    function check(isScreenOff as Boolean, answerTime as Number?) as Void {
        if (answerTime != null && answerTime != _answerTime) {
            _answerTime = answerTime;
            _phoneDeadline = answerTime + PHONE_LOST_MS;
        } else if (_wasScreenOff && _answerTime != null && !_gpsOn) {     // meanwhile the watch hardly asked the phone
            _phoneDeadline = System.getTimer() + PHONE_LOST_MS;
        }
        _wasScreenOff = isScreenOff;
        switchGps((_source != PHONE && _answerTime != null) || System.getTimer() - _phoneDeadline > 0);
    }

    private function switchGps(wanted as Boolean) as Void {
        var on = wanted && Switches.isOn(Switches.GPS);
        if (on != _gpsOn) {
            _gpsOn = on;
            _watch = null;
            Steps.event(!on ? "GPS off" : _source != PHONE && _answerTime != null ? "GPS on" : "GPS on, no answer from the phone");
            Position.enableLocationEvents(on ? Position.LOCATION_CONTINUOUS : Position.LOCATION_DISABLE, method(:onPosition));
        }
    }

    function onPosition(info as Position.Info) as Void {
        var location = info.position;
        if (location == null) {
            return;
        }
        var degrees = location.toDegrees();
        onWatchFix(degrees[0].toDouble(), degrees[1].toDouble(), info.accuracy, info.speed, info.heading);
    }

    function onWatchFix(lat as Double, lon as Double, quality as Number, speed as Float?, course as Float?) as Void {
        // Without any fix the watch reports 180 degrees.
        if (lat < -85.0 || lat > 85.0 || lon <= -180.0 || lon >= 179.99) {
            return;
        }
        // The watch only knows how good its position is in words.
        var metres = quality >= Position.QUALITY_GOOD ? 8.0 : quality == Position.QUALITY_USABLE ? 15.0 : 40.0;
        var fix = new Fix(lat, lon, quality, metres, speed, course, System.getTimer());
        _watch = fix;
        var phone = _phone;
        if (phone != null && fix.time - phone.time > MAX_AGE_MS) {
            phone = null;
        }
        if (phone == null) {
            report(fix);
        } else if (quality < Position.QUALITY_POOR) {
            return;                 // the phone knows better
        } else {
            report(combine(fix, advance(phone, fix.time)));
        }
    }

    // data: latitude and longitude in 1e-7 degrees, accuracy in metres, speed in 0.1 metres per second,
    // course in degrees or -1, age in 0.1 seconds.
    function onPhoneFix(data as Array) as Void {
        if (_source == WATCH || data.size() < 6) {
            return;
        }
        var now = System.getTimer();
        var metres = (data[2] as Number).toFloat();
        var quality = metres <= 10 ? Position.QUALITY_GOOD : metres <= 30 ? Position.QUALITY_USABLE : Position.QUALITY_POOR;
        var course = (data[4] as Number) < 0 ? null : Math.toRadians(data[4] as Number).toFloat();
        var speed = (data[3] as Number) / 10.0;
        // Standing still, the phone knows no course. Any will do to say that the speed is known.
        var fix = new Fix((data[0] as Number) / 10000000.0d, (data[1] as Number) / 10000000.0d, quality, metres,
            speed, course == null && speed < 0.4 ? 0.0 : course, now - (data[5] as Number) * 100);
        _phone = fix;
        var watch = _watch;
        // With both, the watch sets the pace as long as it has a position.
        if (_source == PHONE || watch == null || watch.quality < Position.QUALITY_POOR || now - watch.time > MAX_AGE_MS / 2) {
            report(advance(fix, now));
        }
    }

    private function report(fix as Fix) as Void {
        _onFix.invoke(fix.lat, fix.lon, fix.quality, fix.speed, fix.course);
    }

    // Where the phone is now, if it kept going since it measured.
    private function advance(fix as Fix, now as Number) as Fix {
        var seconds = (now - fix.time) / 1000.0;
        var speed = fix.speed;
        var course = fix.course;
        if (speed == null || course == null || seconds <= 0) {
            return fix;
        }
        var way = speed * seconds;
        var lat = fix.lat + way * Math.cos(course) / METRES_PER_DEGREE;
        var lon = fix.lon + way * Math.sin(course) / (METRES_PER_DEGREE * Math.cos(Math.toRadians(fix.lat)));
        // The older it is, the less it counts.
        return new Fix(lat, lon, fix.quality, fix.metres + seconds.toFloat(), speed, course, now);
    }

    // The average of both, in which the more accurate one counts more.
    private function combine(watch as Fix, phone as Fix) as Fix {
        var better = watch.metres <= phone.metres ? watch : phone;
        var north = (phone.lat - watch.lat) * METRES_PER_DEGREE;
        var east = (phone.lon - watch.lon) * METRES_PER_DEGREE * Math.cos(Math.toRadians(watch.lat));
        if (Math.sqrt(north * north + east * east) > 3 * (watch.metres + phone.metres)) {
            return better;          // one of them is wrong
        }
        var a = 1.0d / (watch.metres * watch.metres);
        var b = 1.0d / (phone.metres * phone.metres);
        var part = b / (a + b);
        var moving = watch.quality >= Position.QUALITY_USABLE && watch.speed != null && watch.course != null ? watch : phone;
        return new Fix(watch.lat + (phone.lat - watch.lat) * part, watch.lon + (phone.lon - watch.lon) * part,
            better.quality, better.metres, moving.speed, moving.course, watch.time);
    }
}
