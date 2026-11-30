package personal.accessibility

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import kav.kavapp.api.Kav
import kav.kavapp.api.KavExtension
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

// One-handed map zoom (Kav issue #152): a tap, then a second touch that slides up or down, zooms the map in or out
// about the touch, like Moovit and Google Maps.
//
// Kav's maps take their own gestures (they are Compose's, not MapLibre's), and the API has no map camera. So this
// is a view over the whole screen (the part screen.overlay) that takes a touch only when it starts over a map, hands
// every event on to Kav untouched, and watches for the second touch of a double tap. Until that touch moves it is held
// back. If it lifts or goes sideways it is handed to Kav as it was. If it slides up or down, Kav gets, instead, a
// pinch made of two synthetic fingers around the touch, spread or closed as the finger slides.
class Accessibility : KavExtension {
    override fun start(kav: Kav) {
        kav.part("screen.overlay", "after") { context, _ -> DragZoom(context, kav) }
        kav.log("Accessibility started, API ${kav.apiVersion()}")
    }
}

private class DragZoom(context: Context, private val kav: Kav) : View(context) {
    private enum class Mode { IDLE, FORWARD, HOLD, ZOOM, IGNORE }

    private val cfg = ViewConfiguration.get(context)
    private val density = context.resources.displayMetrics.density
    private val slop = cfg.scaledTouchSlop.toFloat()
    private val doubleSlop = cfg.scaledDoubleTapSlop.toFloat()
    private val doubleTimeout = ViewConfiguration.getDoubleTapTimeout().toLong()
    private val tapTimeout = 300L

    private var mode = Mode.IDLE
    private var target: View? = null
    private var held: MotionEvent? = null
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var moved = false
    private var multi = false
    private var tapUpAt = -1L
    private var tapX = 0f
    private var tapY = 0f

    // The zoom as it is made.
    private var focusX = 0f
    private var focusY = 0f
    private var horizontal = true
    private var gap = 0f
    private var minGap = 0f
    private var maxGap = 0f
    private var lastY = 0f
    private var synthDown = 0L
    private var pxPerLevel = 110f * density
    private var zoomInUp = true

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        return try { handle(ev) } catch (e: Throwable) {
            kav.log("touch failed: $e")
            val was = mode
            mode = Mode.IDLE
            recycleHeld()
            // Whatever was in flight, Kav is told it ended.
            if (was == Mode.FORWARD || was == Mode.HOLD) send(MotionEvent.obtain(ev).also { it.action = MotionEvent.ACTION_CANCEL })
            false
        }
    }

    private fun handle(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = Mode.IDLE
                recycleHeld()
                val s = runCatching { JSONObject(kav.settings()) }.getOrDefault(JSONObject())
                if (!s.optBoolean("enabled", true)) return false
                pxPerLevel = s.optDouble("speed", 110.0).toFloat().coerceIn(40f, 300f) * density
                zoomInUp = s.optString("direction", "up") != "down"
                val content = parent?.parent as? ViewGroup ?: return false
                val layer = parent as? View
                val below = (0 until content.childCount).map { content.getChildAt(it) }.lastOrNull { it !== layer && it.width > 0 } ?: return false
                if (!overMap(below, ev.rawX.toInt(), ev.rawY.toInt())) return false
                target = below
                downX = ev.x; downY = ev.y; downTime = ev.eventTime
                moved = false; multi = false
                val second = tapUpAt >= 0 && ev.eventTime - tapUpAt <= doubleTimeout &&
                    abs(ev.x - tapX) <= doubleSlop && abs(ev.y - tapY) <= doubleSlop
                tapUpAt = -1
                if (second) {
                    held = MotionEvent.obtain(ev)
                    mode = Mode.HOLD
                } else {
                    send(ev)
                    mode = Mode.FORWARD
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                when (mode) {
                    Mode.HOLD -> {}
                    Mode.ZOOM -> endZoom(ev, cancel = true)
                    Mode.FORWARD -> send(ev)
                    else -> {}
                }
                mode = Mode.IDLE; recycleHeld(); tapUpAt = -1
                return true
            }
        }
        when (mode) {
            Mode.FORWARD -> {
                if (ev.pointerCount > 1) multi = true
                if (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop) moved = true
                send(ev)
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    if (!multi && !moved && ev.eventTime - downTime <= tapTimeout) {
                        tapUpAt = ev.eventTime; tapX = ev.x; tapY = ev.y
                    }
                    mode = Mode.IDLE
                }
                return true
            }
            Mode.HOLD -> {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        if (abs(dx) <= slop && abs(dy) <= slop) return true
                        if (abs(dy) > 1.2f * abs(dx)) {
                            startZoom(ev, dy)
                        } else {
                            replayHeld()
                            send(ev)
                            mode = Mode.FORWARD
                            moved = true
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        replayHeld()
                        send(ev)
                        mode = Mode.IDLE
                    }
                    else -> {
                        // A second finger: an ordinary touch, as Kav would have had it.
                        replayHeld()
                        send(ev)
                        mode = Mode.FORWARD
                        multi = true
                    }
                }
                return true
            }
            Mode.ZOOM -> {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> moveZoom(ev)
                    MotionEvent.ACTION_UP -> { endZoom(ev, cancel = false); mode = Mode.IDLE }
                    else -> {}
                }
                return true
            }
            else -> return false
        }
    }

    // Kav's own view of the screen, the map's surface under the touch: a surface (or a MapLibre view, for a map that
    // draws on a texture) that shows, over the point.
    private fun overMap(v: View, x: Int, y: Int): Boolean {
        if (!v.isShown || v.alpha < 0.01f) return false
        if (v is SurfaceView || v is TextureView || v.javaClass.name.contains("maplibre", ignoreCase = true)) {
            val r = Rect()
            if (v.width > 0 && v.height > 0 && v.getGlobalVisibleRect(r) && r.contains(x, y)) return true
        }
        if (v is ViewGroup) for (i in v.childCount - 1 downTo 0) if (overMap(v.getChildAt(i), x, y)) return true
        return false
    }

    // The overlay's own coordinates to the view below it, and the event to it.
    private fun send(ev: MotionEvent) {
        val t = target ?: return
        val me = IntArray(2); getLocationInWindow(me)
        val to = IntArray(2); t.getLocationInWindow(to)
        val copy = MotionEvent.obtain(ev)
        copy.offsetLocation((me[0] - to[0]).toFloat(), (me[1] - to[1]).toFloat())
        try { t.dispatchTouchEvent(copy) } finally { copy.recycle() }
    }

    private fun replayHeld() { held?.let { send(it); it.recycle() }; held = null }
    private fun recycleHeld() { held?.recycle(); held = null }

    // The pinch: two fingers, a gap apart, on a line through the touch (the way with more room on the screen), put down
    // together and moved apart or together as the finger slides. Starting at the smallest gap for a slide towards zooming
    // in, and at the largest for one towards zooming out, so there is room to go on.
    private fun startZoom(ev: MotionEvent, dy: Float) {
        recycleHeld()
        val w = width.toFloat(); val h = height.toFloat()
        focusX = downX; focusY = downY
        val roomX = min(focusX, w - focusX)
        val roomY = min(focusY, h - focusY)
        horizontal = roomX >= roomY
        val room = max(roomX, roomY) - 4f * density
        minGap = 48f * density
        maxGap = max(minGap * 1.5f, 2f * room)
        val zoomingIn = (dy < 0) == zoomInUp
        gap = if (zoomingIn) minGap else maxGap
        lastY = downY
        synthDown = ev.eventTime
        mode = Mode.ZOOM
        sendPinch(ev.eventTime, MotionEvent.ACTION_DOWN, 1)
        sendPinch(ev.eventTime, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
        moveZoom(ev)
    }

    private fun moveZoom(ev: MotionEvent) {
        if (ev.pointerCount > 1) return
        val dy = ev.y - lastY
        lastY = ev.y
        val levels = (if (zoomInUp) -dy else dy) / pxPerLevel
        gap = (gap * 2.0.pow(levels.toDouble()).toFloat()).coerceIn(minGap, maxGap)
        sendPinch(ev.eventTime, MotionEvent.ACTION_MOVE, 2)
    }

    private fun endZoom(ev: MotionEvent, cancel: Boolean) {
        if (cancel) { sendPinch(ev.eventTime, MotionEvent.ACTION_CANCEL, 2); return }
        sendPinch(ev.eventTime, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2)
        sendPinch(ev.eventTime, MotionEvent.ACTION_UP, 1)
    }

    private fun sendPinch(time: Long, action: Int, count: Int) {
        val half = gap / 2f
        val props = Array(count) { i -> MotionEvent.PointerProperties().also { it.id = i; it.toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(count) { i ->
            val side = if (i == 0) -half else half
            MotionEvent.PointerCoords().also {
                it.x = if (horizontal) focusX + side else focusX
                it.y = if (horizontal) focusY else focusY + side
                it.pressure = 1f
                it.size = 1f
            }
        }
        val e = MotionEvent.obtain(synthDown, max(time, synthDown), action, count, props, coords, 0, 0, 1f, 1f, 0, 0,
            android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { send(e) } finally { e.recycle() }
    }
}
