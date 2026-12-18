"""建立 Open Images 測試集與訓練集（只看 6 個目標類別）。輸出 JSON 清單。"""
import csv, json, random
from collections import defaultdict
OI2COCO = {"/m/04ctx": 43, "/m/058qzx": 43, "/m/01lsmm": 76, "/m/0dt3t": 42,
           "/m/0cmx8": 44, "/m/01yrx": 15, "/m/0bt9lr": 16}
UTENSILS = {42, 43, 44, 76}

def load(split, bbox_file, label_file):
    imgs = defaultdict(lambda: {"boxes": [], "pos": set(), "neg": set(), "group": False, "split": split})
    with open(bbox_file) as f:
        for r in csv.DictReader(f):
            c = OI2COCO.get(r["LabelName"])
            if c is None: continue
            im = imgs[r["ImageID"]]
            if r["IsGroupOf"] == "1": im["group"] = True
            im["boxes"].append([c, float(r["XMin"]), float(r["YMin"]), float(r["XMax"]), float(r["YMax"])])
            im["pos"].add(c)
    with open(label_file) as f:
        for r in csv.DictReader(f):
            c = OI2COCO.get(r["LabelName"])
            if c is None or r["ImageID"] not in imgs: continue
            im = imgs[r["ImageID"]]
            if r["Confidence"] == "1": im["pos"].add(c)
            elif r["LabelName"] != "/m/058qzx":   # 「不是菜刀」不代表沒有刀
                im["neg"].add(c)
    # 沒有 group-of 框、且所有「已確認存在」的目標類別都有框（才算標註完整）
    return {k: v for k, v in imgs.items()
            if not v["group"] and v["pos"] <= {b[0] for b in v["boxes"]}}

rng = random.Random(0)
evalset, train = {}, {}
for split in ["validation", "test"]:
    imgs = load(split, f"{split}-bbox.csv", f"{split}-imagelabels.csv")
    ids = sorted(imgs)
    uten = [i for i in ids if imgs[i]["pos"] & UTENSILS]
    cats = [i for i in ids if 15 in imgs[i]["pos"] and not imgs[i]["pos"] & UTENSILS]
    dogs = [i for i in ids if 16 in imgs[i]["pos"] and not imgs[i]["pos"] & UTENSILS]
    pick = uten + rng.sample(cats, 125) + rng.sample(dogs, 125)
    evalset.update({i: imgs[i] for i in pick})

tr = load("train", "train-target-bbox.csv", "train-target-imagelabels.csv")
ids = sorted(tr)
scis = [i for i in ids if 76 in tr[i]["pos"]]
rng.shuffle(scis)
holdout = scis[:70]                       # 剪刀測試用，不拿來訓練
evalset.update({i: tr[i] for i in holdout})
rest = [i for i in ids if i not in set(holdout)]
uten = [i for i in rest if tr[i]["pos"] & UTENSILS]
cats = [i for i in rest if 15 in tr[i]["pos"] and not tr[i]["pos"] & UTENSILS]
dogs = [i for i in rest if 16 in tr[i]["pos"] and not tr[i]["pos"] & UTENSILS]
pick = uten + rng.sample(cats, 1200) + rng.sample(dogs, 1200)
train.update({i: tr[i] for i in pick})
assert not set(train) & set(evalset)

def dump(d, name):
    out = [{"id": k, "split": v["split"], "boxes": v["boxes"], "pos": sorted(v["pos"]), "neg": sorted(v["neg"])}
           for k, v in d.items()]
    json.dump(out, open(name, "w"))
    cnt = defaultdict(int)
    for v in d.values():
        for c in v["pos"]: cnt[c] += 1
    print(name, len(out), "images;", {c: cnt[c] for c in [43, 76, 42, 44, 15, 16]})
dump(evalset, "eval.json"); dump(train, "train.json")
