package com.example.vision

import org.tensorflow.lite.gpu.GpuDelegateFactory

/**
 * 可以用來跑模型的硬體設定。
 * 哪一個最快因手機而異，所以啟動時實測後自動選。
 *
 * 測速順序就是這裡的順序：先測 CPU（結果一定正確，當作比對基準），
 * 再測 GPU、NNAPI，它們的輸出要和 CPU 一致才會採用。
 *
 * NNAPI：Android 內建的 AI 轉接器，由手機廠商的驅動決定交給 NPU、GPU 還是 CPU。
 * NPU 需要「完全 INT8」模型，精度較低（COCO128 mAP 0.364，FP16 0.391），
 * 所以 NNAPI INT8 要比其他設定快 30% 以上才會被選上（[gain]）。
 */
enum class Backend(
    val label: String,
    val model: String,
    val gpu: GpuDelegateFactory.Options.GpuBackend?,   // null = 不用 GPU 代理
    val threads: Int,
    val nnapi: Boolean = false,
    /** 要比別人快幾倍才選它（精度較低的設定要求比較高） */
    val gain: Float = 1f,
) {
    CPU4_INT8("CPU×4 INT8", "yolo11n_int8.tflite", null, 4),
    CPU2_INT8("CPU×2 INT8", "yolo11n_int8.tflite", null, 2),
    GPU_OPENCL("GPU OpenCL", "yolo11n_float16.tflite", GpuDelegateFactory.Options.GpuBackend.OPENCL, 0),
    // OpenGL 沒有 TRANSPOSE / BATCH_MATMUL，用另外重建的版本（輸出格式不同，Detector 會自動換算）
    GPU_OPENGL("GPU OpenGL", "yolo11n_gl_float16.tflite", GpuDelegateFactory.Options.GpuBackend.OPENGL, 0),
    NNAPI_FP16("NNAPI FP16", "yolo11n_float16.tflite", null, 4, nnapi = true, gain = 1.1f),
    NNAPI_INT8("NNAPI INT8", "yolo11n_full_int8.tflite", null, 4, nnapi = true, gain = 1.3f);

    val isCpu: Boolean get() = gpu == null && !nnapi
}
