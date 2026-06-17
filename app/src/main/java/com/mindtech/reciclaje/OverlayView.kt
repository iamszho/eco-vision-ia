package com.mindtech.reciclaje

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Vista transparente que se superpone al PreviewView y dibuja las cajas de
 * detección de la respuesta MÁS RECIENTE. Cada [setDetections] reemplaza por
 * completo las cajas anteriores (no se acumulan).
 *
 * Las cajas llegan en píxeles de la imagen analizada (sourceWidth/Height) y se
 * mapean a la vista con la misma lógica fitCenter que usa el PreviewView, de
 * modo que caen sobre el objeto del preview en vivo.
 */
class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Caja en coordenadas de la imagen original (píxeles del frame analizado). */
    data class Box(val rect: RectF, val label: String)

    private var boxes: List<Box> = emptyList()
    private var sourceWidth = 0
    private var sourceHeight = 0

    private val density = resources.displayMetrics.density

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E676")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val labelBgPaint = Paint().apply {
        color = Color.parseColor("#CC00C853")
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * resources.displayMetrics.scaledDensity
        typeface = Typeface.DEFAULT_BOLD
    }

    /** Reemplaza las cajas dibujadas por las de la respuesta más reciente. */
    fun setDetections(newBoxes: List<Box>, srcWidth: Int, srcHeight: Int) {
        boxes = newBoxes
        sourceWidth = srcWidth
        sourceHeight = srcHeight
        invalidate()
    }

    /** Borra todas las cajas (p. ej. al perder conexión). */
    fun clear() {
        boxes = emptyList()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (sourceWidth <= 0 || sourceHeight <= 0 || boxes.isEmpty()) return

        // Mapeo fitCenter: misma escala en X e Y + centrado (letterbox).
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        val scale = min(viewW / sourceWidth, viewH / sourceHeight)
        val offsetX = (viewW - sourceWidth * scale) / 2f
        val offsetY = (viewH - sourceHeight * scale) / 2f

        val pad = textPaint.textSize * 0.25f

        for (b in boxes) {
            val left = b.rect.left * scale + offsetX
            val top = b.rect.top * scale + offsetY
            val right = b.rect.right * scale + offsetX
            val bottom = b.rect.bottom * scale + offsetY

            canvas.drawRect(left, top, right, bottom, boxPaint)

            val labelHeight = textPaint.textSize + pad * 2
            val labelWidth = textPaint.measureText(b.label) + pad * 2
            val labelTop = max(0f, top - labelHeight)

            canvas.drawRect(left, labelTop, left + labelWidth, labelTop + labelHeight, labelBgPaint)
            canvas.drawText(b.label, left + pad, labelTop + textPaint.textSize + pad * 0.5f, textPaint)
        }
    }
}
