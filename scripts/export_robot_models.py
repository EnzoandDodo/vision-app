"""居家機器人功能用的模型（Android 用 TFLite／.task，網頁版用 ONNX）。

1. 姿勢：MediaPipe Pose Landmarker lite（Apache-2.0）→ 跌倒、躺在地上
2. 場景：MobileCLIP-S0 影像模型（Apple，研究授權 apple-amlr）→ 認房間、教過的檢查點（門窗、燈、爐火）、
   火焰／濃煙、地上有水。文字描述（scene_prompts.json）在這裡先算成特徵，App 裡不需要文字模型
3. 距離：Depth Anything V2 Metric Indoor Small（Apache-2.0）→ 單鏡頭估距離（公尺）
   - 輸入固定 308×308（畫面直接縮放，不保持比例），前處理（正規化）做進模型
   - 低解析度會系統性高估距離：用 NYU Depth V2 樣本量到約 1.45 倍，模型裡直接除掉
   - 輸出平均池化成 77×77（每格 4×4），App 只需要查框裡的距離

產出：
  app/src/main/assets/pose_landmarker_lite.task、scene_clip.tflite、scene_vocab.json、scene_vocab.bin、depth.tflite
  scripts/robot_out/scene_clip.onnx、depth.onnx（export_web_models.py 會把它們和上面的 vocab 一起放進網頁版）
"""
import hashlib
import json
import shutil
import struct
import urllib.request
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort

from onnx_fp16 import fp16_weights
from tflite_check import batch_problems

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT.parent / "app" / "src" / "main" / "assets"
WORK = ROOT / "robot_work"
OUT = ROOT / "robot_out"

MC = "https://huggingface.co/Xenova/mobileclip_s0/resolve/757d59c9c6870a76a4b0306f05f5061bca15c39f/"
DA = "https://huggingface.co/depth-anything/Depth-Anything-V2-Metric-Indoor-Small-hf/resolve/8078d68a9c75a972131914f6afd0c1723be0da7f/"
FILES = {
    "pose_landmarker_lite.task": ("https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task",
                                  "59929e1d1ee95287735ddd833b19cf4ac46d29bc7afddbbf6753c459690d574a"),
    "mc_vision.onnx": (MC + "onnx/vision_model.onnx", "17d3c037b1d488c10c50e09f6009ea5a198caef4e0e8f4ea5617b7cb2d067ac0"),
    "mc_text.onnx": (MC + "onnx/text_model.onnx", "f6e9bd5742bfc515889e901634d8a2ff2a57fab8564e4ad3760e800b1a51b77c"),
    "mc_tokenizer.json": (MC + "tokenizer.json", "72ed5c96db5729294468543e4bc75fce14ca63f58e37300290189ba1c1e52b85"),
    "da/model.safetensors": (DA + "model.safetensors", "e990eb82fbf11b05b7813261196a2b841bdcf5a05f64396724a8987fa90504a3"),
    "da/config.json": (DA + "config.json", None),
}
CLIP_SIZE = 256
DEPTH_SIZE = 308          # 22×14
DEPTH_POOL = 4            # 輸出 77×77
DEPTH_SCALE = 1.45        # 308 輸入時的高估倍數（見上面說明）


def fetch(name):
    url, sha = FILES[name]
    dst = WORK / name
    dst.parent.mkdir(parents=True, exist_ok=True)
    if not dst.exists():
        print("下載", name)
        urllib.request.urlretrieve(url, dst)
    if sha:
        h = hashlib.sha256()
        with open(dst, "rb") as f:
            for chunk in iter(lambda: f.read(1 << 20), b""):
                h.update(chunk)
        if h.hexdigest() != sha:
            dst.unlink()
            raise SystemExit(f"{name} SHA-256 不符：{h.hexdigest()}")
    return dst


def test_image(h, w):
    """固定的測試圖（漸層 + 方塊 + 圓），用來比對轉換前後結果"""
    y, x = np.mgrid[0:h, 0:w].astype(np.float32)
    img = np.stack([x / w, y / h, 0.5 + 0.5 * np.sin(x / 9) * np.cos(y / 13)], -1)
    img[h // 4:h // 2, w // 5:w // 2] = [0.9, 0.2, 0.1]
    img[((y - 0.7 * h) ** 2 + (x - 0.7 * w) ** 2) < (0.12 * w) ** 2] = [0.1, 0.3, 0.9]
    return img.astype(np.float32)   # HWC 0..1


def split_qkv_first(m: onnx.ModelProto) -> onnx.ModelProto:
    """注意力層 qkv：Transpose(perm 2,0,3,1,4) 再沿第 0 維切成 q,k,v → 改成先沿第 2 維切開、再各自 Transpose。
    結果相同，但中間張量第一維一直是 1（手機 GPU 只接受 batch=1）"""
    from onnx import helper
    g = m.graph
    cons = {}
    for n in g.node:
        for i in n.input:
            cons.setdefault(i, []).append(n)
    new_nodes, drop = [], set()
    for n in g.node:
        perm = next((list(a.ints) for a in n.attribute if a.name == "perm"), None)
        if n.op_type != "Transpose" or perm != [2, 0, 3, 1, 4]:
            continue
        nxt = cons.get(n.output[0], [])
        if len(nxt) != 1 or nxt[0].op_type != "Split" or next(a.i for a in nxt[0].attribute if a.name == "axis") != 0:
            continue
        sp = nxt[0]
        drop |= {n.name, sp.name}
        parts = [f"{sp.name}_pre{k}" for k in range(len(sp.output))]
        attrs = {a.name: helper.get_attribute_value(a) for a in sp.attribute if a.name != "axis"}
        new_nodes.append((n, [helper.make_node("Split", [n.input[0]] + list(sp.input[1:]), parts, name=sp.name + "_pre", axis=2, **attrs)]
                          + [helper.make_node("Transpose", [parts[k]], [o], name=f"{n.name}_{k}", perm=perm) for k, o in enumerate(sp.output)]))
    if not new_nodes:
        return m
    out = []
    repl = {t.name: ns for t, ns in new_nodes}
    for n in g.node:
        if n.name in repl:
            out.extend(repl[n.name])
        elif n.name not in drop:
            out.append(n)
    del g.node[:]
    g.node.extend(out)
    print(f"改寫 {len(new_nodes)} 個 qkv 切分")
    return m


def to_tflite(onnx_file: Path, name: str) -> Path:
    import onnx.helper
    if not hasattr(onnx.helper, "float32_to_bfloat16"):   # onnx_graphsurgeon 需要
        onnx.helper.float32_to_bfloat16 = lambda f: struct.unpack("=I", struct.pack("=f", f))[0] >> 16
    import onnx2tf
    out_dir = WORK / (name + "_tf")
    shutil.rmtree(out_dir, ignore_errors=True)
    onnx2tf.convert(input_onnx_file_path=str(onnx_file), output_folder_path=str(out_dir), not_use_onnxsim=True,
                    verbosity="error", output_signaturedefs=True,
                    replace_to_pseudo_operators=["erf"])   # GELU 的 erf：TFLite 內建沒有（會變成 Flex，手機不支援）
    from ai_edge_litert.interpreter import Interpreter
    ops = {op["op_name"] for op in Interpreter(str(out_dir / (onnx_file.stem + "_float16.tflite")))._get_ops_details()}
    flex = sorted(o for o in ops if o.startswith("Flex"))
    if flex:
        raise SystemExit(f"{name}：TFLite 有手機不支援的 Flex 運算 {flex}")
    return out_dir / (onnx_file.stem + "_float16.tflite")


def run_tflite(path: Path, x_nhwc: np.ndarray) -> np.ndarray:
    from ai_edge_litert.interpreter import Interpreter
    it = Interpreter(str(path))
    it.allocate_tensors()
    d = it.get_input_details()[0]
    assert tuple(d["shape"]) == x_nhwc.shape, (d["shape"], x_nhwc.shape)
    it.set_tensor(d["index"], x_nhwc)
    it.invoke()
    return it.get_tensor(it.get_output_details()[0]["index"])


# ---------------- 1. 姿勢 ----------------
def pose():
    shutil.copy(fetch("pose_landmarker_lite.task"), ASSETS / "pose_landmarker_lite.task")
    print("pose_landmarker_lite.task OK")


# ---------------- 2. 場景（MobileCLIP-S0）----------------
def tokenize(tok, text):
    ids = tok.encode(text).ids[:77]
    return ids + [0] * (77 - len(ids))   # 這個 ONNX 文字模型固定要 77 個（補 0）


def scene():
    from tokenizers import Tokenizer
    src = fetch("mc_vision.onnx")
    x = test_image(CLIP_SIZE, CLIP_SIZE)
    ref = ort.InferenceSession(str(src)).run(None, {"pixel_values": x.transpose(2, 0, 1)[None]})[0][0]
    cos = lambda a, b: float(a @ b / np.linalg.norm(a) / np.linalg.norm(b))

    # 網頁版：FP16 權重的 ONNX（固定 batch 1）
    fixed = WORK / "scene_clip.onnx"
    m = onnx.load(str(src))
    for i in list(m.graph.input) + list(m.graph.output):
        d0 = i.type.tensor_type.shape.dim[0]
        d0.ClearField("dim_param")
        d0.dim_value = 1
    import onnxslim
    onnx.save(split_qkv_first(onnxslim.slim(m)), str(fixed))
    fp16_weights(fixed, OUT / "scene_clip.onnx")
    c = cos(ort.InferenceSession(str(OUT / "scene_clip.onnx")).run(None, {"pixel_values": x.transpose(2, 0, 1)[None]})[0][0], ref)
    print(f"scene_clip.onnx（FP16 權重）vs 原本：cos {c:.5f}")
    assert c > 0.999, c

    # Android：TFLite（NHWC 輸入）
    tfl = to_tflite(fixed, "scene_clip")
    c = cos(run_tflite(tfl, x[None])[0], ref)
    print(f"scene_clip.tflite vs 原本：cos {c:.5f}")
    assert c > 0.995, c
    bad = batch_problems(tfl)
    assert not bad, bad[:3]
    shutil.copy(tfl, ASSETS / "scene_clip.tflite")

    # 文字特徵
    tok = Tokenizer.from_file(str(fetch("mc_tokenizer.json")))
    txt = ort.InferenceSession(str(fetch("mc_text.onnx")))
    P = json.loads((ROOT / "scene_prompts.json").read_text(encoding="utf-8"))
    entries = []   # (kind, key, name, prompt)
    for zh, en in P["rooms"]:
        entries.append(("room", zh, zh, P["template"].format(en)))
    for key, name, prompts in P["hazards"]:
        for p in prompts:
            entries.append(("hazard", key, name, p))
    for p in P["bg"]:
        entries.append(("bg", "bg", "", p))
    for key, name, prompts in P.get("gender", []):   # 商店模式：先生／小姐（App 裡只在這組之間比）
        for p in prompts:
            entries.append(("gender", key, name, p))
    vecs = []
    for e in entries:
        v = txt.run(None, {"input_ids": np.array([tokenize(tok, e[3])], np.int64)})[0][0]
        vecs.append((v / np.linalg.norm(v)).astype("<f4"))
    (ASSETS / "scene_vocab.bin").write_bytes(np.stack(vecs).tobytes())
    (ASSETS / "scene_vocab.json").write_text(json.dumps({
        "dim": 512, "size": CLIP_SIZE, "logitScale": 100,
        "kinds": [e[0] for e in entries], "keys": [e[1] for e in entries], "names": [e[2] for e in entries],
        "prompts": [e[3] for e in entries],
        "check": [round(float(v), 6) for v in ref],   # test_image() 的影像特徵（App 可自我檢查）
    }, ensure_ascii=False), encoding="utf-8")
    print("場景文字特徵", len(entries), "個")


# ---------------- 3. 距離（Depth Anything V2 Metric Indoor Small）----------------
def depth():
    import torch
    from transformers import AutoModelForDepthEstimation
    fetch("da/config.json")
    fetch("da/model.safetensors")
    model = AutoModelForDepthEstimation.from_pretrained(str(WORK / "da")).eval()

    # 位置編碼先插值成 22×22，模型裡就沒有 bicubic resize（TFLite／手機 GPU 不好處理）
    emb = model.backbone.embeddings
    with torch.no_grad():
        pe = emb.interpolate_pos_encoding(torch.zeros(1, (DEPTH_SIZE // 14) ** 2 + 1, emb.position_embeddings.shape[-1]),
                                          DEPTH_SIZE, DEPTH_SIZE)
    emb.position_embeddings = torch.nn.Parameter(pe)

    class Wrap(torch.nn.Module):
        def __init__(self, m):
            super().__init__()
            self.m = m
            self.register_buffer("mean", torch.tensor([0.485, 0.456, 0.406]).view(1, 3, 1, 1))
            self.register_buffer("std", torch.tensor([0.229, 0.224, 0.225]).view(1, 3, 1, 1))
            self.pool = torch.nn.AvgPool2d(DEPTH_POOL)

        def forward(self, image):                       # [1,3,308,308] RGB 0..1
            d = self.m(pixel_values=(image - self.mean) / self.std).predicted_depth   # [1,308,308] 公尺
            return self.pool(d.unsqueeze(1))[:, 0] / DEPTH_SCALE                      # [1,77,77]

    w = Wrap(model).eval()
    x = test_image(DEPTH_SIZE, DEPTH_SIZE)
    xt = torch.from_numpy(x.transpose(2, 0, 1)[None].copy())
    with torch.no_grad():
        ref = w(xt).numpy()
        # 確認換掉位置編碼前後結果一樣（和 transformers 原本的插值路徑比）
        orig = AutoModelForDepthEstimation.from_pretrained(str(WORK / "da")).eval()
        mean = torch.tensor([0.485, 0.456, 0.406]).view(1, 3, 1, 1)
        std = torch.tensor([0.229, 0.224, 0.225]).view(1, 3, 1, 1)
        o = torch.nn.functional.avg_pool2d(orig(pixel_values=(xt - mean) / std).predicted_depth.unsqueeze(1), DEPTH_POOL)[:, 0] / DEPTH_SCALE
    d0 = float((abs(o.numpy() - ref) / o.numpy()).max())
    print(f"距離：固定位置編碼 vs 原本 最大相對差 {d0:.5f}")
    assert d0 < 1e-3, d0

    raw = WORK / "depth.onnx"
    torch.onnx.export(w, (xt,), str(raw), input_names=["image"], output_names=["depth"], opset_version=17, dynamo=False)
    import onnxslim
    onnx.save(split_qkv_first(onnxslim.slim(onnx.load(str(raw)))), str(raw))
    fp16_weights(raw, OUT / "depth.onnx")
    rel = lambda a: float(np.median(abs(a.reshape(ref.shape) - ref) / ref))
    r = rel(ort.InferenceSession(str(OUT / "depth.onnx")).run(None, {"image": x.transpose(2, 0, 1)[None]})[0])
    print(f"depth.onnx（FP16 權重）vs PyTorch：相對差中位數 {r:.5f}")
    assert r < 0.005, r

    # 網頁版用 GPU 前驗證：test_image() 的距離圖（77×77，公尺）
    (OUT / "depth_check.json").write_text(json.dumps([round(float(v), 4) for v in ref.reshape(-1)]))

    tfl = to_tflite(raw, "depth")
    out = run_tflite(tfl, x[None])
    r = rel(out)
    print(f"depth.tflite vs PyTorch：相對差中位數 {r:.5f}，輸出 {out.shape}")
    assert r < 0.02, r
    # ViT 的全連接層被 onnx2tf 攤成 [485 個 token, 通道]：手機 GPU 不收，App 用 CPU（XNNPACK）跑，每秒約一次
    print("depth.tflite 只用 CPU（GPU 不支援的層：", len(batch_problems(tfl)), "個）")
    shutil.copy(tfl, ASSETS / "depth.tflite")


if __name__ == "__main__":
    import subprocess
    import sys
    WORK.mkdir(exist_ok=True)
    ASSETS.mkdir(parents=True, exist_ok=True)
    if len(sys.argv) > 1:
        OUT.mkdir(exist_ok=True)
        for s in sys.argv[1:]:
            globals()[s]()
    else:
        # 每一步用獨立的程序：TensorFlow 和 PyTorch 在同一個程序先後載入會當掉（segfault）
        shutil.rmtree(OUT, ignore_errors=True)
        OUT.mkdir()
        for s in ["pose", "scene", "depth"]:
            subprocess.run([sys.executable, __file__, s], check=True)
    # 網頁版也要 scene_vocab
    for n in ["scene_vocab.json", "scene_vocab.bin"]:
        if (ASSETS / n).exists():
            shutil.copy(ASSETS / n, OUT / n)
