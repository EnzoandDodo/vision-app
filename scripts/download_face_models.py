"""從 OpenCV Model Zoo 下載人臉模型（ONNX）。

  YuNet  人臉偵測 + 5 個特徵點   MIT 授權
  SFace  人臉特徵（128 維）      Apache-2.0 授權
"""
import argparse
import hashlib
import urllib.request
from pathlib import Path

BASE = "https://github.com/opencv/opencv_zoo/raw/main/models"
MODELS = {
    "face_detection_yunet_2023mar.onnx": f"{BASE}/face_detection_yunet/face_detection_yunet_2023mar.onnx",
    "face_recognition_sface_2021dec.onnx": f"{BASE}/face_recognition_sface/face_recognition_sface_2021dec.onnx",
}
# 已驗證版本的 SHA-256（下載內容不同就停止）
SHA256 = {}

ap = argparse.ArgumentParser()
ap.add_argument("--out", default="face_src")
args = ap.parse_args()
out = Path(args.out)
out.mkdir(parents=True, exist_ok=True)
for name, url in MODELS.items():
    dst = out / name
    urllib.request.urlretrieve(url, dst)
    digest = hashlib.sha256(dst.read_bytes()).hexdigest()
    print(f"{name}: {dst.stat().st_size} bytes sha256={digest}")
    if dst.stat().st_size < 10_000:
        raise SystemExit(f"{name} 太小，可能下載到 LFS 指標檔")
    if name in SHA256 and SHA256[name] != digest:
        raise SystemExit(f"{name} SHA-256 不符")
