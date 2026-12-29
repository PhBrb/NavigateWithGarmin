import Toybox.Activity;
import Toybox.ActivityRecording;
import Toybox.Lang;
import Toybox.System;

// Records a hike while the app runs, only because a palm on the screen otherwise returns the watch to the watch
// face, which closes the app. During an activity the watch is said to lock the touchscreen instead.
// The recording is always thrown away. Whoever ends the app has to call discard(), otherwise the watch keeps the
// recording and may block its list of activities until it is restarted.
module Recording {
    var _session as ActivityRecording.Session?;

    // Returns false if the watch does not record, for example because of an unfinished activity.
    function start() as Boolean {
        try {
            var session = ActivityRecording.createSession({ :name => "Navigate++", :sport => Activity.SPORT_HIKING });
            _session = session;
            // After a crash this can be the session from before, which may still be recording.
            return session.isRecording() || session.start();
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
