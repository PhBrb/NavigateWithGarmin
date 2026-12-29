import Toybox.Activity;
import Toybox.ActivityRecording;
import Toybox.Application;
import Toybox.Lang;
import Toybox.System;

// Records a hike while the app runs, only because a palm on the screen otherwise returns the watch to the watch
// face, which closes the app. During an activity the watch is said to lock the touchscreen instead.
// The recording is always thrown away. Whoever ends the app has to call discard(), otherwise the watch keeps the
// recording and may block its list of activities until it is restarted.
module Recording {
    const TYPE_KEY = "activity";

    // The order is part of the protocol, see docs/FORMATS.md.
    const TYPES = ["Hiking", "Generic", "Indoor walking", "Meditation"] as Array<String>;

    var type as Number = 0;         // the watch may use more or less battery with another type
    var _session as ActivityRecording.Session?;

    function load() as Void {
        var stored = Application.Storage.getValue(TYPE_KEY);
        type = stored instanceof Number && stored >= 0 && stored < TYPES.size() ? stored : 0;
    }

    function create() as ActivityRecording.Session {
        var sport = [Activity.SPORT_HIKING, Activity.SPORT_GENERIC, Activity.SPORT_WALKING, Activity.SPORT_MEDITATION][type];
        var subSport = type == 2 ? Activity.SUB_SPORT_INDOOR_WALKING : Activity.SUB_SPORT_GENERIC;
        return ActivityRecording.createSession({ :name => "Navigate++", :sport => sport as Activity.Sport,
            :subSport => subSport as Activity.SubSport });
    }

    // Returns false if the watch does not record, for example because of an unfinished activity.
    function start() as Boolean {
        try {
            var session = create();
            if (session.isRecording()) {        // left from a crash, perhaps with another type
                session.stop();
                session.discard();
                session = create();
            }
            _session = session;
            return session.start();
        } catch (e) {
            System.println("Recording: " + e.getErrorMessage());
            return false;
        }
    }

    function discard() as Void {
        var session = _session;
        _session = null;
        if (session == null) {
            return;
        }
        try {
            if (session.isRecording()) {
                session.stop();
            }
            if (!session.discard()) {
                System.println("Recording: not discarded");
            }
        } catch (e) {
            System.println("Recording: " + e.getErrorMessage());
        }
    }
}
