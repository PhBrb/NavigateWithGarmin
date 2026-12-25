import Toybox.Application;
import Toybox.Lang;
import Toybox.System;
import Toybox.Time;

// Keeps what the app showed when it was closed, so that it can show the same at once when it is opened
// again, before GPS and the phone answer.
class SavedState {
    private const VERSION = 1;              // change it when the bytes of tiles or styles change
    private const KEY = "state";
    private const CHUNK_BYTES = 8000;       // tiles are stored in portions, one large value could be refused

    var lat as Double = 0.0d;
    var lon as Double = 0.0d;
    var time as Number = 0;                 // seconds, like Time.now().value()
    var zoom as Number = 0;
    var northUp as Boolean = false;
    var useWeb as Boolean = true;           // how the phone answered
    var dataId as Number = 0;
    var styles as ByteArray = []b;
    var tiles as Array<Tile> = [] as Array<Tile>;

    function save() as Void {
        try {
            // Without this entry the others do not count. It is written last, in case the time runs out.
            Application.Storage.deleteValue(KEY);
            var chunks = 0;
            var chunk = [] as Array<Application.Storage.ValueType>;
            var bytes = 0;
            for (var i = 0; i < tiles.size(); i++) {
                var tile = tiles[i];
                var data = tile.data;
                chunk.addAll([tile.x, tile.y, tile.level, data] as Array<Application.Storage.ValueType>);
                bytes += data == null ? 0 : data.size();
                if (bytes >= CHUNK_BYTES || i == tiles.size() - 1) {
                    Application.Storage.setValue(KEY + chunks, chunk);
                    chunks++;
                    chunk = [] as Array<Application.Storage.ValueType>;
                    bytes = 0;
                }
            }
            Application.Storage.setValue(KEY, [VERSION, lat, lon, Time.now().value(), zoom, northUp, useWeb, dataId, styles, chunks]
                as Array<Application.Storage.ValueType>);
        } catch (e) {
            System.println("Not saved: " + e.getErrorMessage());
        }
    }

    // Returns false if there is nothing useful.
    function load() as Boolean {
        try {
            var fields = Application.Storage.getValue(KEY);
            if (!(fields instanceof Array) || fields.size() != 10 || !VERSION.equals(fields[0])) {
                return false;
            }
            lat = fields[1] as Double;
            lon = fields[2] as Double;
            time = fields[3] as Number;
            zoom = fields[4] as Number;
            northUp = fields[5] as Boolean;
            useWeb = fields[6] as Boolean;
            dataId = fields[7] as Number;
            styles = fields[8] as ByteArray;
            for (var i = 0; i < (fields[9] as Number); i++) {
                var chunk = Application.Storage.getValue(KEY + i) as Array;
                for (var j = 0; j + 3 < chunk.size(); j += 4) {
                    tiles.add(new Tile(chunk[j] as Number, chunk[j + 1] as Number, chunk[j + 2] as Number,
                        chunk[j + 3] as ByteArray?));
                }
            }
            return true;
        } catch (e) {
            System.println("Not restored: " + e.getErrorMessage());
            return false;
        }
    }
}
