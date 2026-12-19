"""把 YOLO11n 的 320x320 TFLite 模型放到 App 的 assets。

三個模型（輸入輸出格式相同：[1,320,320,3] float -> [1,84,2100] float）：
  yolo11n_float16.tflite   給手機 GPU 用（最快）
  yolo11n_int8.tflite      手機沒有可用 GPU 時，給 CPU 用（動態 INT8：只有權重是 INT8）
  yolo11n_full_int8.tflite 給 NNAPI / NPU 用（運算全部 INT8，COCO128 mAP 0.364，FP16 是 0.391）

平常直接用 scripts/pinned/ 裡已驗證過的檔案（用 SHA-256 檢查）。
原因：同一組套件版本，onnx2tf 在不同 CPU 的雲端機器上會轉出不同的結構；
曾經轉出把注意力層的「100」放到 batch 維度的版本（[100,2,100,1]），
手機 GPU 因此無法載入（Batch size mismatch / Unrecognized Write selector）。
只有 pinned 檔案不見時才重新轉換，而且轉完一定要通過 batch=1 檢查，否則編譯失敗。
"""
import hashlib
import shutil
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT.parent / "app" / "src" / "main" / "assets"
PINNED = ROOT / "pinned"
IMGSZ = 320

# 名稱 -> (ultralytics 輸出檔名, SHA-256)
MODELS = {
    "yolo11n_float16.tflite": ("yolo11n_float16.tflite",
        "afcb395eca5737fbb70a0f873489552b9ff3dd2d487f54a93612a0149f1c8e70"),
    "yolo11n_int8.tflite": ("yolo11n_int8.tflite",
        "38636078aa308e22a25b9f7a2fb733060b9284e273b8d88ce470ec7d518483aa"),
    "yolo11n_full_int8.tflite": ("yolo11n_integer_quant.tflite",
        "ecb2ccda4b7f9556299402be9caae26399e1e376047073cdc2add93bd152a900"),
}


def sha256(p: Path) -> str:
    return hashlib.sha256(p.read_bytes()).hexdigest()


def batch_problems(p: Path) -> list:
    """回傳運算結果第一維不是 1 的地方（權重的 DEQUANTIZE 不算）。手機 GPU 只接受 batch=1。"""
    from ai_edge_litert.interpreter import Interpreter
    it = Interpreter(str(p))
    shapes = {d["index"]: [int(x) for x in d["shape"]] for d in it.get_tensor_details()}
    bad = []
    for op in it._get_ops_details():
        if op["op_name"] == "DEQUANTIZE":
            continue
        for i in op["outputs"]:
            s = shapes[i]
            if len(s) >= 2 and s[0] != 1:
                bad.append((op["op_name"], s))
    return bad


ASSETS.mkdir(parents=True, exist_ok=True)
pinned_ok = all((PINNED / n).exists() and sha256(PINNED / n) == h for n, (_, h) in MODELS.items())

if pinned_ok:
    print("使用已驗證的固定模型 scripts/pinned/")
    sources = {n: PINNED / n for n in MODELS}
else:
    print("::warning::找不到固定模型或 SHA 不符，改成重新轉換")
    from ultralytics import YOLO
    YOLO(str(ROOT / "yolo11n.pt")).export(format="tflite", imgsz=IMGSZ, int8=True)
    out_dir = ROOT / "yolo11n_saved_model"
    sources = {n: out_dir / src for n, (src, _) in MODELS.items()}

failed = False
for name, src in sources.items():
    bad = batch_problems(src)
    if bad:
        print(f"::error::{name} 有 batch≠1 的運算，手機 GPU/NNAPI 無法載入：{bad[:3]}")
        failed = True
    shutil.copy(src, ASSETS / name)
    print("copied", name, (ASSETS / name).stat().st_size // 1024, "KB", sha256(ASSETS / name)[:12])
if failed:
    sys.exit(1)
