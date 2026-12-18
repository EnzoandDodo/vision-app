"""建立微調資料集（YOLO 格式）。

每張訓練圖的標籤：
- 6 個目標類別：人工確認過（有/沒有）→ 用 Open Images 人工標註框；
  沒確認過 → 用老師模型 YOLO11l 的預測（conf≥0.5）
- 其他 74 類：用老師模型的預測（conf≥0.4），避免小模型「忘記」它們
"""
import json, os, random
from pathlib import Path
from ultralytics import YOLO
from ultralytics.utils import YAML
TARGETS = {43, 76, 42, 44, 15, 16}
root = Path("ds"); items = json.load(open("train.json"))
cache = Path("teacher.json")
if cache.exists():
    teacher = json.load(open(cache))
else:
    model = YOLO("../model/yolo11l.pt"); teacher = {}
    for k in range(0, len(items), 16):
        batch = items[k:k+16]
        for it, r in zip(batch, model.predict([f"img_train/{i['id']}.jpg" for i in batch],
                                              imgsz=640, conf=0.4, verbose=False)):
            b = r.boxes
            teacher[it["id"]] = list(zip(b.cls.int().tolist(), b.conf.tolist(), b.xyxyn.tolist()))
        if k % 800 == 0: print("teacher", k, "/", len(items), flush=True)
    json.dump(teacher, open(cache, "w"))

rng = random.Random(0); ids = [it["id"] for it in items]; rng.shuffle(ids)
val = set(ids[:300])
stats = {"gt": 0, "teacher_target": 0, "teacher_other": 0}
for split in ["train", "val"]:
    (root / "images" / split).mkdir(parents=True, exist_ok=True)
    (root / "labels" / split).mkdir(parents=True, exist_ok=True)
for it in items:
    split = "val" if it["id"] in val else "train"
    known = set(it["pos"]) | set(it["neg"])
    rows = []
    for c, x1, y1, x2, y2 in it["boxes"]:
        rows.append((c, x1, y1, x2, y2)); stats["gt"] += 1
    for c, conf, (x1, y1, x2, y2) in teacher[it["id"]]:
        if c in TARGETS:
            if c in known or conf < 0.5: continue
            stats["teacher_target"] += 1
        else:
            stats["teacher_other"] += 1
        rows.append((c, x1, y1, x2, y2))
    img = root / "images" / split / f"{it['id']}.jpg"
    if not img.exists(): os.symlink(Path(f"img_train/{it['id']}.jpg").resolve(), img)
    with open(root / "labels" / split / f"{it['id']}.txt", "w") as f:
        for c, x1, y1, x2, y2 in rows:
            f.write(f"{c} {(x1+x2)/2:.6f} {(y1+y2)/2:.6f} {x2-x1:.6f} {y2-y1:.6f}\n")
names = YAML.load("../model/v311/lib/python3.11/site-packages/ultralytics/cfg/datasets/coco.yaml")["names"]
YAML.save("ds.yaml", {"path": str(root.resolve()), "train": "images/train", "val": "images/val", "names": names})
print("labels:", stats)
