import Toybox.Attention;
import Toybox.Graphics;
import Toybox.Lang;
import Toybox.Math;
import Toybox.System;

// The way back to the route. The phone notices when somebody has left the route, finds the way and provides the
// texts. The watch asks the question, sends the answer and draws the way. docs/FORMATS.md describes the messages.
class WayBack {
    enum { NOTHING, ASK, SEARCHING, WAY, NONE }     // states, given by the phone
    enum { NO, YES, FETCH }                         // answers

    private const STEPS = 4096.0d;          // parts of a tile that the points are counted in
    private const NOTICE_MS = 8000;
    private const MAX_TRIES = 3;            // phone apps before 2.12 do not understand the answers
    private const IDLE_MS = 30000;

    // Whether the position is good enough to bother somebody with a question.
    var isPositionGood as Boolean = false;

    // Goes to the phone with the next request, if there is one.
    var answer as Number?;
    private var _tries as Number = 0;

    private var _state as Number = NOTHING;
    private var _id as Number = 0;          // of what is shown, the phone changes it with every change
    private var _text as String = "";
    private var _noticeEnd as Number = 0;
    private var _seconds as Number = 0;     // until the phone wants to be asked again, or 0
    private var _color as Number = 0;
    private var _width as Number = 0;
    private var _x as Array<Double> = [] as Array<Double>;      // in tiles
    private var _y as Array<Double> = [] as Array<Double>;

    // data: state, seconds until the next question, id, text, and with an answer also colour, width, x, y, x, y, ...
    // Without isAnswer it came along with something else, and the phone may not know the last answer yet.
    function onState(data as Array, isAnswer as Boolean) as Void {
        var state = data[0] as Number;
        _seconds = data[1] as Number;
        var id = data[2] as Number;
        if (answer != null) {
            if (!isAnswer || (answer == YES && (state == ASK || state == NOTHING)) || (answer == NO && state != NOTHING)) {
                return;         // it is sent again
            }
            answer = null;
        }
        if (id == _id) {
            return;
        }
        if (state == WAY) {
            if (data.size() < 10) {
                setAnswer(FETCH);
                return;
            }
            readWay(data);
        } else if (state == ASK && !isPositionGood) {
            return;             // comes again with the next message
        } else if (state != SEARCHING) {
            clearWay();
        }
        var isFirst = _id == 0;
        _id = id;
        _state = state;
        _text = data[3] as String;
        var now = System.getTimer();
        // After the start, the end of an older way is no news.
        _noticeEnd = isFirst && (state == NOTHING || state == NONE) ? now : now + NOTICE_MS;
        if (state == ASK) {
            vibrate([75, 0, 75] as Array<Number>);
        } else if (state == WAY || (state == NONE && !isFirst)) {
            vibrate([50] as Array<Number>);
        }
    }

    private function vibrate(strengths as Array<Number>) as Void {
        var profiles = [] as Array<Attention.VibeProfile>;
        for (var i = 0; i < strengths.size(); i++) {
            profiles.add(new Attention.VibeProfile(strengths[i], 300));
        }
        Attention.vibrate(profiles);
    }

    private function readWay(data as Array) as Void {
        var x = [] as Array<Double>;
        var y = [] as Array<Double>;
        for (var i = 6; i + 1 < data.size(); i += 2) {
            x.add((data[i] as Number) / STEPS);
            y.add((data[i + 1] as Number) / STEPS);
        }
        _color = data[4] as Number;
        _width = data[5] as Number;
        _x = x;
        _y = y;
    }

    private function clearWay() as Void {
        _x = [] as Array<Double>;
        _y = [] as Array<Double>;
    }

    private function setAnswer(code as Number) as Void {
        answer = code;
        _tries = 0;
    }

    // Call with YES or NO when the person has chosen. The question disappears at once.
    function choose(code as Number) as Void {
        setAnswer(code);
        _state = NOTHING;
        _noticeEnd = System.getTimer();
        if (code == NO) {
            clearWay();
        }
    }

    // Call when the answer was sent. Without a reaction, it is sent again a few times.
    function onSent() as Void {
        _tries++;
    }

    // Call before sending. Returns null if there is nothing to send.
    function answerToSend() as Number? {
        if (_tries >= MAX_TRIES) {
            answer = null;
        }
        return answer;
    }

    // When the phone wants to be asked again, in milliseconds from now, or null.
    function checkPause(isIdle as Boolean) as Number? {
        if (_seconds == 0) {
            return null;
        }
        var pause = _seconds * 1000;
        return isIdle && pause < IDLE_MS && _state != SEARCHING ? IDLE_MS : pause;
    }

    function isAsking() as Boolean {
        return _state == ASK;
    }

    function hasWay() as Boolean {
        return _x.size() > 0;
    }

    function notice() as String? {
        return _state != ASK && _text.length() > 0 && System.getTimer() - _noticeEnd < 0 ? _text : null;
    }

    // Changes whenever the picture has to change.
    function version() as Number {
        return _state == ASK ? -_id : _x.size() > 0 ? _id : 0;
    }

    // Draws the way with the position x, y in the middle of the screen, turned by angle.
    function draw(dc as Dc, x as Double, y as Double, scaleX as Float, scaleY as Float, angle as Float) as Void {
        var n = _x.size();
        if (n < 2) {
            return;
        }
        var cos = Math.cos(angle);
        var sin = Math.sin(angle);
        var middle = dc.getWidth() / 2;
        var limit = middle + 10;
        var points = [] as Array<Array<Number> >;
        for (var i = 0; i < n; i++) {
            var east = ((_x[i] - x) * scaleX).toFloat();
            var south = ((_y[i] - y) * scaleY).toFloat();
            points.add([(cos * east - sin * south).toNumber(), (sin * east + cos * south).toNumber()] as Array<Number>);
        }
        // A dark edge first, like the one of the route.
        for (var pass = 0; pass < 2; pass++) {
            var width = pass == 0 ? _width + 4 : _width;
            dc.setColor(pass == 0 ? Graphics.COLOR_BLACK : _color, Graphics.COLOR_TRANSPARENT);
            dc.setPenWidth(width);
            for (var i = 1; i < n; i++) {
                var a = points[i - 1];
                var b = points[i];
                if ((a[0] < -limit && b[0] < -limit) || (a[0] > limit && b[0] > limit)
                        || (a[1] < -limit && b[1] < -limit) || (a[1] > limit && b[1] > limit)) {
                    continue;
                }
                dc.drawLine(middle + a[0], middle + a[1], middle + b[0], middle + b[1]);
                dc.fillCircle(middle + b[0], middle + b[1], width / 2);     // without a notch in the bend
            }
        }
        dc.setPenWidth(1);
    }

    function question() as String {
        return _text;
    }

    // Covers the screen with a question. The marks at the edge are beside the two buttons.
    function drawQuestion(dc as Dc, text as String, yes as String, no as String) as Void {
        var width = dc.getWidth();
        var height = dc.getHeight();
        var center = Graphics.TEXT_JUSTIFY_CENTER | Graphics.TEXT_JUSTIFY_VCENTER;
        dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_TRANSPARENT);
        // The first line is the one with the least room on a round screen.
        var font = dc.getTextWidthInPixels(text, Graphics.FONT_TINY) > width * 72 / 100 ? Graphics.FONT_XTINY : Graphics.FONT_TINY;
        dc.drawText(width / 2, height * 29 / 100, font, text, center);
        var colors = [0x00AA00, 0x555555] as Array<Number>;
        var texts = [yes, no] as Array<String>;
        for (var i = 0; i < 2; i++) {
            var y = buttonY(height, i);
            var half = height * BUTTON_HALF / 100;
            dc.setColor(colors[i], Graphics.COLOR_TRANSPARENT);
            dc.fillRoundedRectangle(width / 4, y - half, width / 2, 2 * half, half);
            dc.setPenWidth(10);
            var angle = i == 0 ? 30 : 330;
            dc.drawArc(width / 2, height / 2, width / 2 - 6, Graphics.ARC_COUNTER_CLOCKWISE, angle - 10, angle + 10);
            dc.setPenWidth(1);
            dc.setColor(Graphics.COLOR_WHITE, Graphics.COLOR_TRANSPARENT);
            dc.drawText(width / 2, y, Graphics.FONT_TINY, texts[i], center);
        }
    }

    private const BUTTON_HALF = 8;          // percent of the screen

    private function buttonY(height as Number, i as Number) as Number {
        return height * (58 + 21 * i) / 100;
    }

    // YES or NO if one of the two was tapped, otherwise null.
    function tapped(x as Number, y as Number, size as Number) as Number? {
        for (var i = 0; i < 2; i++) {
            if (x > size / 4 && x < size * 3 / 4 && (y - buttonY(size, i)).abs() <= size * BUTTON_HALF / 100) {
                return i == 0 ? YES : NO;
            }
        }
        return null;
    }
}
