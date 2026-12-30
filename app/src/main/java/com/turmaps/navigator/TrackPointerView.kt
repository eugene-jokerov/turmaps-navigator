package com.turmaps.navigator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Указатель на треке: рисуется поверх карты в экранных координатах.
 *
 * Позиция указателя задаётся в координатах карты (относительно верхнего левого
 * угла вьюхи) через [setScreenPosition]. Долгое нажатие по указателю включает
 * режим перетаскивания; движение пальца/мыши сообщается через [onDrag] с
 * экранными координатами. При отпускании — [onDragEnd].
 */
class TrackPointerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Колбэки, которые устанавливает хозяин (Activity). */
    var onDragStart: (() -> Unit)? = null
    var onDrag: ((Float, Float) -> Unit)? = null
    var onDragEnd: (() -> Unit)? = null

    private var centerX = 0f
    private var centerY = 0f
    private var hasPosition = false
    private var visible = false

    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var dragStarted = false

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF3D00")
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }

    private val radius = dp(11f)
    private val touchSlop = dp(24f)

    /** Показать/скрыть указатель. */
    fun setPointerVisible(v: Boolean) {
        visible = v
        invalidate()
    }

    /** Действительная позиция указателя задана в экранных координатах. */
    fun setScreenPosition(x: Float, y: Float) {
        centerX = x
        centerY = y
        hasPosition = true
        invalidate()
    }

    fun clearPosition() {
        hasPosition = false
        invalidate()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!visible || !hasPosition) return
        canvas.drawCircle(centerX, centerY, radius, fillPaint)
        canvas.drawCircle(centerX, centerY, radius, strokePaint)
    }

    /**
     * Указатель лежит поверх карты на весь экран: если не попали в него,
     * возвращаем false, чтобы событие ушло карте (жесты/кнопки).
     * Раньше false возвращался только из [onTouchEvent], но ViewGroup
     * (FrameLayout) не доставлял событие в onTouchEvent, пока View не
     * сделан кликабельным, — поэтому решаем здесь, в dispatch.
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!visible || !hasPosition) return false
        if (!dragging && event.actionMasked == MotionEvent.ACTION_DOWN) {
            val dx = event.x - centerX
            val dy = event.y - centerY
            if (dx * dx + dy * dy > touchSlop * touchSlop) return false
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!visible || !hasPosition) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val dx = event.x - centerX
                val dy = event.y - centerY
                if (dx * dx + dy * dy <= touchSlop * touchSlop) {
                    downX = event.x
                    downY = event.y
                    dragStarted = false
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Второй палец (мультитач карты) — не перетаскивание указателя.
                if (dragging && !dragStarted) {
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    if (!dragStarted) {
                        val dx = event.x - downX
                        val dy = event.y - downY
                        if (dx * dx + dy * dy > touchSlop * touchSlop) {
                            dragStarted = true
                            onDragStart?.invoke()
                        }
                    }
                    if (dragStarted) {
                        centerX = event.x
                        centerY = event.y
                        invalidate()
                        onDrag?.invoke(event.x, event.y)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    if (dragStarted) {
                        dragStarted = false
                        onDragEnd?.invoke()
                    }
                    return true
                }
            }
        }
        return false
    }
}
