# NavigateWithGarmin

Shows a planned GPX route on a Garmin watch, with the surrounding map. An Android app holds the route and
the offline maps and streams the area around you to the watch. Made for the vívoactive 5.

| Route and map | The next turn | After a swipe right | The way back |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/watch-map.png" alt="Watch: map with the planned route in pink" width="170"> | <img src="docs/screenshots/watch-turn.png" alt="Watch: a turn to the left in 120 m, with a circle around the junction" width="170"> | <img src="docs/screenshots/watch-info.png" alt="Watch: time, battery, distance left, distance travelled, arrival and sunset" width="170"> | <img src="docs/screenshots/watch-way-back.png" alt="Watch: a yellow line leads back to the pink route" width="170"> |

| Routes and maps | The same map on the phone | Legend |
|:---:|:---:|:---:|
| <img src="docs/screenshots/phone-routes.png" alt="Phone: list of routes and maps" width="250"> | <img src="docs/screenshots/phone-map.png" alt="Phone: map with the planned route, its turns and difficult paths" width="250"> | <img src="docs/screenshots/phone-legend.png" alt="Phone: map with its legend" width="250"> |

The screenshots come from simulators and show an invented route near Innsbruck. Map data ©
[OpenStreetMap](https://www.openstreetmap.org/copyright) contributors.

## Use

1. **Get a map in the phone app.** "Get a map" asks for a place or takes the route, downloads the data and makes the
   map on the phone. After that no connection is needed. Use Wi-Fi: cities have 20 to 250 MB, regions up to several
   hundred. The download is kept for 30 days for further maps of the same region, unless you
   switch that off. "On this phone" lists the downloads that cover the chosen area, and .osm.pbf files you have added.
2. **Add your GPX files.** The app keeps them all, and the selected one is shown. Tap it again to have only the map.
3. **Open Navigate++ on the watch.** The phone can stay in your pocket.

The data comes from [BBBike](https://download.bbbike.org/osm/bbbike) for cities and
[Geofabrik](https://download.geofabrik.de) for all other regions. They see which region is downloaded, but not the
chosen area. A `.osm.pbf` file that is already on the phone works too.

Maps can also be made on a PC, for example for areas that are too big for the phone: run
`python3 tools/prepare_map.py region.osm.pbf`, with `--bbox west,south,east,north` for a smaller area. Copy the
`.nwgmap` file into a folder on the phone, such as `Download/Maps`, and choose that folder in the app.

### On the watch

| What | How it works |
|---|---|
| Start | Open the phone app once, then open Navigate++ in the list of apps on the watch. The phone can stay in your pocket, but the phone app has to stay connected. |
| Zoom | Tap twice quickly on the upper half of the screen to zoom in, or on the lower half to zoom out. There are four steps. A single tap does nothing, so you can use it to light up the screen. |
| Turn the map | Press the upper button to switch between two views: the map turns so that your direction is up, or north stays up. |
| More information | Swipe to the right to see the time, the battery of the watch and how much of it the watch has used per hour since you opened the app, the distance left on your route from the point on it that is closest to you, the distance travelled along the route, the time of arrival, and the sunset. The arrival uses your average speed over the last 20 seconds of walking. Swipe to the left or press the lower button to go back to the map. Grey values are old, because the phone did not answer. The battery use appears 10 minutes after opening the app, once the level has dropped. It counts everything the watch does, and starts again when you charge the watch. |
| Last steps | When the app ended without the back button, the next start shows the last things the app did and noticed, such as drawing, touches, buttons, the screen going off or a lost pulse, the newest first. Press the lower button to go to the map. To see them again, swipe to the right, touch and hold, and choose "Last steps". "Step log" above it switches this off, or saves with every step, which also covers an end without notice but needs more battery. They also go to "Share details" in the phone app. |
| Close | Press the lower button twice within three seconds while you see the map. After the first press the watch shows "Press again to close", so that one press by accident does no harm. The watch remembers the last place, the zoom and the map around you. |
| Closed by the watch | The watch sometimes closes apps by itself. If the phone hears nothing from Navigate++ for 90 seconds and you have not closed it with the lower button, the phone shows a notification. The watch shows it too if Garmin Connect may forward the notifications of the phone app. Then open Navigate++ again in the list of apps on the watch. "Notify me when it closes unexpectedly" in the phone app switches this off. |
| Move the map | This is not possible. Your position is always in the middle. To look at other places, use "Show map on this phone". |
| Arrow in the middle | This is you. While you walk it points in your walking direction, and while you stand it points where the compass of the watch points, or stays as it was if the compass gives nothing new or you have chosen "Ignore the compass of the watch" in the phone app. Green means that the position is current. Grey means that it is old or missing. |
| Red triangle at the edge | It points north on the map. |
| Activity | While the app is open, it records an activity, because covering the screen could otherwise close it. It always throws the recording away. To choose another type of activity or none, swipe to the right, touch and hold, and choose "Activity type". |
| Red diamond at the edge | North according to the compass of the watch. It is only there if you switch it on under "Debug" in the phone app. If it lies on the red triangle, both agree. |
| Yellow line | The way from you back to the route. When you are more than 100 m away from the route, the watch vibrates and asks if it should show one. Press the upper button for yes or the lower one for no, or tap the answer. After a no, it asks again only once you have been back on the route. To get a way without being asked, or to remove it, swipe to the right and press the upper button. The way follows the roads and paths of the map, but the map does not know which of them are private, closed or on a bridge, so look before you follow it. It starts with a straight line to the nearest path, which may cross steep ground. It never uses paths rated T5 or T6 or via ferratas, uses T4 only if there is hardly another way and then says so, and avoids T3 a little. Paths without a rating count as normal ones. |
| Lines with red edges | Difficult paths. A white middle means T3 on the hiking scale (demanding mountain hiking), a yellow middle T4 (alpine hiking), and a black middle T5, T6 or a via ferrata, a climbing route with steel cables. The middle also shows on your planned route. Volunteers enter these ratings in OpenStreetMap and many are missing, so a path without red edges can be dangerous too. Ice, damage and closures are not shown. Maps made with version 2.12 or older do not have these marks. |
| Pink line | Your planned route. At its end, the watch vibrates three times and asks if it should remove the route. Press the upper button for yes or the lower one for no, or tap the answer. After a yes, the line disappears and the route is no longer selected in the phone app, but stays in its list. This also works while the phone is away. Without an answer, the route stays. The watch only asks if you have walked at least 300 m along the route, or half of a shorter one. The legend of the map on the phone explains the other lines and symbols. |
| Arrow with a distance | Where other paths leave your route, the watch vibrates about 40 m before and shows which way to go: one long vibration for left, two short ones for right. The picture shows the junction as you arrive from below, or with north up when the map has north up. Your way is pink with an arrow at its end, other paths are grey. On the map, a white circle is around the same place. The scale is hidden meanwhile. Turns that are up to 30 m apart share one picture and one series of vibrations, in the order of the turns. It appears from 200 m before. The watch keeps the turns, so this also works without the phone. There are none where the map has no path, while you are more than 40 m off the route, or when you walk it backwards. The map can be wrong or out of date, so look at the signs too. |
| Bar at the bottom | The scale: 50, 100, 200 or 500 m, depending on the zoom. The two larger ones leave out details such as buildings. |
| Time at the top | The time of day. |
| "Waiting for GPS" | There is no current position. Outdoors it can take a few minutes. The map shows the last known place. |
| "Waiting for phone" | The phone does not answer. Check that Bluetooth is on, that Garmin Connect is running, and that the phone app does not say "Stopped". The map that is already on the watch stays visible. A number in brackets is an error code that helps to find the cause. |
| "Loading map" | Parts of the map are on their way from the phone. |

The watch keeps up to 50 pieces of the map, each about 340 x 560 m in Germany. That is enough for the widest
zoom, and they stay on the watch when the phone is away.

The phone app explains most of this under "How to use the watch app", together with the error codes.

### On the phone

"Show map on this phone" opens the same map and route on the phone, with the phone's own GPS. It works without
the watch. Its legend explains the symbols and hides what you do not need, on the phone and on the watch.
Fields and meadows are only filled on maps made with version 2.37 or newer.

These options are on the first page of the phone app:

| Option | What it does |
|---|---|
| Position on the watch | The watch can use its own GPS, the GPS of the phone, which saves its battery, or both. With the GPS of the phone, the watch only turns on its own when the phone has not answered for a minute or cannot use its GPS. |
| Ignore the compass of the watch | The map then only turns by your walking direction. |
| Announce turns on the watch | Switches the arrows with a distance on and off. |
| Notify me when it closes unexpectedly | See "Closed by the watch" above. |
| Disconnect 10 minutes after I close it | After you close the watch app, the phone app stops sending the map and its permanent notification disappears. Open the phone app again before your next walk. |

## Develop

| Part | Folder | Build and test |
|---|---|---|
| Map script | `tools` | `python3 -m unittest discover tools/tests` |
| Phone app | `Android` | `./gradlew assembleDebug testDebugUnitTest` (JDK 17) |
| Watch app | `Garmin/Navigate++` | Connect IQ SDK, "Monkey C: Build Current Project" |

Android installs a new version over the old one only if both are signed with the same key and `versionCode` in
`Android/gradle.properties` is higher. So raise it for every version you hand out, and build with the same
`~/.android/debug.keystore` each time. The key does not belong in this repository.

The phone app has its own version of the map script in `Android/.../make`. Both have to give the same tiles, which
the tests of the app check with a map of an invented town. After a change to the script, run
`python3 tools/tests/test_prepare_map.py --write-sample` and change the app until its tests pass again.

[docs/FORMATS.md](docs/FORMATS.md) describes the map file and the messages.

Map data © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors, ODbL.
