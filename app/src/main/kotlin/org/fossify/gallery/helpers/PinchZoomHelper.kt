package org.fossify.gallery.helpers

import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.recyclerview.widget.RecyclerView
import org.fossify.commons.views.MyRecyclerView

/**
 * fork: pinch to change the grid column count.
 *
 * Replaces the commons detector, which needed a 40 % pinch to zoom in, allowed one step per gesture and
 * ignored any pinch started within 1 s after the previous touch ended (e.g. right after scrolling).
 * Here every ~22 % of span change is one step, steps can repeat within one gesture, and a two-finger touch
 * stops the list from scrolling while pinching.
 */
class PinchZoomHelper private constructor(
    recyclerView: RecyclerView,
    private val listener: () -> MyRecyclerView.MyZoomListener?
) : RecyclerView.OnItemTouchListener {
    companion object {
        private const val STEP_IN = 1.22f
        private const val STEP_OUT = 1f / 1.22f

        fun attach(recyclerView: RecyclerView, listener: () -> MyRecyclerView.MyZoomListener?) {
            recyclerView.addOnItemTouchListener(PinchZoomHelper(recyclerView, listener))
        }
    }

    private var baseSpan = 0f
    private val detector = ScaleGestureDetector(recyclerView.context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            baseSpan = detector.currentSpan
            return listener() != null
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (baseSpan <= 0f) {
                baseSpan = detector.currentSpan
                return false
            }

            val ratio = detector.currentSpan / baseSpan
            val zoomListener = listener() ?: return false
            if (ratio >= STEP_IN) {
                zoomListener.zoomIn()
                baseSpan = detector.currentSpan
            } else if (ratio <= STEP_OUT) {
                zoomListener.zoomOut()
                baseSpan = detector.currentSpan
            }
            return false
        }
    }).apply {
        isQuickScaleEnabled = false
    }

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        if (listener() == null) {
            return false
        }

        detector.onTouchEvent(e)
        // take over as soon as a second finger lands, so the list doesn't scroll while pinching
        return e.pointerCount >= 2
    }

    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        detector.onTouchEvent(e)
    }

    override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
}
