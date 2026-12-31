# Formats

The map file, the phone app and the watch app share one tile format. Once a map is made, the phone does not
have to understand it: it looks tiles up and passes them on.

If you change anything here, change `tools/prepare_map.py`, `Android/.../make`, `Android/.../map/Tiles.kt`,
`Android/.../map/MapFile.kt` and the watch app together.

## Tiles

Tiles are 0.005 degrees wide and high, about 340 x 560 m in Germany. They are counted from the north-west:

    x = floor((longitude + 180) * 200)
    y = floor((90 - latitude) * 200)

A tile is a list of shapes without a header. A point of interest is a shape with one point.

| Bytes | Meaning |
|---|---|
| 1 | class |
| 1 | number of points n |
| 2 n | x, y of each point, 0..255 from the west and north border of the tile |

Lakes, forests, buildings and squares (8, 11, 14, 23) are solid areas: the points are the corners, each given once, at most
60 because the watch fills polygons of up to 64. Bigger areas are cut into several pieces. A hole is part
of the outline, which goes to the hole and back on the same line. All other shapes with more than one
point are lines. An area whose outline is not complete in the extract is stored as a line of class 7, 12 or 15.
Class 28 is open green land such as fields, meadows, scrub and parks. All other areas are only outlines, class 12.

Buildings are finer, with 8 steps (about 0.3 m) for each step of the grid. The first two points of the shape hold
the first corner as x and y of two bytes each, counted 0..2040. Every further point is the step from the
corner before as two signed bytes. Long walls have extra corners for that. The biggest buildings come first.

Longer lines are split and repeat one point. Everything is cut exactly at tile borders. Shapes are sorted by
importance, so a tile that is too big can simply be cut off after a whole shape.

| Class | | Class | | Class | |
|---|---|---|---|---|---|
| 1 | planned route (added by the phone) | 10 | cliff * | 67 | viewpoint |
| 2 | marked trail | 11 | forest (solid) | 68 | guidepost * |
| 3 | path | 12 | other area | 69 | camp site |
| 4 | track | 13 | power line * | 70 | parking * |
| 5 | minor road, 4 m | 14 | building (solid) * | 71 | landmark |
| 6 | major road, 9 m | 15 | other * | 72 | cave |
| 7 | stream, river | 64 | peak, saddle | 73 | bus or train stop * |
| 8 | lake (solid) | 65 | hut, shelter | 74 | gate, stile * |
| 9 | railway, lift | 66 | water source | 16 | cycle path |
| 17 | minor road, 8 m | 18 | minor road, 13 m | 19 | major road, 14 m |
| 20 | major road, 21 m | 21 | fence, hedge, wall * | 22 | driveway, parking aisle * |
| 23 | square (solid) | 24 | path rated T3 | 25 | path rated T4 |
| 26 | path rated T5 or T6 | 27 | via ferrata | 28 | field, meadow (solid) |

Roads are lines in the middle of a band. The class says how wide the band is, including the pavements, cycle
paths and opposite lanes beside it, which are left out of the map. Marked trails are kept.

Classes 24 to 27 come from `sac_scale`, `cai_scale` and the tags and relations of via ferratas. They replace the class the
way would have otherwise, also that of a marked trail. All other classes say nothing about the difficulty: most ways have
no rating, and T1 and T2 are not marked either.

\* left out when the watch is zoomed out

## Map file (.nwgmap)

All numbers are big-endian.

| Size | Meaning |
|---|---|
| 8 | `NWGMAP7\n`. Version 6 is the same without class 28, version 5 also without 24 to 27, version 4 also without 17 to 23 |
| 4 + n | length and JSON header: name, bbox, tiles, osm_timestamp, created, eps_m, attribution |
| 4 | number of blocks |
| 20 per block | block x (2), block y (2), file offset (8), compressed size (4), raw size (4) |
| rest | the blocks, each compressed with zlib |

A block covers 16 x 16 tiles, block x = tile x / 16. Uncompressed it holds the number of tiles (2), then
for each tile its place in the block (1, row * 16 + column) and its size (4), then all tiles in that order.

## Messages

The watch knows where it is and asks for the tiles it lacks. The phone keeps no record of what it sent, so
a lost message only means that the watch asks again.

The watch can ask in two ways and changes to the other one when it gets no answer. Messages from the watch do
not reach Android with some versions of Garmin Connect
([bug report](https://forums.garmin.com/developer/connect-iq/i/bug-reports/gcm-5-27-3-android-accepts-communications-transmit-messages-from-watch-app-but-never-delivers-them-to-the-companion-app)).

- **Web request:** `GET http://127.0.0.1:28517/tiles?q=4,dataId,level,px,py,x,y,...`, answered by the phone app
  with `{"m": message}`, and `"p": position` if the watch is to use the GPS of the phone. Garmin Connect makes the request on the phone, so nothing leaves it.
- **Message** through Garmin's Android SDK.

`dataId` stands for the current route and maps. When it changes, the watch drops all its tiles.

| Direction | Message |
|---|---|
| watch to phone | `["q", 4, dataId, level, px, py, x, y, x, y, ...]` with the nearest missing tiles first, or none to check the dataId |
| phone to watch | `["s", dataId, styles]`: the styles, whenever the dataId in the request is not the current one |
| phone to watch | `["t", dataId, level, x, y, shapes, x, y, shapes, ...]` with as many of these tiles as fit |
| phone to watch | `["r", dataId]` when the route, the maps or the styles changed |
| phone to watch | `["m", text, seconds, vibrate]` shows a text on the screen. Never as an answer to a request for tiles. Not used yet |

A position is `[latitude, longitude, accuracy, speed, course, age]`: 1e-7 degrees, metres, 0.1 m/s, degrees or -1, and
0.1 seconds. When the watch asks by message and lacks no tiles, the phone sends it as `["p", latitude, ...]`.

A single number after the pairs is the code of the last web request that failed, for the log of the phone app.

The first web request after the app was opened also has `e=how,ran,ago,flags,swipes`, which tells how the app ended
before. how: 0 no end noted, 1 back button, 2 told to stop by the watch. ran and ago are seconds, with 0 both are from the
last full minute. flags: 1 screen off, 2 compass on, 4 opened from a glance, and from 8 on a bit for each part
that was switched off for a test, in the order of `Switches.mc`. Bits 24 to 26 are
1 plus the type of the recorded activity in the order of `Recording.mc`, or 0 without one. swipes counts swipes to the right.
With it comes `d=pulse,screen,quality,battery,memory,hidden,version`: seconds since the last pulse (-1 for none) and since the screen
went on or off, GPS quality 0 to 4, percent, kB, seconds the app was in the background, or 0, and the version
of the watch app, such as 236 for 2.36. Older watch apps leave out the last one or two. Without a wrist there is no pulse.
If the person did not close the app, `s=step|step|...` may follow with readable texts about its last steps, the newest first.

When the person closes the app with the back button, it says goodbye: a web request with `b=1`, or the message `["b"]`.
Without it the phone app offers on the watch to open the app again, if the watch has gone quiet.

`q=4,dataId,8,px,py,speed` asks for the lines of the info page. The answer is `["i",dataId,name,value,...]`
with texts that the watch shows below its battery, up to five lines. speed is the average while walking in cm/s, or 0.

### Turns

After the tiles on the screen, the watch asks for the turns of the route, once for every dataId: `q=4,dataId,6,px,py,offset`.
The answer is `["n",dataId,total,offset,bytes]` with a part of the bytes in Base64, from offset on. The watch asks for the
next part until it has total bytes. total is -1 while the phone is still looking for the turns, and 0 without a route. If there
are no turns or they are switched off, only the points come.

| Bytes | Meaning |
|---|---|
| 1 | version, 3 |
| 2 | number of points n of the simplified route |
| 8 | x and y of the first point (4 each), in 1/2048 of a tile |
| 6 (n - 1) | for each further point the steps in x and y (2 each, signed), and the distance along the route in decimetres (2). 0 is a gap in the route |
| the rest | the hints, see below |

A hint is one turn, or several that are up to 30 m apart:

| Bytes | Meaning |
|---|---|
| 4 | decimetres from the start of the route to the first turn |
| 2 | decimetres from there to the last turn |
| 1 | number of turns |
| 1 | a bit for each turn, the lowest for the first: 1 for left, 0 for right. Where the route goes nearly straight on, this is the side on which it leaves the other path |
| 1 | number of points p of the route in the picture |
| 1 | number of other paths s in the picture |
| 2 p | x and y of the points (1 each, signed), to the east and south. All are in a circle with the radius 115 around 0. The last one is the tip of the arrow |
| 4 s | the start and the end of each other path, in the same way |

The watch stores the bytes. It finds its place on the line by itself, so it announces turns without the phone, and
after it was closed. The phone finds the turns in `Turns.kt`: it follows the route on the paths of the map, connected as for
the way back, and takes the places where another path leaves them. A turn of less than 35 degrees only counts if
another path goes in nearly the same direction. A turn that the line of the route itself does not make is left out.

### The destination

The watch notices the destination with the same line: 20 m or less are left, and it has walked 300 m along the route, or half
of a shorter one, the last 50 m of them without a jump to another part.
It asks whether to remove the route, and after a yes it hides the route and tells the phone with `q=4,dataId,5,px,py,id`, also hours later if the phone was away. id is the
x of the point number n / 2, counted from 0, its y, and the distance at the last point in decimetres, combined with xor. If this
is still the selected route, the phone selects none. The answer is `["e",dataId]`. Until then the watch asks again.

### The way back to the route

The phone compares every position in a request with the route. It adds `"w": [state,seconds,id,text]` to its answers
to web requests. When the watch asks by message and lacks no tiles, it sends the same as `["w",state,seconds,id,text]`.

| State | Meaning |
|---|---|
| 0 | nothing to show, or no longer. A text is shown for a moment |
| 1 | the watch asks the question in text, if its position is good enough |
| 2 | the phone is looking for a way |
| 3 | there is a way |
| 4 | there is no way, the text says so |

seconds is how soon the watch should ask again, 0 without a route. id changes with everything new, so the watch notices what it has already shown.
`q=4,dataId,7,px,py,answer` tells what the person has chosen: 0 no way, 1 a way, or 2 to only get the way of state 3.
The answer is `["w",state,seconds,id,text]`, and with state 3 also `colour,width,x,y,x,y,...` with the points in 1/4096 of a tile.

The map has no connections between ways. The phone connects lines that cross or that end within a few metres of another one
(`WayBack.kt`), so a bridge is connected with what is below it. Classes 26 and 27 are never used, 25 costs ten times as
much as a path and 24 costs 1.3 times as much. Changes to the simplification of lines matter for this.

A tile that comes with a higher level than the watch asked for is shown, but the watch keeps asking for it. The
phone app uses this to send only the route, roads and paths of the four tiles around the position first, with level 9.

The watch starts with dataId 0 and so gets the styles first. `level` 0 asks for everything, 1 leaves out the
details. `px` and `py` are the position in tiles times 256, or -1. `shapes` and `styles` are Base64, because
Garmin's Android SDK cannot send bytes. `shapes` is an empty string if there is nothing in the tile.

Version 3 of the watch app cannot use the position of the phone. Version 2 cannot draw widths in metres and gets styles with widths in pixels.

Version 1 sends `["q", 1, dataId, details, x, y, ...]`, with `details` 1 or 0, and gets the same
back in its tiles. It has its own styles and cannot read buildings, so the phone leaves them out.

## Styles

The watch app only knows how to draw lines, areas, symbols and texts. What they look like comes from the phone
(`WatchStyles.kt`), so most changes to the map need no new watch app. The table starts with:

| Bytes | Meaning |
|---|---|
| 1 | version of the table, 1 |
| 1 | number of layers |
| 3 | colour of the background |
| 2 | seconds after which the watch asks for news although it has all tiles |
| 1 | zoom level at the start |
| 1 | number of zoom levels, for each: centimetres per pixel (2), metres of the scale bar (2), level of its tiles (1) |
| 1 | number of styles |

Then one entry for each class, below 128:

| Bytes | Meaning |
|---|---|
| 1 | class |
| 1 | layer; layers are drawn one after the other, texts and upright symbols always on top |
| 1 | 0 line, 1 area, 2 symbol, 3 text; plus 4 for areas with the finer corners of buildings, plus 8 for lines whose width is on the ground, plus 16 for symbols that stay upright when the map turns |
| 1 | highest level that still shows it, 255 for all |
| 3 | colour |
| 1 | line width in pixels, or in units of 0.1 m |
| 1 | number of parts of the symbol |

After the styles, one byte says where the position comes from: 0 GPS of the watch, 1 of the phone, 2 both.
The watch keeps its GPS off until this has been confirmed by an answer after its start, and with 1 for as long as answers
come. After a minute without one it uses its own GPS. A phone that cannot find positions at all therefore says 0.
Then one byte has flags: 1 if the map must not turn by the compass of the watch. Older phone apps do not send it.

Class 120 is not a class of shapes. If it is there, the watch shows a red diamond at the edge of the screen,
where its compass sees north. Its symbol is only for older watch apps, which draw that instead.

A part of a symbol has a shape (1: 0 polygon, 1 line, 2 disc, 3 circle), colour (3), line width (1), number of
points (1) and the points as signed x and y in pixels. A disc or circle has its centre and then a point whose x is
the radius.

A class may have one style in every layer. Shapes without a style are not drawn. What is switched off
in the legend of the phone app has none, and is left out of the tiles too. A text is a shape whose first
point is its place and whose other bytes are UTF-8, filled up with a zero to an even number. The phone uses
class 100 for it, but no map has texts yet.
