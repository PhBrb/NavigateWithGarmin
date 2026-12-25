import Toybox.Application;
import Toybox.Lang;
import Toybox.WatchUi;

class NavigateApp extends Application.AppBase {
    private var _view as NavigateView?;

    function initialize() {
        AppBase.initialize();
    }

    function onStop(state as Dictionary?) as Void {
        var view = _view;
        if (view != null) {
            view.save();
            view.locator.stop();
            view.stop();
        }
    }

    function getInitialView() as [Views] or [Views, InputDelegates] {
        var view = new NavigateView();
        _view = view;
        view.locator.start(view.restore());
        return [view, new NavigateDelegate(view)];
    }
}
