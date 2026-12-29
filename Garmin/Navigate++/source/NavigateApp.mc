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
        _lastRun = LastRun.begin(state != null && (state[:launchedFromGlance] as Boolean?) == true);
    }

    function onStop(state as Dictionary?) as Void {
        Recording.discard();        // first, so that nothing else can keep it from happening
        var view = _view;
        if (view != null) {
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
        }
        return [view, new NavigateDelegate(view)];
    }
}
