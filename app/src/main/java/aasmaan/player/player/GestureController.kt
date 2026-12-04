package aasmaan.player.player

import android.annotation.SuppressLint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlin.math.abs
import kotlin.math.max

/**
 * MX-style gestures over the video.
 *
 *  - tap: controls; double-tap left/right third: seek by the step, centre: play/pause
 *  - horizontal drag: scrub, committed on release
 *  - vertical drag: brightness (left half) / volume, then boost past 100% (right half)
 *  - long press: 2x while held
 *  - pinch: continuous zoom 1x..6x with a snap to "fill"
 *  - TWO fingers dragged together pan a zoomed picture
 *
 * ONE FINGER MEANS THE SAME THING ZOOMED OR NOT. Panning used to take over
 * every one-finger drag while zoomed, which killed seek, brightness and volume
 * until the zoom was reset. And once a second finger has touched, the rest of
 * that touch belongs to zoom/pan: lifting one finger first must not turn the
 * other into a seek or a volume swipe.
 *
 * EDGES ARE LEFT ALONE: a touch starting within [edgePx] of the left or right
 * edge is not ours, so the OS back gesture keeps working over the video.
 *
 * ZOOM SCALES THE SURFACE'S FRAME, NEVER AN ANCESTOR OF IT. The frame holding
 * the SurfaceView is scaled and translated; SurfaceFlinger repositions and
 * crops the hardware layer, so the picture stays a hardware overlay with the
 * same colours zoomed in as at rest. Reset writes exactly 1/0, not "close to".
 */
@UnstableApi
@SuppressLint("ClickableViewAccessibility")
class GestureController(
    private val touch: View,
    private val playerView: PlayerView,
    private val cb: Callbacks,
) {
    interface Callbacks {
        val locked: Boolean
        fun onTap()
        fun onDoubleTap(zone: Int) // -1 left, 0 centre, 1 right
        fun onSeekPreview(deltaSec: Double)
        fun onSeekCommit(deltaSec: Double)
        fun onBrightness(delta: Float)
        fun onVolume(delta: Float)
        fun onVerticalEnd()
        fun onLongPress(down: Boolean)
        fun onZoom(scale: Float, fill: Boolean)
        fun seekSpanSec(): Double
        val brightnessEnabled: Boolean
        val volumeEnabled: Boolean
        val seekEnabled: Boolean
    }

    private val density = touch.resources.displayMetrics.density
    private val edgePx = 28 * density

    private enum class Mode { NONE, SEEK, BRIGHT, VOL, IGNORE }
    private var mode = Mode.NONE
    private var seekDelta = 0.0
    private var longPressing = false
    private var scaling = false
    private var multiTouch = false
    private var lastCentreX = 0f
    private var lastCentreY = 0f

    var scale = 1f; private set
    private var fill = false
    private var tx = 0f
    private var ty = 0f
    var enabled = true

    private val frame: AspectRatioFrameLayout?
        get() = playerView.videoSurfaceView?.parent as? AspectRatioFrameLayout

    private val scaleDetector = ScaleGestureDetector(touch.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            if (cb.locked || !enabled) return false
            scaling = true
            mode = Mode.IGNORE
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val fillScale = fillScale()
            val maxScale = max(6f, fillScale)
            var s = (scale * d.scaleFactor).coerceIn(1f, maxScale)
            // Snap to "fill the screen" when close; only when filling actually crops.
            fill = fillScale > 1.04f && abs(s - fillScale) < 0.04f * fillScale
            if (fill) s = fillScale
            // Keep the point under the fingers still while scaling.
            val ratio = s / scale
            val cx = d.focusX - touch.width / 2f
            val cy = d.focusY - touch.height / 2f
            tx = (tx - cx) * ratio + cx
            ty = (ty - cy) * ratio + cy
            scale = s
            apply()
            cb.onZoom(scale, fill)
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            if (scale < 1.02f) reset()
        }
    })

    private val detector = GestureDetector(touch.context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            cb.onTap()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (cb.locked || !enabled) return false
            val third = touch.width / 3f
            cb.onDoubleTap(
                when {
                    e.x < third -> -1
                    e.x > touch.width - third -> 1
                    else -> 0
                },
            )
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (cb.locked || !enabled || scaling || multiTouch || mode != Mode.NONE) return
            longPressing = true
            cb.onLongPress(true)
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (cb.locked || !enabled || scaling || multiTouch || e2.pointerCount > 1 || longPressing) return false
            val start = e1 ?: return false
            if (mode == Mode.NONE) {
                val totalX = e2.x - start.x
                val totalY = e2.y - start.y
                mode = when {
                    abs(totalX) > abs(totalY) -> if (cb.seekEnabled) Mode.SEEK else Mode.IGNORE
                    start.x < touch.width / 2f -> if (cb.brightnessEnabled) Mode.BRIGHT else Mode.IGNORE
                    else -> if (cb.volumeEnabled) Mode.VOL else Mode.IGNORE
                }
            }
            when (mode) {
                Mode.SEEK -> {
                    seekDelta = (e2.x - start.x) / touch.width * cb.seekSpanSec()
                    cb.onSeekPreview(seekDelta)
                }
                Mode.BRIGHT -> cb.onBrightness(dy / (touch.height * 0.66f))
                Mode.VOL -> cb.onVolume(dy / (touch.height * 0.66f))
                else -> Unit
            }
            return true
        }
    })

    /** A second finger arrived: end whatever the first one had started, without acting on it. */
    private fun beginMultiTouch() {
        if (multiTouch) return
        multiTouch = true
        when (mode) {
            Mode.SEEK -> cb.onSeekCommit(0.0) // a zero seek only clears the preview
            Mode.BRIGHT, Mode.VOL -> cb.onVerticalEnd()
            else -> Unit
        }
        if (longPressing) {
            longPressing = false
            cb.onLongPress(false)
        }
        mode = Mode.IGNORE
        seekDelta = 0.0
    }

    /**
     * Move a zoomed picture with the midpoint of the fingers. Tracked here, not
     * from the scale detector, which only starts once the SPREAD changes: two
     * fingers dragged in parallel never would.
     */
    private fun twoFingerPan(ev: MotionEvent) {
        if (ev.pointerCount < 2) return
        // On the lifting event the leaving finger is still listed: leave it out.
        val leaving = if (ev.actionMasked == MotionEvent.ACTION_POINTER_UP) ev.actionIndex else -1
        var x = 0f
        var y = 0f
        var n = 0
        for (i in 0 until ev.pointerCount) {
            if (i == leaving) continue
            x += ev.getX(i)
            y += ev.getY(i)
            n++
        }
        x /= n
        y /= n
        // The midpoint jumps when the set of fingers changes; only moves pan.
        if (ev.actionMasked == MotionEvent.ACTION_MOVE && scale > 1f) {
            tx += x - lastCentreX
            ty += y - lastCentreY
            apply()
        }
        lastCentreX = x
        lastCentreY = y
    }

    init {
        // Double-tap-and-drag zoom would fight double-tap seeking.
        scaleDetector.isQuickScaleEnabled = false
        touch.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                mode = if (ev.x < edgePx || ev.x > touch.width - edgePx) Mode.IGNORE else Mode.NONE
                seekDelta = 0.0
                scaling = false
                multiTouch = false
                if (mode == Mode.IGNORE) return@setOnTouchListener false
            }
            if (cb.locked) {
                if (ev.actionMasked == MotionEvent.ACTION_UP) cb.onTap()
                return@setOnTouchListener true
            }
            if (enabled && ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) beginMultiTouch()
            scaleDetector.onTouchEvent(ev)
            detector.onTouchEvent(ev)
            if (enabled && multiTouch) twoFingerPan(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                when (mode) {
                    Mode.SEEK -> cb.onSeekCommit(seekDelta)
                    Mode.BRIGHT, Mode.VOL -> cb.onVerticalEnd()
                    else -> Unit
                }
                if (longPressing) {
                    longPressing = false
                    cb.onLongPress(false)
                }
                mode = Mode.NONE
                scaling = false
            }
            true
        }
    }

    /** Scale at which the fitted video exactly fills the view (cropping the overflowing axis). */
    fun fillScale(): Float {
        val p = playerView.player ?: return 0f
        val vw = playerView.width.toFloat()
        val vh = playerView.height.toFloat()
        val vs = p.videoSize
        if (vw <= 0 || vh <= 0 || vs.width == 0 || vs.height == 0) return 0f
        val videoAspect = vs.width * vs.pixelWidthHeightRatio / vs.height
        val viewAspect = vw / vh
        return max(videoAspect / viewAspect, viewAspect / videoAspect)
    }

    private fun apply() {
        val f = frame ?: return
        // Pan limits: the picture's edge may not come inside the screen's edge.
        val contentW = f.width * scale
        val contentH = f.height * scale
        val maxX = max(0f, (contentW - touch.width) / 2f)
        val maxY = max(0f, (contentH - touch.height) / 2f)
        tx = tx.coerceIn(-maxX, maxX)
        ty = ty.coerceIn(-maxY, maxY)
        f.scaleX = scale
        f.scaleY = scale
        f.translationX = tx
        f.translationY = ty
    }

    fun reset() {
        scale = 1f
        fill = false
        tx = 0f
        ty = 0f
        frame?.apply {
            scaleX = 1f
            scaleY = 1f
            translationX = 0f
            translationY = 0f
        }
        cb.onZoom(1f, false)
    }

    /** Re-clamp after rotation or a video size change. */
    fun relayout() {
        if (fill) {
            val s = fillScale()
            if (s > 0) scale = s
        }
        if (scale > 1f) apply() else reset()
    }
}
