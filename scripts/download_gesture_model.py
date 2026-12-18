"""下載手勢辨識模型（Google MediaPipe Gesture Recognizer，Apache-2.0）。

內含手部偵測、21 點手部關鍵點、手勢分類（讚、手掌、勝利、握拳、食指朝上、倒讚、我愛你）。
"""
import hashlib
import urllib.request
from pathlib import Path

URL = ("https://storage.googleapis.com/mediapipe-models/gesture_recognizer/"
       "gesture_recognizer/float16/1/gesture_recognizer.task")
SHA256 = "97952348cf6a6a4915c2ea1496b4b37ebabc50cbbf80571435643c455f2b0482"
DST = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets" / "gesture_recognizer.task"

DST.parent.mkdir(parents=True, exist_ok=True)
urllib.request.urlretrieve(URL, DST)
digest = hashlib.sha256(DST.read_bytes()).hexdigest()
if digest != SHA256:
    DST.unlink()
    raise SystemExit(f"SHA-256 不符：{digest}")
print("gesture_recognizer.task", DST.stat().st_size // 1024, "KB")
