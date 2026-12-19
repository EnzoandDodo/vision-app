"""產生網頁版（PWA）用的模型，放到 web/models/。

要先跑過 export_custom_model.py（產生 custom_yoloe.onnx）、download_pet_model.py、download_gesture_model.py、download_audio_model.py。

  yolo11n.onnx         物體偵測   輸入 [1,3,320,320] RGB 0..1，輸出 [1,84,2100]（cx,cy,w,h 像素 + 80 類分數）
  yunet_256x320.onnx   人臉偵測   輸入 [1,3,256,320] BGR 0..255
  sface.onnx           人臉特徵   輸入 [1,3,112,112] RGB 0..255（OpenCV 的 SFace 先做 BGR→RGB），輸出 128 維
  custom_yoloe.onnx    自訂物品   輸入 images [1,3,320,320] + cls_pe [1,16,512]，輸出 [1,20,2100]
  pet_embedder.tflite  寵物特徵   （MediaPipe ImageEmbedder 直接讀 TFLite）
  gesture_recognizer.task、custom_vocab.txt/.bin

大模型的權重存成 FP16（檔案小一半），載入時轉回 FP32 計算，每個都和原本 FP32 結果比對。
Cloudflare Pages 單檔上限 25 MiB：超過 24 MiB 的檔案切成好幾塊，網頁再接回來。
"""
import hashlib
import json
import shutil
from pathlib import Path

import numpy as np
import torch  # noqa: F401  （先 import torch，再 ultralytics）
import onnx
from onnx import helper, numpy_helper, TensorProto
import onnxruntime as ort

from download_face_models import download

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT.parent / "app" / "src" / "main" / "assets"
OUT = ROOT.parent / "web" / "models"
CHUNK = 24 * 1024 * 1024


def fp16_weights(src: Path, dst: Path):
    """把大的 float32 權重改存 FP16，後面接一個 Cast 轉回 FP32（ORT 載入時會先算好，計算仍是 FP32）。"""
    m = onnx.load(str(src))
    g = m.graph
    new_inits, casts = [], []
    for init in g.initializer:
        if init.data_type == TensorProto.FLOAT and int(np.prod(init.dims)) >= 64:
            arr = numpy_helper.to_array(init)
            if np.abs(arr).max() < 65000:
                h = numpy_helper.from_array(arr.astype(np.float16), init.name + "__fp16")
                new_inits.append(h)
                casts.append(helper.make_node("Cast", [h.name], [init.name], to=TensorProto.FLOAT,
                                              name=init.name + "__cast"))
                continue
        new_inits.append(init)
    del g.initializer[:]
    g.initializer.extend(new_inits)
    # 舊版 ONNX 檔（例如 SFace）把權重也列成圖的輸入；改成 Cast 產生後要從輸入移除，否則名稱重複
    converted = {c.output[0] for c in casts}
    keep_inputs = [i for i in g.input if i.name not in converted]
    del g.input[:]
    g.input.extend(keep_inputs)
    nodes = list(g.node)
    del g.node[:]
    g.node.extend(casts + nodes)
    onnx.checker.check_model(m)
    onnx.save(m, str(dst))


def run(path: Path, feeds: dict):
    s = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    return s.run(None, feeds)


def yolo11n():
    from ultralytics import YOLO
    pt = ROOT / "yolo11n.pt"
    model = YOLO(str(pt))   # 沒有的話 ultralytics 會自己下載
    sha = hashlib.sha256(pt.read_bytes()).hexdigest()
    if sha != "0ebbc80d4a7680d14987a577cd21342b65ecfd94632bd9a8da63ae6417644ee1":
        raise SystemExit(f"yolo11n.pt SHA-256 不符：{sha}")
    f = Path(model.export(format="onnx", imgsz=320, opset=17, simplify=True, dynamic=False, batch=1))
    dst = OUT / "yolo11n.onnx"
    fp16_weights(f, dst)
    # 驗證：用幾張真實照片比較 FP32 / FP16 權重
    from PIL import Image
    from ultralytics.utils import ASSETS as UA   # ultralytics 內附的 bus.jpg、zidane.jpg
    xs = [np.asarray(Image.open(p).convert("RGB").resize((320, 320)), np.float32).transpose(2, 0, 1)[None] / 255
          for p in sorted(UA.glob("*.jpg"))]
    assert xs, "找不到測試照片"
    for x in xs:
        a = run(f, {"images": x})[0]
        b = run(dst, {"images": x})[0]
        assert a.shape == (1, 84, 2100), a.shape
        keep = a[0, 4:].max(0) > 0.25        # 只比較有偵測到東西的框
        box = np.abs(a[0, :4, keep] - b[0, :4, keep]).max()
        sc = np.abs(a[0, 4:] - b[0, 4:]).max()
        print(f"yolo11n FP16 權重：{keep.sum()} 個框，框差 {box:.3f} px，分數差 {sc:.4f}")
        if box > 4 or sc > 0.02:
            raise SystemExit("yolo11n FP16 權重差太多")
    f.unlink()


def faces():
    work = ROOT / "face_work"
    files = download(work / "onnx_web")
    # YuNet：改成 256x320 輸入（和手機版一樣）
    m = onnx.load(str(files["face_detection_yunet_2023mar.onnx"]))
    dims = m.graph.input[0].type.tensor_type.shape.dim
    dims[2].dim_value, dims[3].dim_value = 256, 320
    for o in m.graph.output:
        o.type.tensor_type.shape.dim[1].dim_param = "n"
    del m.graph.value_info[:]
    onnx.save(m, str(OUT / "yunet_256x320.onnx"))
    outs = run(OUT / "yunet_256x320.onnx", {m.graph.input[0].name: np.zeros((1, 3, 256, 320), np.float32)})
    print("yunet 輸出", [o.shape for o in outs])

    src = files["face_recognition_sface_2021dec.onnx"]
    dst = OUT / "sface.onnx"
    fp16_weights(src, dst)
    name = onnx.load(str(src)).graph.input[0].name
    rng = np.random.default_rng(1)
    worst = 1.0
    for _ in range(4):
        x = (rng.random((1, 3, 112, 112), np.float32) * 255).astype(np.float32)
        a = run(src, {name: x})[0].ravel()
        b = run(dst, {name: x})[0].ravel()
        worst = min(worst, float(a @ b / np.linalg.norm(a) / np.linalg.norm(b)))
    print(f"sface FP16 權重：cosine 最低 {worst:.5f}")
    if worst < 0.999:
        raise SystemExit("sface FP16 權重差太多")


def yoloe():
    src = ROOT / "custom_yoloe.onnx"
    dst = OUT / "custom_yoloe.onnx"
    fp16_weights(src, dst)
    ref = np.load(ROOT / "custom_yoloe_ref.npz")
    out = run(dst, {"images": ref["img"], "cls_pe": ref["cls"]})[0]
    assert out.shape == ref["ref"].shape, out.shape
    box = np.abs(out[0, :4] - ref["ref"][0, :4]).max()
    sc = np.abs(out[0, 4:] - ref["ref"][0, 4:]).max()
    print(f"custom_yoloe FP16 權重 vs PyTorch：框差 {box:.2f} px，分數差 {sc:.5f}")
    if box > 4 or sc > 0.01:
        raise SystemExit("custom_yoloe FP16 權重差太多")


def copy_assets():
    for n in ["pet_embedder.tflite", "gesture_recognizer.task", "yamnet.tflite", "custom_vocab.txt", "custom_vocab.bin"]:
        shutil.copy(ASSETS / n, OUT / n)


def split_and_manifest():
    manifest = {}
    for p in sorted(OUT.iterdir()):
        if p.name == "manifest.json" or ".part" in p.name:
            continue
        data = p.read_bytes()
        entry = {"size": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        if len(data) > CHUNK:
            parts = []
            for i in range(0, len(data), CHUNK):
                part = OUT / f"{p.name}.part{i // CHUNK}"
                part.write_bytes(data[i:i + CHUNK])
                parts.append(part.name)
            p.unlink()
            entry["parts"] = parts
        manifest[p.name] = entry
        print(f"{p.name}: {len(data) / 1e6:.1f} MB" + (f"（切成 {len(entry['parts'])} 塊）" if "parts" in entry else ""))
    (OUT / "manifest.json").write_text(json.dumps(manifest, indent=1, ensure_ascii=False))


if __name__ == "__main__":
    shutil.rmtree(OUT, ignore_errors=True)
    OUT.mkdir(parents=True)
    yolo11n()
    faces()
    yoloe()
    copy_assets()
    split_and_manifest()
