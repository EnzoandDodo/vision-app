"""在 Open Images 測試集上評估 6 個目標類別。

依 Open Images 規則：類別 c 只在「確認有 c」或「確認沒有 c」的圖上計分，
沒確認過的圖上預測 c 不算錯（因為可能真的有、只是沒標）。
輸出：AP50、App 門檻 0.35 下的召回率/精確率、以及混淆表（GT 被預測成什麼）。
用法：evaluate.py <模型> [imgsz]
"""
import json, sys
import numpy as np
from ultralytics import YOLO
NAMES = {43: "刀", 76: "剪刀", 42: "叉子", 44: "湯匙", 15: "貓", 16: "狗"}
TARGETS = list(NAMES)
model_path = sys.argv[1]; imgsz = int(sys.argv[2]) if len(sys.argv) > 2 else 320
items = json.load(open("eval.json"))
model = YOLO(model_path, task="detect")

def iou(a, b):
    ix = max(0, min(a[2], b[2]) - max(a[0], b[0])); iy = max(0, min(a[3], b[3]) - max(a[1], b[1]))
    i = ix * iy; return i / ((a[2]-a[0])*(a[3]-a[1]) + (b[2]-b[0])*(b[3]-b[1]) - i + 1e-9)

preds = {}   # id -> list of (cls, conf, box_norm)
for k in range(0, len(items), 32):
    batch = items[k:k+32]
    res = model.predict([f"img_eval/{it['id']}.jpg" for it in batch], imgsz=imgsz, conf=0.001,
                        iou=0.7, max_det=100, verbose=False)
    for it, r in zip(batch, res):
        b = r.boxes
        preds[it["id"]] = list(zip(b.cls.int().tolist(), b.conf.tolist(), b.xyxyn.tolist()))

print(f"模型 {model_path}  輸入 {imgsz}")
print(f"{'類別':<4} {'圖數':>4} {'AP50':>6} {'召回':>6} {'精確':>6} | 混淆（GT 被預測成）")
aps = []
for c in TARGETS:
    known = [it for it in items if c in it["pos"] or c in it["neg"]]
    ngt = 0; scored = []   # (conf, is_tp)
    conf_tab = {}
    for it in known:
        gts = [b[1:] for b in it["boxes"] if b[0] == c]; ngt += len(gts)
        used = [False] * len(gts)
        for cls, conf, box in sorted([p for p in preds[it["id"]] if p[0] == c], key=lambda p: -p[1]):
            best, bj = 0.5, -1
            for j, g in enumerate(gts):
                v = iou(box, g)
                if v >= best and not used[j]: best, bj = v, j
            if bj >= 0: used[bj] = True
            scored.append((conf, bj >= 0))
        # 混淆：每個 GT，看 conf≥0.35 中重疊最多的預測是哪一類
        for g in gts:
            cand = [(iou(box, g), cls) for cls, conf, box in preds[it["id"]] if conf >= 0.35]
            cand = [x for x in cand if x[0] >= 0.5]
            if not cand: key = "漏掉"
            else:
                got = c if any(cl == c for _, cl in cand) else max(cand)[1]
                key = "正確" if got == c else NAMES.get(got, f"其他({got})")
            conf_tab[key] = conf_tab.get(key, 0) + 1
    scored.sort(key=lambda x: -x[0])
    tp = np.cumsum([s[1] for s in scored]); fp = np.cumsum([not s[1] for s in scored])
    rec = tp / max(ngt, 1); prec = tp / np.maximum(tp + fp, 1)
    mprec = np.concatenate([[0], prec, [0]]); mrec = np.concatenate([[0], rec, [1]])
    for i in range(len(mprec) - 2, -1, -1): mprec[i] = max(mprec[i], mprec[i + 1])
    ap = float(np.sum((mrec[1:] - mrec[:-1]) * mprec[1:])); aps.append(ap)
    at = [s for s in scored if s[0] >= 0.35]
    r35 = sum(s[1] for s in at) / max(ngt, 1); p35 = sum(s[1] for s in at) / max(len(at), 1)
    tab = "  ".join(f"{k}{v}" for k, v in sorted(conf_tab.items(), key=lambda x: -x[1]))
    print(f"{NAMES[c]:<4} {len(known):>4} {ap:6.3f} {r35:6.3f} {p35:6.3f} | {tab}")
print(f"平均 AP50 {np.mean(aps):.3f}")
