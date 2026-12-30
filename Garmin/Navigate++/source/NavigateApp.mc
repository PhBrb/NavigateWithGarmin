import Toybox.Application;
import Toybox.Lang;
import Toybox.WatchUi;

class NavigateApp extends Application.AppBase {
    private var _view as NavigateView?;
    private var _lastRun as Array<String>?;

    function initialize() {
        AppBase.initialize();
    }

    function onStart(state as Dictionary?) as Void {
        Switches.load();
        Recording.load();
        Stay.load();
        _lastRun = LastRun.begin(state != null && (state[:launchedFromGlance] as Boolean?) == true);
        var steps = Steps.load();
        if (steps != null && _lastRun != null) {
            _lastRun.add(steps);
        }
        Steps.event("App opened");
    }

    function onActive(state as Dictionary?) as Void {
        Steps.event("App active");
    }

    function onInactive(state as Dictionary?) as Void {
        Steps.event("App inactive");
    }

    function onStop(state as Dictionary?) as Void {
        // The watch may say here why it closes the app.
        Steps.event("App stopped" + (state == null || state.size() == 0 ? "" : ((state[:suspend] as Boolean?) == true ? ", suspended " : " ") + state));
        Stay.endSession();
        Recording.discard();        // first, so that nothing else can keep it from happening
        var view = _view;
        if (view != null) {
            view.noteScreen();      // it may have changed since the timer looked
            view.noteEnd();
            view.save();
            view.locator.stop();
            view.stop();
        }
    }

    function getInitialView() as [Views] or [Views, InputDelegates] {
        var view = new NavigateView();
        _view = view;
        view.setLastRun(_lastRun);
        view.locator.start(view.restore());
        if (Switches.isOn(Switches.RECORDING) && !Recording.start()) {
            Recording.discard();
            Switches.failed = 1 << Switches.RECORDING;
            Steps.event("Recording failed");
        }
        return [view, new NavigateDelegate(view)];
    }
}
