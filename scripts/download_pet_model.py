"""下載寵物個體辨識用的影像特徵模型（Google MediaPipe Image Embedder，Apache-2.0）。

mobilenet_v3_small：輸入 [1,224,224,3] RGB 0..1，輸出 1024 維特徵。
已驗證（與 MediaPipe 官方 ImageEmbedder 比對 cosine = 1.0000）。
"""
import hashlib
import urllib.request
from pathlib import Path

URL = ("https://storage.googleapis.com/mediapipe-models/image_embedder/"
       "mobilenet_v3_small/float32/latest/mobilenet_v3_small.tflite")
SHA256 = "bbbb4c51a55a53905af1daec995ca1aae355046f8839bb8c9f5ce9271394bc40"
DST = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets" / "pet_embedder.tflite"

DST.parent.mkdir(parents=True, exist_ok=True)
urllib.request.urlretrieve(URL, DST)
digest = hashlib.sha256(DST.read_bytes()).hexdigest()
if digest != SHA256:
    DST.unlink()
    raise SystemExit(f"SHA-256 不符：{digest}")
print("pet_embedder.tflite", DST.stat().st_size // 1024, "KB")
