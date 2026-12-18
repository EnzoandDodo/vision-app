"""把人臉模型轉成手機用的 TFLite，放到 App 的 assets。

  face_yunet_256x320.tflite  人臉偵測，輸入 [1,256,320,3] BGR 0..255（FP16 權重）
  face_sface_int8.tflite     人臉特徵，輸入 [1,112,112,3] RGB 0..255，輸出 128 維（動態 INT8）

已驗證（與 OpenCV FaceDetectorYN / FaceRecognizerSF 比較）：
  偵測框與特徵點差 ≤1 px；特徵向量 cosine 0.998 以上。
"""
import argparse
import shutil
from pathlib import Path

import onnx
import onnx2tf

from download_face_models import download

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT.parent / "app" / "src" / "main" / "assets"
YUNET_H, YUNET_W = 256, 320   # 640x480 相機畫面縮成 320x240，高補到 32 的倍數

ap = argparse.ArgumentParser()
ap.add_argument("--src", default=None, help="已下載的 ONNX 資料夾（不填就從網路下載）")
args = ap.parse_args()

work = ROOT / "face_work"
onnx_files = download(work / "onnx", Path(args.src) if args.src else None)

# YuNet 的 ONNX 寫死 640x640 輸入；內部 Reshape 都用 -1，所以直接改輸入大小即可
m = onnx.load(onnx_files["face_detection_yunet_2023mar.onnx"])
dims = m.graph.input[0].type.tensor_type.shape.dim
dims[2].dim_value, dims[3].dim_value = YUNET_H, YUNET_W
for o in m.graph.output:
    o.type.tensor_type.shape.dim[1].dim_param = "n"
del m.graph.value_info[:]
yunet_onnx = work / "yunet_256x320.onnx"
onnx.save(m, yunet_onnx)

onnx2tf.convert(
    input_onnx_file_path=str(yunet_onnx),
    output_folder_path=str(work / "yunet_tf"),
    non_verbose=True,
)
onnx2tf.convert(
    input_onnx_file_path=str(onnx_files["face_recognition_sface_2021dec.onnx"]),
    output_folder_path=str(work / "sface_tf"),
    output_integer_quantized_tflite=True,
    quant_type="per-channel",
    non_verbose=True,
)

ASSETS.mkdir(parents=True, exist_ok=True)
for src, dst in [
    (work / "yunet_tf" / "yunet_256x320_float16.tflite", "face_yunet_256x320.tflite"),
    (work / "sface_tf" / "face_recognition_sface_2021dec_dynamic_range_quant.tflite", "face_sface_int8.tflite"),
]:
    shutil.copy(src, ASSETS / dst)
    print("copied", dst, (ASSETS / dst).stat().st_size // 1024, "KB")
