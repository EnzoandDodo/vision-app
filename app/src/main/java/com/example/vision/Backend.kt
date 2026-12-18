package com.example.vision

import org.tensorflow.lite.gpu.GpuDelegateFactory

/**
 * 可以用來跑模型的硬體設定。
 * 哪一個最快因手機而異，所以啟動時實測後自動選。
 *
 * 不提供「完全 INT8」模型：在 COCO128 上實測 mAP 從 0.388 掉到 0.355，
 * 而動態 INT8 只掉到 0.387，速度也只差約 10%。
 */
enum class Backend(
    val label: String,
    val model: String,
    val gpu: GpuDelegateFactory.Options.GpuBackend?,   // null = 用 CPU
    val threads: Int,
) {
    GPU_OPENCL("GPU OpenCL", "yolo11n_float16.tflite", GpuDelegateFactory.Options.GpuBackend.OPENCL, 0),
    GPU_OPENGL("GPU OpenGL", "yolo11n_float16.tflite", GpuDelegateFactory.Options.GpuBackend.OPENGL, 0),
    CPU4_INT8("CPU×4 INT8", "yolo11n_int8.tflite", null, 4),
    CPU2_INT8("CPU×2 INT8", "yolo11n_int8.tflite", null, 2),
}
