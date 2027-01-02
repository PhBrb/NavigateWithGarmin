package com.garmin.android.apps.connectiq.sample.comm.link

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles

/** Where the watch gets its position from. The order is part of the protocol. */
enum class PositionSource { WATCH, PHONE, BOTH }

/** What the user can choose for the watch. It travels with the styles. */
data class WatchOptions(
    val source: PositionSource = PositionSource.WATCH,

    /** Marks where the compass of the watch sees north, for checking the compass. */
    val compassNorth: Boolean = false,

    /** See [RoadsFirst]. This is no part of the styles. */
    val roadsFirst: Boolean = true,

    /** See [SilenceTimer]. */
    val notifyClosed: Boolean = true,

    /** Whether the watch announces the turns of the route, see [TurnGuide]. This is no part of the styles. */
    val turns: Boolean = true,

    /** Whether the map on the watch only turns by the walking direction, never by the compass of the watch. */
    val ignoreCompass: Boolean = false,

    /** The classes that are switched off in the legend of the map, see [Tiles.legendKind]. */
    val hidden: Set<Int> = emptySet()
)
