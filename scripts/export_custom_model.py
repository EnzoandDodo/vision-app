"""自訂物品：YOLOE-11s（開放詞彙偵測，AGPL-3.0，和 YOLO11n 同一家）轉成「類別可在手機上換」的 TFLite。

一般匯出會把類別「燒」進模型，換類別就要重新轉換。這裡改成兩個輸入：
  1. 影像   [1,320,320,3] RGB 0..1（和 YOLO11n 同一張 letterbox 圖，App 直接共用）
  2. 類別   [1,16,512]   每種物品的文字特徵（事先算好，放在 custom_vocab.bin）
輸出 [1,20,2100]：cx,cy,w,h（320 輸入的像素）＋ 16 個類別分數（已 sigmoid）。
App 從詞彙表挑最多 16 種，把它們的特徵填進輸入 2 就能換偵測目標，不用重新轉換。

產出（assets）：
  custom_yoloe_320.tflite   FP16 權重
  custom_vocab.txt          詞彙表（中文|英文）
  custom_vocab.bin          每個詞 512 個 float32（little-endian），已正規化

GPU 相容：
  - 類別分數用 batch=1 的 matmul（[1,16,512]x[1,512,HW]），不用 einsum
  - 不開 onnx2tf 的 enable_batchmatmul_unfold（它會把注意力層的 4 個 head 拆開、放到 batch 維度，手機 GPU 不收）
  - 平常直接用 scripts/pinned/custom_yoloe_320.tflite（SHA-256 檢查），雲端不同 CPU 轉出的結構可能不同；
    但每次都會和 PyTorch 比對結果，並檢查沒有 batch≠1 的運算
"""
import hashlib
import shutil
import struct
import types
import urllib.request
from pathlib import Path

import numpy as np
import torch

from tflite_check import batch_problems

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT.parent / "app" / "src" / "main" / "assets"
K = 16
PINNED = ROOT / "pinned" / "custom_yoloe_320.tflite"
PINNED_SHA = "16fdae2673bd2b85a69f1a6c5beec857fac6c847c0cd28963679c4d720b15065"
IMGSZ = 320
WEIGHTS = {
    "yoloe-11s-seg.pt": ("https://github.com/ultralytics/assets/releases/download/v8.3.0/yoloe-11s-seg.pt",
                         "8e439445c87338b79d9ce21dec109f4621e26df67e94d26ea1a98c1e64dce3e3"),
    # MobileCLIP 文字模型：只在這裡算詞彙的特徵，不放進 App
    "mobileclip_blt.ts": ("https://github.com/ultralytics/assets/releases/download/v8.3.0/mobileclip_blt.ts",
                          "a67804d1b0f07b8b9a20c1761ec0847f34660f5fa338ec70e8f3fce68ed95e54"),
}


def fetch(name):
    url, sha = WEIGHTS[name]
    dst = ROOT / name
    if not dst.exists():
        print("下載", name)
        urllib.request.urlretrieve(url, dst)
    h = hashlib.sha256()
    with open(dst, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    if h.hexdigest() != sha:
        dst.unlink()
        raise SystemExit(f"{name} SHA-256 不符：{h.hexdigest()}")
    return dst


# torch 2.10 以後拿掉了 torch.jit.load；MobileCLIP 是 TorchScript 檔，改用底層函式載入
if not hasattr(torch.jit, "load"):
    from torch.jit._script import RecursiveScriptModule

    def _jit_load(path, map_location=None):
        cu = torch._C.CompilationUnit()
        m = torch._C.import_ir_module(cu, str(path), torch.device("cpu"), {}, False)
        return RecursiveScriptModule._construct(m, lambda x: None)

    torch.jit.load = _jit_load


def read_vocab():
    names, prompts = [], []
    for line in (ROOT / "custom_vocab.txt").read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        zh, en = (s.strip() for s in line.split("|", 1))
        if zh in names:
            raise SystemExit(f"詞彙表重複：{zh}")
        names.append(zh)
        prompts.append(en)
    return names, prompts


def main():
    weights = fetch("yoloe-11s-seg.pt")
    fetch("mobileclip_blt.ts")   # ultralytics 會在目前資料夾找到它

    import onnx
    import onnxslim
    from ultralytics import YOLOE
    from ultralytics.nn.modules.block import BNContrastiveHead
    from ultralytics.nn.modules.head import YOLOEDetect

    names, prompts = read_vocab()
    yoloe = YOLOE(str(weights))
    net = yoloe.model.eval().float()

    # ---- 1. 詞彙特徵（經過模型的文字分支、已正規化）----
    with torch.no_grad():
        vocab = torch.cat([net.get_text_pe(prompts[i:i + 64])[0] for i in range(0, len(prompts), 64)]).float()
    print("詞彙", vocab.shape)

    # ---- 2. 兩個輸入的模型 ----
    # 只要偵測框，不要分割遮罩
    head = net.model[-1]
    head.forward = types.MethodType(lambda self, x, cls_pe: YOLOEDetect.forward(self, x, cls_pe), head)
    head.export = True
    head.format = "tflite"
    head.dynamic = False
    head.nc = K
    head.no = K + head.reg_max * 4
    head.shape = None
    # 類別特徵已經正規化，模型裡就不再做（onnx2tf 不支援那個 ReduceL2）
    BNContrastiveHead.forward = (
        lambda self, x, w: (torch.matmul(w, self.norm(x).flatten(2)).view(x.shape[0], w.shape[1], x.shape[2], x.shape[3])
                            * self.logit_scale.exp() + self.bias))

    class TwoInput(torch.nn.Module):
        def __init__(self, n):
            super().__init__()
            self.n = n

        def forward(self, images, cls_pe):
            y, x = [], images
            for m in self.n.model:
                if m.f != -1:
                    x = y[m.f] if isinstance(m.f, int) else [x if j == -1 else y[j] for j in m.f]
                x = m(x, cls_pe) if m is head else m(x)
                y.append(x if m.i in self.n.save else None)
            return x

    model = TwoInput(net).eval()
    torch.manual_seed(0)
    img = torch.rand(1, 3, IMGSZ, IMGSZ)
    cls = vocab[:K].unsqueeze(0).clone()
    with torch.no_grad():
        ref = model(img, cls).numpy()

    # ONNX 一律輸出：網頁版（PWA）直接用它；手機版沒有固定模型時再拿它轉 TFLite
    onnx_file = ROOT / "custom_yoloe.onnx"
    torch.onnx.export(model, (img, cls), str(onnx_file), input_names=["images", "cls_pe"],
                      output_names=["output0"], opset_version=19, dynamo=False)
    onnx.save(onnxslim.slim(onnx.load(str(onnx_file))), str(onnx_file))
    np.savez(ROOT / "custom_yoloe_ref.npz", img=img.numpy(), cls=cls.numpy(), ref=ref)

    if PINNED.exists() and hashlib.sha256(PINNED.read_bytes()).hexdigest() == PINNED_SHA:
        print("使用已驗證的固定模型", PINNED.name)
        tflite = PINNED
    else:
        print("::warning::找不到固定的自訂物品模型或 SHA 不符，改成重新轉換")
        import onnx.helper
        if not hasattr(onnx.helper, "float32_to_bfloat16"):   # onnx_graphsurgeon 需要
            onnx.helper.float32_to_bfloat16 = lambda f: struct.unpack("=I", struct.pack("=f", f))[0] >> 16
        import onnx2tf
        out_dir = ROOT / "custom_yoloe_tf"
        shutil.rmtree(out_dir, ignore_errors=True)
        onnx2tf.convert(input_onnx_file_path=str(onnx_file), output_folder_path=str(out_dir), not_use_onnxsim=True,
                        verbosity="error", output_signaturedefs=True,
                        keep_shape_absolutely_input_names=["cls_pe"])
        tflite = out_dir / "custom_yoloe_float16.tflite"

    # ---- 3. 驗證：TFLite 和 PyTorch 結果要一致 ----
    from ai_edge_litert.interpreter import Interpreter
    it = Interpreter(str(tflite))
    it.allocate_tensors()
    ins = it.get_input_details()
    shapes = sorted(tuple(d["shape"]) for d in ins)
    assert shapes == [(1, K, 512), (1, IMGSZ, IMGSZ, 3)], shapes
    for d in ins:
        it.set_tensor(d["index"], img.permute(0, 2, 3, 1).numpy() if len(d["shape"]) == 4 else cls.numpy())
    it.invoke()
    out = it.get_tensor(it.get_output_details()[0]["index"])
    assert out.shape == (1, 4 + K, 2100), out.shape
    box_diff = float(np.abs(out[0, :4] - ref[0, :4]).max())
    cls_diff = float(np.abs(out[0, 4:] - ref[0, 4:]).max())
    print(f"驗證：框最大差 {box_diff:.2f} px，分數最大差 {cls_diff:.5f}")
    if box_diff > 4 or cls_diff > 0.01:
        raise SystemExit("TFLite 和 PyTorch 結果不一致，停止")
    bad = batch_problems(tflite)
    if bad:
        raise SystemExit(f"自訂物品模型有 batch≠1 的運算，手機 GPU 無法載入：{bad[:3]}")

    # ---- 4. 放進 App ----
    ASSETS.mkdir(parents=True, exist_ok=True)
    shutil.copy(tflite, ASSETS / "custom_yoloe_320.tflite")
    (ASSETS / "custom_vocab.txt").write_text(
        "\n".join(f"{n}|{p}" for n, p in zip(names, prompts)) + "\n", encoding="utf-8")
    (ASSETS / "custom_vocab.bin").write_bytes(vocab.numpy().astype("<f4").tobytes())
    print("custom_yoloe_320.tflite", (ASSETS / "custom_yoloe_320.tflite").stat().st_size // 1024, "KB，",
          len(names), "個詞")


if __name__ == "__main__":
    main()
