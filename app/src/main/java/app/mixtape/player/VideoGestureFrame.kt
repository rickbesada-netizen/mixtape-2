package app.mixtape.player

import android.annotation.SuppressLint
import android.content.Context
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Wraps the video like YouTube's player:
 *  - grab the video and drag it down: it follows your finger and shrinks ([onDrag] / [onDragEnd]);
 *  - pinch out to zoom the video to fill the screen, pinch in to see the whole picture;
 *  - double-tap the left or right side to skip 10 seconds; tap to show / hide the controls;
 *  - in full screen: slide up and down on the left side for brightness, on the right side for
 *    volume, and swipe up in the middle to see more videos ([onSwipeUp]).
 */
@SuppressLint("ViewConstructor")
class VideoGestureFrame(
    context: Context,
    private val onZoom: (fill: Boolean) -> Unit,
    private val onDoubleTapSide: (forward: Boolean) -> Unit,
    private val onSingleTap: () -> Unit = {},
    /** How far (in pixels) the finger has dragged the video down so far. */
    private val onDrag: (dyPx: Float) -> Unit = {},
    /** Finger lifted after a drag: total distance and downward speed (pixels / second). */
    private val onDragEnd: (dyPx: Float, velocityY: Float) -> Unit = { _, _ -> },
    /** Whether the video is in full screen right now (side swipes and swipe up only work there). */
    private val isFullscreen: () -> Boolean = { false },
    /** Finger moved up (+) or down (-) on the left (brightness) or right (volume) side, as a share of the height. */
    private val onSideSlide: (right: Boolean, delta: Float) -> Unit = { _, _ -> },
    /** The side slide ended. */
    private val onSideSlideEnd: () -> Unit = {},
    /** Swiped up in the middle (full screen): show more videos. */
    private val onSwipeUp: () -> Unit = {},
) : FrameLayout(context) {

    /** What the current one-finger slide is doing. */
    private enum class Slide { NONE, DOWN, UP, BRIGHTNESS, VOLUME }
    private var slide = Slide.NONE
    private var downFractionX = 0.5f
    private var lastY = 0f

    private var scaleTotal = 1f
    /** Set once a second finger lands: the rest of that touch belongs to the pinch. */
    private var pinching = false
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var dragStartY = 0f
    private var velocity: VelocityTracker? = null
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaleTotal = 1f
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scaleTotal *= detector.scaleFactor
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            when {
                scaleTotal > 1.08f -> onZoom(true)
                scaleTotal < 0.92f -> onZoom(false)
            }
        }
    })

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onSingleTap()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val x = e.x / width.coerceAtLeast(1)
            when {
                x < 0.4f -> onDoubleTapSide(false)
                x > 0.6f -> onDoubleTapSide(true)
            }
            return true
        }
    })

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scale.onTouchEvent(ev)

        // Screen coordinates: the video itself moves and shrinks while being dragged.
        val raw = MotionEvent.obtain(ev).apply { setLocation(ev.rawX, ev.rawY) }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                downFractionX = ev.x / width.coerceAtLeast(1)
                slide = Slide.NONE
                dragging = false
                velocity?.recycle()
                velocity = VelocityTracker.obtain()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!pinching) {
                    pinching = true
                    if (dragging) {
                        dragging = false
                        if (slide == Slide.DOWN) onDragEnd(0f, 0f)
                        if (slide == Slide.BRIGHTNESS || slide == Slide.VOLUME) onSideSlideEnd()
                        slide = Slide.NONE
                    }
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    taps.onTouchEvent(cancel)
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
            }
            MotionEvent.ACTION_MOVE -> if (!pinching) {
                val dy = ev.rawY - downY
                val dx = ev.rawX - downX
                if (!dragging && abs(dy) > slop * 1.5f && abs(dy) > abs(dx) * 1.3f) {
                    // It's a slide, not a tap: decide what kind, and stop the tap detector seeing it.
                    val full = isFullscreen()
                    slide = when {
                        full && downFractionX < 0.35f -> Slide.BRIGHTNESS
                        full && downFractionX > 0.65f -> Slide.VOLUME
                        dy > 0 -> Slide.DOWN
                        full -> Slide.UP
                        else -> Slide.NONE
                    }
                    if (slide != Slide.NONE) {
                        dragging = true
                        dragStartY = ev.rawY
                        lastY = ev.rawY
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        taps.onTouchEvent(cancel)
                        cancel.recycle()
                    }
                }
                if (dragging) when (slide) {
                    Slide.DOWN -> onDrag((ev.rawY - dragStartY).coerceAtLeast(0f))
                    Slide.BRIGHTNESS, Slide.VOLUME -> {
                        val delta = (lastY - ev.rawY) / height.coerceAtLeast(1)
                        lastY = ev.rawY
                        onSideSlide(slide == Slide.VOLUME, delta)
                    }
                    else -> Unit
                }
            }
        }
        velocity?.addMovement(raw)
        raw.recycle()

        if (!pinching && !dragging) taps.onTouchEvent(ev)

        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (dragging) {
                velocity?.computeCurrentVelocity(1000)
                val vy = velocity?.yVelocity ?: 0f
                when (slide) {
                    Slide.DOWN -> onDragEnd((ev.rawY - dragStartY).coerceAtLeast(0f), vy)
                    Slide.UP -> {
                        val up = dragStartY - ev.rawY
                        if (ev.actionMasked == MotionEvent.ACTION_UP && (up > 60 * resources.displayMetrics.density || vy < -1200f)) onSwipeUp()
                    }
                    Slide.BRIGHTNESS, Slide.VOLUME -> onSideSlideEnd()
                    Slide.NONE -> Unit
                }
            }
            slide = Slide.NONE
            dragging = false
            pinching = false
            velocity?.recycle()
            velocity = null
            return true
        }
        if (pinching) return true
        super.dispatchTouchEvent(ev)
        // Always keep the touch, so taps and drags are seen even where nothing else wants them.
        return true
    }
}
