package com.turmaps.navigator

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import org.osmdroid.views.MapView
import kotlin.math.abs
import kotlin.math.sign

/**
 * MapView с масштабированием колесом мыши (и жестом прокрутки тачпада).
 * Зум идёт относительно точки под курсором.
 */
class WheelZoomMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : MapView(context, attrs) {

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val scroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (scroll != 0f) {
                zoomByWheel(scroll, event.x, event.y)
                return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun zoomByWheel(scroll: Float, x: Float, y: Float) {
        // Один щелчок колеса = один шаг зума; сильно дробные значения тачпада
        // копятся, пока не наберётся шаг, чтобы не зумить на каждый микро-тик.
        pendingWheel += scroll
        val steps = abs(pendingWheel).toInt()
        if (steps == 0) return
        val direction = sign(pendingWheel).toInt()
        pendingWheel -= direction * steps

        val current = zoomLevelDouble
        val target = (current + direction * ZOOM_STEP).coerceIn(minZoomLevel, maxZoomLevel)
        controller.zoomToFixing(target, x.toInt(), y.toInt(), ZOOM_ANIMATION_MS)
    }

    private var pendingWheel: Float = 0f

    private companion object {
        const val ZOOM_STEP = 1.0
        const val ZOOM_ANIMATION_MS = 150L
    }
}
