"""下載 YOLO11n，轉成 320x320 的 TFLite 模型，放到 App 的 assets。

產出三個模型（輸入輸出格式相同：[1,320,320,3] float -> [1,84,2100] float）：
  yolo11n_float16.tflite   給手機 GPU 用（最快）
  yolo11n_int8.tflite      手機沒有可用 GPU 時，給 CPU 用（動態 INT8：只有權重是 INT8）
  yolo11n_full_int8.tflite 給 NNAPI / NPU 用（運算全部 INT8，COCO128 mAP 0.364，FP16 是 0.391）
"""
import shutil
from pathlib import Path

from ultralytics import YOLO

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT.parent / "app" / "src" / "main" / "assets"
IMGSZ = 320

model = YOLO(str(ROOT / "yolo11n.pt"))
model.export(format="tflite", imgsz=IMGSZ, int8=True)

out_dir = ROOT / "yolo11n_saved_model"
ASSETS.mkdir(parents=True, exist_ok=True)
for src, name in (("yolo11n_float16.tflite", "yolo11n_float16.tflite"),
                  ("yolo11n_int8.tflite", "yolo11n_int8.tflite"),
                  ("yolo11n_integer_quant.tflite", "yolo11n_full_int8.tflite")):
    shutil.copy(out_dir / src, ASSETS / name)
    print("copied", name, (ASSETS / name).stat().st_size // 1024, "KB")
