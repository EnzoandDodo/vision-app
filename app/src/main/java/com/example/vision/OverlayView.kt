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

    private var objects: List<TrackedObject> = emptyList()
    private var faces: List<FaceLabel> = emptyList()
    private var petNames: Map<Int, String> = emptyMap()
    private var distances: Map<Int, Float> = emptyMap()
    private var frameW = 1
    private var frameH = 1

    /** 前鏡頭的預覽是鏡像的，框也要左右翻轉。 */
    var mirror = false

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

    fun setResults(
        objs: List<TrackedObject>, faceLabels: List<FaceLabel>, pets: Map<Int, String>,
        frameWidth: Int, frameHeight: Int, dist: Map<Int, Float> = emptyMap(),
    ) {
        distances = dist
        objects = objs
        faces = faceLabels
        petNames = pets
        frameW = frameWidth
        frameH = frameHeight
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (d in objects) {
            val label = petNames[d.id]?.let { "${Labels.name(d.cls)}：$it" }
                ?: "${Labels.name(d.cls)} ${(d.score * 100).toInt()}%"
            drawBox(canvas, d.left, d.top, d.right, d.bottom, Labels.color(d.cls),
                distances[d.id]?.let { "$label · %.1f m".format(it) } ?: label)
        }
        for (f in faces) {
            val (color, text) = when (f.state) {
                FaceLabel.State.KNOWN ->
                    Color.rgb(48, 209, 88) to "${f.name} ${(f.similarity * 100).toInt()}%"
                FaceLabel.State.STRANGER -> Color.rgb(255, 69, 58) to "陌生人"
                FaceLabel.State.PENDING -> Color.rgb(142, 142, 147) to "辨識中…"
                FaceLabel.State.ENROLLING -> Color.rgb(10, 132, 255) to "登記中"
            }
            drawBox(canvas, f.left, f.top, f.right, f.bottom, color, text)
        }
    }

    /** 座標 0..1（轉正後畫面）→ 螢幕。PreviewView 預設 FILL_CENTER：等比例放大填滿、裁掉多的。 */
    private fun drawBox(
        canvas: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int, label: String,
    ) {
        val scale = max(width / frameW.toFloat(), height / frameH.toFloat())
        val offX = (width - frameW * scale) / 2f
        val offY = (height - frameH * scale) / 2f
        val left = if (mirror) 1f - r else l
        val right = if (mirror) 1f - l else r
        rect.set(
            left * frameW * scale + offX,
            t * frameH * scale + offY,
            right * frameW * scale + offX,
            b * frameH * scale + offY,
        )
        boxPaint.color = color
        canvas.drawRect(rect, boxPaint)

        val tw = textPaint.measureText(label)
        val th = textPaint.textSize
        val pad = 4f * density
        val top = if (rect.top - th - 2 * pad >= 0) rect.top - th - 2 * pad else rect.top
        bgPaint.color = color
        canvas.drawRect(rect.left, top, rect.left + tw + 2 * pad, top + th + 2 * pad, bgPaint)
        canvas.drawText(label, rect.left + pad, top + pad + th * 0.85f, textPaint)
    }
}
