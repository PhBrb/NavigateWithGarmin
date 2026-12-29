package com.garmin.android.apps.connectiq.sample.comm.view

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.location.Location
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import com.garmin.android.apps.connectiq.sample.comm.route.Turns
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos

/**
 * The map with the phone's position, north up. A picture somewhat larger than the screen is drawn in the
 * background; moving and zooming only shift and stretch it until the next one is ready.
 */
class MapView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private class Picture(val bitmap: Bitmap, val area: Area, val version: Int)

    /** Returns the shapes of a tile. Called on a background thread. */
    var tiles: (Int, Int) -> ByteArray = { _, _ -> ByteArray(0) }

    /** Classes that the user does not want to see. */
    var hidden = emptySet<Int>()
        set(value) {
            field = value
            reload()
        }

    /** The places on the route that the watch announces. */
    var turns = emptyList<Turns.Turn>()
        set(value) {
            if (field !== value) {
                field = value
                invalidate()
            }
        }

    /** Called when the user moves the map away from the position, or back to it. */
    var onFollowChanged: (Boolean) -> Unit = {}

    /** Whether the map moves along with the position. */
    var following = true
        private set(value) {
            if (field != value) {
                field = value
                onFollowChanged(value)
            }
        }

    /** The middle of the screen in tiles, or null while there is nothing to show. */
    var centre: Tiles.Point? = null
        private set

    private val density = resources.displayMetrics.density
    private val painter = MapPainter(density)
    private var metresPerDp = 2.0
    private var location: Location? = null

    private var worker: ExecutorService? = null
    private var front: Picture? = null
    private var spare: Bitmap? = null
    private var drawing = false
    private var version = 0

    private val shown = RectF()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arrow = Path().apply {
        moveTo(0f, -13f * density)
        lineTo(9f * density, 10f * density)
        lineTo(0f, 5f * density)
        lineTo(-9f * density, 10f * density)
        close()
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom(1.0 / detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) = update()
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (e2.pointerCount > 1) return false
            val from = centre ?: return false
            following = false
            centre = Tiles.Point(from.x + distanceX / scaleX(from.y), from.y + distanceY / scaleY())
            update()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoom(0.5, e.x, e.y)
            return true
        }
    })

    fun setLocation(value: Location) {
        location = value
        if (following) centre = Tiles.project(value.latitude, value.longitude)
        update()
    }

    /** Moves the map back to the position and keeps it there. */
    fun follow() {
        following = true
        location?.let { centre = Tiles.project(it.latitude, it.longitude) }
        update()
    }

    fun show(lat: Double, lon: Double) {
        following = false
        lookAt(lat, lon)
    }

    /** Moves the map without giving up on the position: it takes over as soon as it is known. */
    fun lookAt(lat: Double, lon: Double) {
        centre = Tiles.project(lat, lon)
        update()
    }

    fun zoomBy(factor: Double) = zoom(factor, width / 2f, height / 2f)

    /** The route or the maps have changed. */
    fun reload() {
        version++
        update()
    }

    private fun zoom(factor: Double, x: Float, y: Float) {
        val from = centre ?: return
        val old = metresPerDp
        metresPerDp = (old * factor).coerceIn(MIN_METRES_PER_DP, MAX_METRES_PER_DP)
        if (!following) { // the place under the fingers stays there
            val moved = 1 - metresPerDp / old
            val perPixel = old / density
            centre = Tiles.Point(
                from.x + (x - width / 2f) * perPixel * moved / tileWidth(from.y),
                from.y + (y - height / 2f) * perPixel * moved / TILE_METRES
            )
        }
        update()
    }

    private fun tileWidth(y: Double) = TILE_METRES * cos((90 - y / Tiles.PER_DEGREE) * PI / 180)
    private fun scaleX(y: Double) = tileWidth(y) * density / metresPerDp
    private fun scaleY() = TILE_METRES * density / metresPerDp

    /** Shows what is there and draws a new picture if that is not good enough. */
    private fun update() {
        invalidate()
        val centre = centre ?: return
        val worker = worker ?: return
        if (drawing || width == 0 || height == 0) return
        val scaleX = scaleX(centre.y)
        val scaleY = scaleY()
        val old = front
        if (old != null && old.version == version) {
            val stretch = scaleY / old.area.scaleY
            val screen = Area(centre.x, centre.y, scaleX, scaleY, width, height)
            val covered = screen.left >= old.area.left && screen.right <= old.area.right &&
                screen.top >= old.area.top && screen.bottom <= old.area.bottom
            val sharp = if (pinch.isInProgress) stretch in 0.6..1.7 else stretch in 0.999..1.001
            if (covered && sharp) return
        }
        val pictureWidth = (width * MARGIN).toInt()
        val pictureHeight = (height * MARGIN).toInt()
        val bitmap = spare?.takeIf { it.width == pictureWidth && it.height == pictureHeight }
            ?: Bitmap.createBitmap(pictureWidth, pictureHeight, Bitmap.Config.RGB_565)
        spare = null
        val area = Area(centre.x, centre.y, scaleX, scaleY, pictureWidth, pictureHeight)
        val details = metresPerDp <= LAST_DETAILED
        val next = Picture(bitmap, area, version)
        val source = tiles
        val without = hidden
        drawing = true
        worker.execute {
            painter.draw(Canvas(bitmap), area, details, without, source)
            post {
                drawing = false
                spare = front?.bitmap
                front = next
                update()
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        worker = Executors.newSingleThreadExecutor()
        update()
    }

    override fun onDetachedFromWindow() {
        worker?.shutdown()
        worker = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        update()
    }

    @SuppressLint("ClickableViewAccessibility") // the buttons next to the map do the same
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(MapPainter.BACKGROUND)
        val centre = centre ?: return
        val scaleX = scaleX(centre.y)
        val scaleY = scaleY()
        fun x(tile: Double) = ((tile - centre.x) * scaleX + width / 2.0).toFloat()
        fun y(tile: Double) = ((tile - centre.y) * scaleY + height / 2.0).toFloat()
        front?.let {
            shown.set(x(it.area.left), y(it.area.top), x(it.area.right), y(it.area.bottom))
            canvas.drawBitmap(it.bitmap, null, shown, bitmapPaint)
        }
        if (metresPerDp <= LAST_WITH_TURNS) for (turn in turns) {
            val p = Tiles.project(turn.place.lat, turn.place.lon)
            drawTurn(canvas, turn, x(p.x), y(p.y))
        }
        location?.let {
            val p = Tiles.project(it.latitude, it.longitude)
            drawPosition(canvas, it, x(p.x), y(p.y))
        }
        drawScale(canvas)
    }

    /** An arrow in walking direction, or a dot while standing still. The circle is the uncertainty. */
    private fun drawPosition(canvas: Canvas, location: Location, x: Float, y: Float) {
        val radius = (location.accuracy * density / metresPerDp).toFloat()
        if (location.hasAccuracy() && radius > 14 * density) {
            paint.style = Paint.Style.FILL
            paint.color = 0x3000A000
            canvas.drawCircle(x, y, radius, paint)
        }
        canvas.save()
        canvas.translate(x, y)
        if (location.hasBearing()) canvas.rotate(location.bearing)
        for ((style, color) in listOf(Paint.Style.FILL to 0xFF00D000.toInt(), Paint.Style.STROKE to Color.BLACK)) {
            paint.style = style
            paint.color = color
            paint.strokeWidth = 1.5f * density
            if (location.hasBearing()) canvas.drawPath(arrow, paint) else canvas.drawCircle(0f, 0f, 7 * density, paint)
        }
        canvas.restore()
    }

    /** A white disc with an arrow in the direction in which the route goes on. */
    private fun drawTurn(canvas: Canvas, turn: Turns.Turn, x: Float, y: Float) {
        if (x < 0 || y < 0 || x > width || y > height) return
        canvas.save()
        canvas.translate(x, y)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawCircle(0f, 0f, 10 * density, paint)
        canvas.rotate((turn.heading + turn.angle).toFloat())
        canvas.scale(0.6f, 0.6f)
        paint.color = ROUTE_COLOR
        canvas.drawPath(arrow, paint)
        canvas.restore()
    }

    private fun drawScale(canvas: Canvas) {
        val metres = SCALE_BARS.last { it <= 130 * metresPerDp || it == SCALE_BARS.first() }
        val length = (metres / metresPerDp * density).toFloat()
        val left = 16 * density
        val bottom = height - 16 * density
        val label = if (metres < 1000) "$metres m" else "${metres / 1000} km"
        paint.textSize = 13 * density
        for ((color, extra) in listOf(Color.WHITE to 3f, Color.BLACK to 0f)) { // white edge for readability
            paint.color = color
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (2 + extra) * density
            canvas.drawLine(left, bottom, left + length, bottom, paint)
            canvas.drawLine(left, bottom - 5 * density, left, bottom, paint)
            canvas.drawLine(left + length, bottom - 5 * density, left + length, bottom, paint)
            if (extra == 0f) paint.style = Paint.Style.FILL else paint.strokeWidth = extra * density
            canvas.drawText(label, left + 4 * density, bottom - 6 * density, paint)
        }
    }

    private companion object {
        const val TILE_METRES = 556.6
        const val MARGIN = 1.4
        const val MIN_METRES_PER_DP = 0.3
        const val MAX_METRES_PER_DP = 16.0
        const val LAST_DETAILED = 3.0
        const val LAST_WITH_TURNS = 5.0
        val ROUTE_COLOR = 0xFFFF00AA.toInt()
        val SCALE_BARS = listOf(20, 50, 100, 200, 500, 1000)
    }
}
