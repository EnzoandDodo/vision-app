"""下載聲音辨識模型 YAMNet（Google，Apache-2.0；AudioSet 521 類日常聲音）。

輸入：16 kHz 單聲道波形 15600 個樣本（0.975 秒，-1～1）；輸出：521 類的分數（0～1）。
類別合併成中文聲音類別的對照表在 shared/sound_groups.json（Android 和網頁版共用）。
"""
import hashlib
import urllib.request
from pathlib import Path

URL = "https://storage.googleapis.com/mediapipe-models/audio_classifier/yamnet/float32/1/yamnet.tflite"
SHA256 = "4d8b4a53282dc83ef04e3e7dbc4fbc98082e34e44ed798e16c3a0cdd4c584faf"
DST = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets" / "yamnet.tflite"

DST.parent.mkdir(parents=True, exist_ok=True)
urllib.request.urlretrieve(URL, DST)
digest = hashlib.sha256(DST.read_bytes()).hexdigest()
if digest != SHA256:
    DST.unlink()
    raise SystemExit(f"SHA-256 不符：{digest}")
print("yamnet.tflite", DST.stat().st_size // 1024, "KB")
