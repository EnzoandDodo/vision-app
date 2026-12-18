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
import kotlin.math.sqrt

/**
 * SFace 人臉特徵（OpenCV Model Zoo，Apache-2.0），輸出 128 維單位向量。
 * 先用 5 個特徵點把臉對齊到標準位置（112x112），和 OpenCV alignCrop 結果一致。
 */
class FaceEmbedder(context: Context) : Closeable {

    companion object {
        const val SIZE = 112
        const val DIM = 128
        /** ArcFace 標準 5 點位置（112x112） */
        private val TEMPLATE = floatArrayOf(
            38.2946f, 51.6963f, 73.5318f, 51.5014f, 56.0252f, 71.7366f,
            41.5493f, 92.3655f, 70.7299f, 92.2041f,
        )

        /** 最小平方相似轉換（旋轉＋等比縮放＋平移）：src 5 點 → 標準位置。 */
        fun similarity(src: FloatArray): Matrix {
            var psx = 0f; var psy = 0f; var qsx = 0f; var qsy = 0f
            for (i in 0 until 5) {
                psx += src[2 * i]; psy += src[2 * i + 1]
                qsx += TEMPLATE[2 * i]; qsy += TEMPLATE[2 * i + 1]
            }
            psx /= 5; psy /= 5; qsx /= 5; qsy /= 5
            var den = 0f; var na = 0f; var nb = 0f
            for (i in 0 until 5) {
                val px = src[2 * i] - psx; val py = src[2 * i + 1] - psy
                val qx = TEMPLATE[2 * i] - qsx; val qy = TEMPLATE[2 * i + 1] - qsy
                den += px * px + py * py
                na += px * qx + py * qy
                nb += px * qy - py * qx
            }
            val a = na / den
            val b = nb / den
            val tx = qsx - (a * psx - b * psy)
            val ty = qsy - (b * psx + a * psy)
            return Matrix().apply { setValues(floatArrayOf(a, -b, tx, b, a, ty, 0f, 0f, 1f)) }
        }
    }

    private val interpreter = Interpreter(
        loadModelAsset(context, "face_sface_int8.tflite"),
        Interpreter.Options().setNumThreads(2),
    )
    private val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val pixels = IntArray(SIZE * SIZE)
    private val inputArr = FloatArray(SIZE * SIZE * 3)
    private val inputBuf = ByteBuffer.allocateDirect(4 * SIZE * SIZE * 3).order(ByteOrder.nativeOrder())
    private val output = Array(1) { FloatArray(DIM) }

    /** 從原始相機畫面（高解析度）直接裁出對齊後的臉，算特徵。 */
    fun embed(frame: Bitmap, rotationDegrees: Int, face: Face): FloatArray {
        matrix.setUpright(frame.width, frame.height, rotationDegrees)
        matrix.postConcat(similarity(face.landmarks))
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(frame, matrix, paint)
        bitmap.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        var j = 0
        for (p in pixels) {               // RGB，0..255
            inputArr[j++] = ((p shr 16) and 0xFF).toFloat()
            inputArr[j++] = ((p shr 8) and 0xFF).toFloat()
            inputArr[j++] = (p and 0xFF).toFloat()
        }
        inputBuf.rewind()
        inputBuf.asFloatBuffer().put(inputArr)
        inputBuf.rewind()
        interpreter.run(inputBuf, output)

        val v = output[0].copyOf()
        var n = 0f
        for (x in v) n += x * x
        n = sqrt(n)
        if (n > 0f) for (i in v.indices) v[i] /= n
        return v
    }

    override fun close() = interpreter.close()
}
