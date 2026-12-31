package com.garmin.android.apps.connectiq.sample.comm.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.widget.CheckBox
import android.widget.LinearLayout
import com.garmin.android.apps.connectiq.sample.comm.R
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles

/** Explains the map. Every entry has a check mark that shows or hides its kind, and remembers it. */
class Legend(private val list: LinearLayout, private val onChange: (hidden: Set<Int>) -> Unit) {
    private val settings = settings(list.context)
    private val density = list.resources.displayMetrics.density
    private val painter = MapPainter(density)
    private val boxes = mutableMapOf<Int, CheckBox>()

    var hidden: Set<Int> = hidden(list.context)
        private set

    init {
        for ((kind, name) in ENTRIES) {
            val box = CheckBox(list.context)
            val label = box.resources.getString(name)
            box.text = if (Tiles.isDetail(kind)) box.resources.getString(R.string.legend_detail, label) else label
            box.gravity = Gravity.CENTER_VERTICAL
            box.minHeight = (44 * density).toInt()
            box.compoundDrawablePadding = (12 * density).toInt()
            box.setCompoundDrawablesRelativeWithIntrinsicBounds(Sample(kind), null, null, null)
            box.isChecked = kind !in hidden
            box.setOnCheckedChangeListener { _, checked -> change(if (checked) hidden - kind else hidden + kind) }
            boxes[kind] = box
            list.addView(box, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
    }

    fun setAll(visible: Boolean) {
        change(if (visible) emptySet() else boxes.keys.toSet())
        for ((kind, box) in boxes) box.isChecked = kind !in hidden
    }

    private fun change(value: Set<Int>) {
        if (value == hidden) return
        hidden = value
        settings.edit().putStringSet(HIDDEN, value.map { it.toString() }.toSet()).apply()
        onChange(value)
    }

    private inner class Sample(private val kind: Int) : Drawable() {
        override fun getIntrinsicWidth() = (36 * density).toInt()
        override fun getIntrinsicHeight() = (20 * density).toInt()
        override fun draw(canvas: Canvas) {
            canvas.save()
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            painter.drawSample(canvas, kind, bounds.width().toFloat(), bounds.height().toFloat())
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(filter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val HIDDEN = "hidden"

        private fun settings(context: Context) = context.getSharedPreferences("legend", Context.MODE_PRIVATE)

        /** What is switched off, also while no map is open. */
        fun hidden(context: Context): Set<Int> =
            settings(context).getStringSet(HIDDEN, null).orEmpty().mapNotNull { it.toIntOrNull() }.toSet()

        /** All classes of docs/FORMATS.md. */
        private val ENTRIES = listOf(
            1 to R.string.kind_route, 2 to R.string.kind_trail, 3 to R.string.kind_path,
            Tiles.DIFFICULT to R.string.kind_difficult, Tiles.ALPINE to R.string.kind_alpine, Tiles.EXTREME to R.string.kind_extreme,
            16 to R.string.kind_cycleway, 4 to R.string.kind_track,
            5 to R.string.kind_minor_road, 6 to R.string.kind_major_road, 9 to R.string.kind_rail,
            7 to R.string.kind_stream, 8 to R.string.kind_lake, 11 to R.string.kind_forest,
            12 to R.string.kind_area, 14 to R.string.kind_building, 10 to R.string.kind_cliff, 21 to R.string.kind_fence,
            13 to R.string.kind_power, 15 to R.string.kind_other,
            64 to R.string.kind_peak, 67 to R.string.kind_view, 65 to R.string.kind_hut, 66 to R.string.kind_drink,
            68 to R.string.kind_sign, 71 to R.string.kind_landmark, 72 to R.string.kind_cave, 69 to R.string.kind_camp,
            70 to R.string.kind_parking, 73 to R.string.kind_stop, 74 to R.string.kind_gate
        )
    }
}
