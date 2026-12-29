import Toybox.Application;
import Toybox.Lang;
import Toybox.System;
import Toybox.WatchUi;

// Parts of the app that can be switched off, to find out which of them makes the watch close it. They only change
// when the app starts, so that each run has the same parts from start to end.
module Switches {
    const KEY = "off";

    // The order is part of the protocol, see docs/FORMATS.md.
    enum { GPS, WEB, MESSAGES, PICTURE, TURNING, COMPASS, PULSE, FAST_TIMER, SAVING, BLACK_SCREEN, RECORDING,
        SCREEN_STATE, TIMER }

    const NAMES = ["GPS of watch", "Web requests", "Phone messages", "Map picture", "Turning map", "Compass",
        "Pulse", "Fast timer", "Saving", "Black screen", "Recording", "Screen reading", "Timer"] as Array<String>;

    var mask as Number = 0;         // a bit for each part that is off
    var failed as Number = 0;       // a bit for each part that is on but did not work, the history has it as off

    function load() as Void {
        var stored = Application.Storage.getValue(KEY);
        mask = stored instanceof Number ? stored : 0;
    }

    function isOn(part as Number) as Boolean {
        return (mask & (1 << part)) == 0;
    }

    // Such as "GPS of watch, Pulse", or an empty text.
    function describe(mask as Number) as String {
        var text = "";
        for (var i = 0; i < NAMES.size(); i++) {
            if ((mask & (1 << i)) != 0) {
                text += (text.length() > 0 ? ", " : "") + NAMES[i];
            }
        }
        return text;
    }

    // A switch for each part, and below them how the app ended the last few times.
    function menu() as WatchUi.Menu2 {
        var menu = new WatchUi.Menu2({ :title => "Switch off" });
        for (var i = 0; i < NAMES.size(); i++) {
            menu.addItem(new WatchUi.ToggleMenuItem(NAMES[i], null, i, isOn(i), null));
        }
        var runs = LastRun.history();
        for (var i = 0; i < runs.size(); i++) {
            menu.addItem(new WatchUi.MenuItem(runs[i][0], runs[i][1], null, null));
        }
        return menu;
    }
}

class SwitchesDelegate extends WatchUi.Menu2InputDelegate {
    private var _view as NavigateView;
    private var _mask as Number;

    function initialize(view as NavigateView) {
        Menu2InputDelegate.initialize();
        _view = view;
        _mask = Switches.mask;
    }

    function onSelect(item as WatchUi.MenuItem) as Void {
        var part = item.getId();
        if (part instanceof Number && item instanceof WatchUi.ToggleMenuItem) {
            _mask = item.isEnabled() ? _mask & ~(1 << part) : _mask | (1 << part);
        }
    }

    // A change closes the app. The next start is a new run without the parts.
    function onBack() as Void {
        if (_mask != Switches.mask) {
            Application.Storage.setValue(Switches.KEY, _mask);
            _view.exitByButton();
        }
        WatchUi.popView(WatchUi.SLIDE_IMMEDIATE);
    }
}
