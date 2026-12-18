"""從 OpenCV Model Zoo 下載人臉模型（ONNX），並檢查 SHA-256。

  YuNet  人臉偵測 + 5 個特徵點   MIT 授權
  SFace  人臉特徵（128 維）      Apache-2.0 授權
"""
import argparse
import hashlib
import shutil
import urllib.request
from pathlib import Path

BASE = "https://github.com/opencv/opencv_zoo/raw/main/models"
MODELS = {
    "face_detection_yunet_2023mar.onnx": (
        f"{BASE}/face_detection_yunet/face_detection_yunet_2023mar.onnx",
        "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4",
    ),
    "face_recognition_sface_2021dec.onnx": (
        f"{BASE}/face_recognition_sface/face_recognition_sface_2021dec.onnx",
        "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79",
    ),
}


def download(out: Path, src: Path | None = None) -> dict[str, Path]:
    """下載（或從 src 資料夾複製）並驗證，回傳 {檔名: 路徑}。"""
    out.mkdir(parents=True, exist_ok=True)
    paths = {}
    for name, (url, sha) in MODELS.items():
        dst = out / name
        if src is not None:
            if (src / name).resolve() != dst.resolve():
                shutil.copy(src / name, dst)
        else:
            urllib.request.urlretrieve(url, dst)
        digest = hashlib.sha256(dst.read_bytes()).hexdigest()
        print(f"{name}: {dst.stat().st_size} bytes sha256={digest}")
        if digest != sha:
            raise SystemExit(f"{name} SHA-256 不符（可能下載到 LFS 指標檔或檔案被更改）")
        paths[name] = dst
    return paths


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="face_src")
    ap.add_argument("--src", default=None, help="改用這個資料夾裡已下載的檔案")
    a = ap.parse_args()
    download(Path(a.out), Path(a.src) if a.src else None)
