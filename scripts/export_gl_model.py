"""YOLO11n 的「OpenGL 版」：直接用 TensorFlow（NHWC）重建，權重從 PyTorch 複製，不經過 onnx2tf。

為什麼要另外一版：
  手機 GPU 的 OpenGL 後端沒有 TRANSPOSE 和 BATCH_MATMUL（只有 OpenCL 有），
  一般轉出的模型（yolo11n_float16.tflite）在注意力層和輸出解碼用了這兩種運算，所以 OpenGL 載入失敗
  （No shader implementation for transpose）。

這一版只用 OpenGL 支援的運算：
  - 全程 NHWC，不需要轉置
  - 注意力層的矩陣乘法改成「最近鄰放大複製 + 逐元素相乘（單向廣播）+ 1x1 卷積／平均池化做加總」
  - softmax 都在 channel 軸（OpenGL 只支援這個軸）
  - 輸出解碼（DFL）用 reshape + softmax + 1x1 卷積；加上格點位置留給 App（很便宜）

輸入  [1,320,320,3] RGB 0..1（和其他模型一樣）
輸出  [1,2100,1,84]：每個候選框一列，
       0..3  到框左、上、右、下邊的距離（以該層格子為單位）
       4..83 80 類分數（已 sigmoid）
候選框順序：40x40（步距 8）、20x20（16）、10x10（32），每層由上到下、由左到右。

產出 assets/yolo11n_gl_float16.tflite（FP16 權重）。
"""
import sys
from pathlib import Path

import numpy as np
import torch

from tflite_check import batch_problems, gl_problems

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT.parent / "app" / "src" / "main" / "assets"
OUT_NAME = "yolo11n_gl_float16.tflite"
IMGSZ = 320
STRIDES = (8, 16, 32)
WEIGHTS_SHA = "0ebbc80d4a7680d14987a577cd21342b65ecfd94632bd9a8da63ae6417644ee1"   # yolo11n.pt（和其他版本同一份）


def main():
    from ultralytics import YOLO
    import tensorflow as tf   # 要在 ultralytics 之後載入，否則有些環境會當掉

    import hashlib
    yolo = YOLO(str(ROOT / "yolo11n.pt"))   # 沒有的話 ultralytics 會自己下載
    sha = hashlib.sha256((ROOT / "yolo11n.pt").read_bytes()).hexdigest()
    if sha != WEIGHTS_SHA:
        raise SystemExit(f"yolo11n.pt SHA-256 不符：{sha}")
    net = yolo.model.float().eval()
    net.fuse()   # BN 併進卷積

    def conv2d(x, m):
        """torch.nn.Conv2d → TF（明確補邊，和 PyTorch 一樣上下左右對稱）"""
        w = m.weight.detach().numpy()        # [out, in/g, kh, kw]
        b = m.bias.detach().numpy() if m.bias is not None else None
        ph, pw = m.padding
        if ph or pw:
            x = tf.pad(x, [[0, 0], [ph, ph], [pw, pw], [0, 0]])
        sh, sw = m.stride
        if m.groups == 1:
            y = tf.nn.conv2d(x, tf.constant(w.transpose(2, 3, 1, 0)), [1, sh, sw, 1], "VALID")
        elif m.groups == m.in_channels == m.out_channels:
            y = tf.nn.depthwise_conv2d(x, tf.constant(w.transpose(2, 3, 0, 1)), [1, sh, sw, 1], "VALID")
        else:
            raise SystemExit(f"不支援的分組卷積 groups={m.groups}")
        return y + b if b is not None else y

    def silu(x):
        return x * tf.sigmoid(x)

    def run(m, x):
        n = type(m).__name__
        if n == "Conv2d":
            return conv2d(x, m)
        if n in ("Conv", "DWConv"):
            y = conv2d(x, m.conv)
            a = type(m.act).__name__
            if a == "SiLU":
                return silu(y)
            if a == "Identity":
                return y
            raise SystemExit(f"不支援的啟動函數 {a}")
        if n in ("Sequential", "ModuleList"):
            for c in m:
                x = run(c, x)
            return x
        if n == "Bottleneck":
            y = run(m.cv2, run(m.cv1, x))
            return x + y if m.add else y
        if n == "C3k":
            return run(m.cv3, tf.concat([run(m.m, run(m.cv1, x)), run(m.cv2, x)], -1))
        if n in ("C3k2", "C2f"):
            y = run(m.cv1, x)
            ys = [y[..., :m.c], y[..., m.c:]]
            for b in m.m:
                ys.append(run(b, ys[-1]))
            return run(m.cv2, tf.concat(ys, -1))
        if n == "SPPF":
            y = [run(m.cv1, x)]
            k = m.m.kernel_size
            for _ in range(3):
                y.append(tf.nn.max_pool2d(y[-1], k, 1, "SAME"))
            return run(m.cv2, tf.concat(y, -1))
        if n == "C2PSA":
            y = run(m.cv1, x)
            a, b = y[..., :m.c], y[..., m.c:]
            return run(m.cv2, tf.concat([a, run(m.m, b)], -1))
        if n == "PSABlock":
            x = x + run(m.attn, x) if m.add else run(m.attn, x)
            return x + run(m.ffn, x) if m.add else run(m.ffn, x)
        if n == "Attention":
            return attention(m, x)
        if n == "Upsample":
            h, w = x.shape[1], x.shape[2]
            s = int(m.scale_factor)
            return tf.compat.v1.image.resize_nearest_neighbor(x, [h * s, w * s], align_corners=False,
                                                              half_pixel_centers=False)
        raise SystemExit(f"不支援的模組 {n}")

    def expand(t, h, w):
        """把長或寬是 1 的維度複製到 h×w。

        不用 tf.tile：轉換器會把 tile 併進後面的乘法變成「雙向廣播」，OpenGL 的 MUL 只支援
        第二個輸入在某一維是 1 的廣播。最近鄰放大（RESIZE_NEAREST_NEIGHBOR）OpenGL 有，也不會被併掉。
        """
        return tf.compat.v1.image.resize_nearest_neighbor(t, [h, w], align_corners=False, half_pixel_centers=False)

    def attention(m, x):
        """ultralytics Attention，但不用矩陣乘法和轉置。

        PyTorch：q,k,v = qkv(x) 依 head 切開；attn = softmax(qᵀk * scale)；out = v @ attnᵀ
        這裡（每個 head，N = 格子數）：
          s[i,j]  = Σ_c q[i,c]·k[j,c]  → q 排成 [1,N,1,kd] 複製成 [1,N,N,kd]，乘上 k [1,1,N,kd]（沿高度廣播），
                                         再用全 1 的 1x1 卷積沿 channel 加總（順便乘 scale）
          a       = softmax(s) 沿 j       → 把 j 放到 channel 軸：[1,N,1,N]
          o[i,d]  = Σ_j a[i,j]·v[j,d]  → v 排成 [1,1,N,hd] 複製成 [1,N,N,hd]，乘上 a [1,N,N,1]（沿 channel 廣播），
                                         沿寬度（j）平均池化再乘 N
        """
        _, h, w, c = x.shape
        N = h * w
        nh, kd, hd = m.num_heads, m.key_dim, m.head_dim
        qkv = run(m.qkv, x)
        ones = tf.constant(np.full((1, 1, kd, 1), m.scale, np.float32))
        outs, vs = [], []
        for i in range(nh):
            base = i * (2 * kd + hd)
            q = qkv[..., base:base + kd]
            k = qkv[..., base + kd:base + 2 * kd]
            v = qkv[..., base + 2 * kd:base + 2 * kd + hd]
            qf = expand(tf.reshape(q, [1, N, 1, kd]), N, N)                              # [1,N,N,kd]
            s = tf.nn.conv2d(qf * tf.reshape(k, [1, 1, N, kd]), ones, 1, "VALID")      # [1,N,N,1]
            a = tf.nn.softmax(tf.reshape(s, [1, N, 1, N]), axis=-1)
            vf = expand(tf.reshape(v, [1, 1, N, hd]), N, N)                              # [1,N,N,hd]
            o = tf.nn.avg_pool2d(vf * tf.reshape(a, [1, N, N, 1]), [1, N], 1, "VALID") * float(N)
            outs.append(tf.reshape(o, [1, h, w, hd]))
            vs.append(v)
        y = tf.concat(outs, -1) + run(m.pe, tf.concat(vs, -1))
        return run(m.proj, y)

    def detect(m, feats):
        rm = m.reg_max
        proj = tf.constant(np.arange(rm, dtype=np.float32).reshape(1, 1, rm, 1))
        rows = []
        for i, f in enumerate(feats):
            _, h, w, _ = f.shape
            n = h * w
            box = tf.reshape(run(m.cv2[i], f), [1, n, 4, rm])
            box = tf.nn.conv2d(tf.nn.softmax(box, axis=-1), proj, 1, "VALID")          # [1,n,4,1]
            cls = tf.sigmoid(tf.reshape(run(m.cv3[i], f), [1, n, 1, m.nc]))
            rows.append(tf.concat([tf.reshape(box, [1, n, 1, 4]), cls], -1))          # [1,n,1,84]
        return tf.concat(rows, 1)                                                     # [1,2100,1,84]

    def forward(images):
        y, x = [], images
        for m in net.model:
            if m.f != -1:
                x = y[m.f] if isinstance(m.f, int) else [x if j == -1 else y[j] for j in m.f]
            n = type(m).__name__
            if n == "Concat":
                x = tf.concat(x, -1)
            elif n == "Detect":
                x = detect(m, x)
            else:
                x = run(m, x)
            y.append(x if m.i in net.save else None)
        return x

    fn = tf.function(forward, input_signature=[tf.TensorSpec([1, IMGSZ, IMGSZ, 3], tf.float32, name="images")])
    conv = tf.lite.TFLiteConverter.from_concrete_functions([fn.get_concrete_function()], fn)
    conv.optimizations = [tf.lite.Optimize.DEFAULT]
    conv.target_spec.supported_types = [tf.float16]
    out = ROOT / OUT_NAME
    out.write_bytes(conv.convert())

    # ---- 驗證：和 PyTorch 原本的輸出比 ----
    from ai_edge_litert.interpreter import Interpreter
    it = Interpreter(str(out))
    it.allocate_tensors()
    rng = np.random.default_rng(0)
    imgs = [rng.random((1, IMGSZ, IMGSZ, 3), dtype=np.float32)]
    import ultralytics
    from PIL import Image
    photos = sorted((Path(ultralytics.__file__).parent / "assets").glob("*.jpg"))
    photos += sorted((ROOT / "datasets").glob("**/images/**/*.jpg"))[:8]
    for p in photos:
        im = Image.open(p).convert("RGB").resize((IMGSZ, IMGSZ))
        imgs.append((np.asarray(im, np.float32) / 255.0)[None])
    worst_box = worst_cls = 0.0
    for img in imgs:
        with torch.no_grad():
            ref = net(torch.from_numpy(img).permute(0, 3, 1, 2))[0][0].numpy()   # [84,2100] 像素座標
        it.set_tensor(it.get_input_details()[0]["index"], img)
        it.invoke()
        raw = it.get_tensor(it.get_output_details()[0]["index"])[0, :, 0, :]     # [2100,84]
        got = decode(raw)                                                       # [84,2100] 像素座標
        conf = ref[4:].max(0) > 0.25        # 只比有意義的框（低分框的位置不重要）
        if conf.any():
            worst_box = max(worst_box, float(np.abs(got[:4, conf] - ref[:4, conf]).max()))
        worst_cls = max(worst_cls, float(np.abs(got[4:] - ref[4:]).max()))
    print(f"驗證（{len(imgs)} 張）：框最大差 {worst_box:.2f} px，分數最大差 {worst_cls:.4f}")
    # 門檻和現在 OpenCL 用的 FP16 模型同一級（COCO128 128 張：框最大差 3.2 px、分數最大差 0.117，兩者一樣）
    if worst_box > 4 or worst_cls > 0.15:
        raise SystemExit("OpenGL 版和 PyTorch 結果不一致，停止")

    bad = batch_problems(out) + gl_problems(out)
    if bad:
        raise SystemExit(f"OpenGL 版有手機 GPU 不支援的運算：{bad[:5]}")

    ASSETS.mkdir(parents=True, exist_ok=True)
    (ASSETS / OUT_NAME).write_bytes(out.read_bytes())
    print("copied", OUT_NAME, out.stat().st_size // 1024, "KB")


def decode(raw):
    """[2100,84]（距離＋分數）→ ultralytics 原本的 [84,2100]（cx,cy,w,h 像素＋分數）。App 端做一樣的事。"""
    out = np.zeros((84, raw.shape[0]), np.float32)
    i = 0
    for s in STRIDES:
        g = IMGSZ // s
        ys, xs = np.mgrid[0:g, 0:g]
        ax, ay = xs.ravel() + 0.5, ys.ravel() + 0.5
        n = g * g
        l, t, r, b = raw[i:i + n, 0], raw[i:i + n, 1], raw[i:i + n, 2], raw[i:i + n, 3]
        out[0, i:i + n] = (ax + (r - l) / 2) * s
        out[1, i:i + n] = (ay + (b - t) / 2) * s
        out[2, i:i + n] = (l + r) * s
        out[3, i:i + n] = (t + b) * s
        i += n
    out[4:] = raw[:, 4:].T
    return out


if __name__ == "__main__":
    main()
