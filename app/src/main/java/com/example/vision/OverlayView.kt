package com.example.vision

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/** 在相機畫面上畫出框和中文標籤。 */
class OverlayView(context: Context, attrs: AttributeSet?) : View(context, attrs) {

    private var detections: List<Detection> = emptyList()
    private var frameW = 1
    private var frameH = 1

    private val density = resources.displayMetrics.density
    private val boxPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        isAntiAlias = true
    }
    private val bgPaint = Paint().apply { style = Paint.Style.FILL }
    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 16f * density
        isAntiAlias = true
        isFakeBoldText = true
    }
    private val rect = RectF()

    fun setResults(dets: List<Detection>, frameWidth: Int, frameHeight: Int) {
        detections = dets
        frameW = frameWidth
        frameH = frameHeight
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // PreviewView 預設 FILL_CENTER：等比例放大填滿，超出的部分裁掉
        val scale = max(width / frameW.toFloat(), height / frameH.toFloat())
        val offX = (width - frameW * scale) / 2f
        val offY = (height - frameH * scale) / 2f

        for (d in detections) {
            val color = Labels.color(d.cls)
            rect.set(
                d.left * frameW * scale + offX,
                d.top * frameH * scale + offY,
                d.right * frameW * scale + offX,
                d.bottom * frameH * scale + offY,
            )
            boxPaint.color = color
            canvas.drawRect(rect, boxPaint)

            val label = "${Labels.NAMES[d.cls]} ${(d.score * 100).toInt()}%"
            val tw = textPaint.measureText(label)
            val th = textPaint.textSize
            val pad = 4f * density
            val top = if (rect.top - th - 2 * pad >= 0) rect.top - th - 2 * pad else rect.top
            bgPaint.color = color
            canvas.drawRect(rect.left, top, rect.left + tw + 2 * pad, top + th + 2 * pad, bgPaint)
            canvas.drawText(label, rect.left + pad, top + pad + th * 0.85f, textPaint)
        }
    }
}
