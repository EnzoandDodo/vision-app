package com.example.vision

import android.content.Context
import android.graphics.Matrix
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/** 從 assets 直接 memory-map 模型（不複製，載入最快）。 */
fun loadModelAsset(context: Context, asset: String): MappedByteBuffer {
    context.assets.openFd(asset).use { fd ->
        FileInputStream(fd.fileDescriptor).use { stream ->
            return stream.channel.map(
                FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength,
            )
        }
    }
}

/** 相機原始畫面 → 轉正後畫面（左上角為原點）的轉換。 */
fun Matrix.setUpright(frameW: Int, frameH: Int, rotationDegrees: Int) {
    val rotated = rotationDegrees % 180 != 0
    val upW = if (rotated) frameH else frameW
    val upH = if (rotated) frameW else frameH
    reset()
    postTranslate(-frameW / 2f, -frameH / 2f)
    postRotate(rotationDegrees.toFloat())
    postTranslate(upW / 2f, upH / 2f)
}
