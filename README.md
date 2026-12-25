# NavigateWithGarmin

Shows a planned GPX route on a Garmin watch, with the surrounding map. An Android app holds the route and
the offline maps and streams the area around you to the watch. Made for the vívoactive 5.

## Use

1. **Prepare a map on a PC.** Download an extract from [Geofabrik](https://download.geofabrik.de) and run
   `python3 tools/prepare_map.py region.osm.pbf`. Add `--bbox west,south,east,north` for a
   smaller area.
2. **Copy the `.nwgmap` file to the phone**, into a folder such as `Download/Maps`.
3. **In the phone app**, choose that folder and a GPX file. New maps in the folder are found automatically.
4. **Open Navigate++ on the watch.** The phone can stay in your pocket.

On the watch, tap twice on the upper half to zoom in and twice on the lower half to zoom out. The upper button switches
between north up and walking direction up. The red dot marks north.

"Show map on this phone" opens the same map and route on the phone, with the phone's own GPS. It works without
the watch. Its legend explains the symbols and hides what you do not need, on the phone only.

## Develop

| Part | Folder | Build and test |
|---|---|---|
| Map script | `tools` | `python3 -m unittest discover tools/tests` |
| Phone app | `Android` | `./gradlew assembleDebug testDebugUnitTest` (JDK 17) |
| Watch app | `Garmin/Navigate++` | Connect IQ SDK, "Monkey C: Build Current Project" |

Android installs a new version over the old one only if both are signed with the same key and `versionCode` in
`Android/gradle.properties` is higher. So raise it for every version you hand out, and build with the same
`~/.android/debug.keystore` each time. The key does not belong in this repository.

[docs/FORMATS.md](docs/FORMATS.md) describes the map file and the messages.

Map data © [OpenStreetMap](https://www.openstreetmap.org/copyright) contributors, ODbL.
