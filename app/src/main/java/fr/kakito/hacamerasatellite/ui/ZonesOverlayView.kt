package fr.kakito.hacamerasatellite.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import fr.kakito.hacamerasatellite.motion.NormalizedZone

/**
 * Draws motion zones over the setup preview image and lets the user draw a
 * new zone by dragging. Coordinates are normalized 0..1 so they survive
 * preview resizing and match the detector's zones exactly.
 *
 * Zone drawing is a setup-time activity: when the service is running, the
 * "preview" is its latest JPEG frame (no second camera session — the
 * service owns the camera). See README.
 */
class ZonesOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var zones: List<NormalizedZone> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    /** Invoked (normalized) when the user finishes drawing a valid rect. */
    var onZoneDrawn: ((NormalizedZone) -> Unit)? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 255, 0, 0)
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.RED
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val draftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }

    private var startNx = 0f
    private var startNy = 0f
    private var currentNx = 0f
    private var currentNy = 0f
    private var dragging = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        for (z in zones) {
            val rect = RectF(z.left * w, z.top * h, z.right * w, z.bottom * h)
            canvas.drawRect(rect, fillPaint)
            canvas.drawRect(rect, strokePaint)
        }
        if (dragging) {
            val l = minOf(startNx, currentNx) * w
            val t = minOf(startNy, currentNy) * h
            val r = maxOf(startNx, currentNx) * w
            val b = maxOf(startNy, currentNy) * h
            canvas.drawRect(RectF(l, t, r, b), draftPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return false
        val nx = (event.x / w).coerceIn(0f, 1f)
        val ny = (event.y / h).coerceIn(0f, 1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startNx = nx; startNy = ny
                currentNx = nx; currentNy = ny
                dragging = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    currentNx = nx; currentNy = ny
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    val zone = normalizedZone(startNx, startNy, nx, ny)
                    invalidate()
                    if (zone != null) onZoneDrawn?.invoke(zone)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun normalizedZone(x1: Float, y1: Float, x2: Float, y2: Float): NormalizedZone? {
        val left = minOf(x1, x2)
        val top = minOf(y1, y2)
        val right = maxOf(x1, x2)
        val bottom = maxOf(y1, y2)
        // Ignore accidental taps / slivers.
        if (right - left < MIN_ZONE_FRACTION || bottom - top < MIN_ZONE_FRACTION) return null
        return try {
            NormalizedZone(left, top, right, bottom)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val MIN_ZONE_FRACTION = 0.02f
    }
}
