package com.example.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 一張臉。座標是「轉正後畫面」的像素。
 * landmarks：右眼、左眼、鼻尖、右嘴角、左嘴角（x,y 交錯，共 10 個數）。
 */
class Face(
    val x: Float, val y: Float, val w: Float, val h: Float,
    val score: Float, val landmarks: FloatArray,
)

/**
 * YuNet 人臉偵測（OpenCV Model Zoo，MIT）。
 * 輸入 320x256 BGR 0..255；畫面等比例縮小後貼在左上角。
 * 解碼方式與 OpenCV FaceDetectorYN 相同（已在電腦上比對，誤差 ≤1 px）。
 */
class FaceDetector(context: Context) : Closeable {

    companion object {
        const val W = 320
        const val H = 256
        private const val SCORE_THRESHOLD = 0.6f
        private const val NMS_THRESHOLD = 0.3f
        private val STRIDES = intArrayOf(8, 16, 32)
    }

    private class Head(val stride: Int, val channels: Int, count: Int) {
        val buf: ByteBuffer = ByteBuffer.allocateDirect(4 * count * channels)
            .order(ByteOrder.nativeOrder())
        val arr = FloatArray(count * channels)
    }

    private val interpreter = Interpreter(
        loadModelAsset(context, "face_yunet_256x320.tflite"),
        Interpreter.Options().setNumThreads(2),
    )
    private val heads: List<Head>

    private val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val pixels = IntArray(W * H)
    private val inputArr = FloatArray(W * H * 3)
    private val inputBuf = ByteBuffer.allocateDirect(4 * W * H * 3).order(ByteOrder.nativeOrder())

    init {
        // 依輸出形狀辨認每個輸出：[1, 格數, 通道數]
        heads = (0 until interpreter.outputTensorCount).map { i ->
            val shape = interpreter.getOutputTensor(i).shape()
            val count = shape[1]
            val stride = STRIDES.firstOrNull { (W / it) * (H / it) == count }
                ?: error("YuNet 輸出形狀不對：${shape.contentToString()}")
            Head(stride, shape[2], count)
        }
    }

    fun detect(frame: Bitmap, rotationDegrees: Int): List<Face> {
        val rotated = rotationDegrees % 180 != 0
        val upW = if (rotated) frame.height else frame.width
        val upH = if (rotated) frame.width else frame.height
        val s = min(W.toFloat() / upW, H.toFloat() / upH)

        matrix.setUpright(frame.width, frame.height, rotationDegrees)
        matrix.postScale(s, s)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(frame, matrix, paint)
        bitmap.getPixels(pixels, 0, W, 0, 0, W, H)
        var j = 0
        for (p in pixels) {               // BGR，0..255
            inputArr[j++] = (p and 0xFF).toFloat()
            inputArr[j++] = ((p shr 8) and 0xFF).toFloat()
            inputArr[j++] = ((p shr 16) and 0xFF).toFloat()
        }
        inputBuf.rewind()
        inputBuf.asFloatBuffer().put(inputArr)
        inputBuf.rewind()

        val outputs = HashMap<Int, Any>()
        heads.forEachIndexed { i, h -> h.buf.rewind(); outputs[i] = h.buf }
        interpreter.runForMultipleInputsOutputs(arrayOf(inputBuf), outputs)
        for (h in heads) { h.buf.rewind(); h.buf.asFloatBuffer().get(h.arr) }

        val faces = ArrayList<Face>()
        for (stride in STRIDES) {
            val scoreHeads = heads.filter { it.stride == stride && it.channels == 1 }  // cls、obj
            val bbox = heads.first { it.stride == stride && it.channels == 4 }.arr
            val kps = heads.first { it.stride == stride && it.channels == 10 }.arr
            val a = scoreHeads[0].arr
            val b = scoreHeads[1].arr
            val cols = W / stride
            for (idx in a.indices) {
                val score = sqrt(a[idx].coerceIn(0f, 1f) * b[idx].coerceIn(0f, 1f))
                if (score < SCORE_THRESHOLD) continue
                val r = idx / cols
                val c = idx % cols
                val cx = (c + bbox[idx * 4]) * stride
                val cy = (r + bbox[idx * 4 + 1]) * stride
                val w = exp(bbox[idx * 4 + 2]) * stride
                val h = exp(bbox[idx * 4 + 3]) * stride
                val lm = FloatArray(10)
                for (n in 0 until 5) {
                    lm[2 * n] = (kps[idx * 10 + 2 * n] + c) * stride / s
                    lm[2 * n + 1] = (kps[idx * 10 + 2 * n + 1] + r) * stride / s
                }
                faces.add(Face((cx - w / 2) / s, (cy - h / 2) / s, w / s, h / s, score, lm))
            }
        }
        return nms(faces)
    }

    private fun nms(faces: MutableList<Face>): List<Face> {
        faces.sortByDescending { it.score }
        val keep = ArrayList<Face>()
        for (f in faces) if (keep.none { iou(it, f) > NMS_THRESHOLD }) keep.add(f)
        return keep
    }

    private fun iou(a: Face, b: Face): Float {
        val iw = max(0f, min(a.x + a.w, b.x + b.w) - max(a.x, b.x))
        val ih = max(0f, min(a.y + a.h, b.y + b.h) - max(a.y, b.y))
        val inter = iw * ih
        return inter / (a.w * a.h + b.w * b.h - inter)
    }

    override fun close() = interpreter.close()
}
