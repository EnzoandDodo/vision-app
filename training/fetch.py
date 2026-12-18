import json, sys, io, os, urllib.request
from concurrent.futures import ThreadPoolExecutor
from PIL import Image
lst, out = sys.argv[1], sys.argv[2]
os.makedirs(out, exist_ok=True)
items = json.load(open(lst))
def get(it):
    dst = f"{out}/{it['id']}.jpg"
    if os.path.exists(dst): return True
    url = f"https://open-images-dataset.s3.amazonaws.com/{it['split']}/{it['id']}.jpg"
    for _ in range(3):
        try:
            data = urllib.request.urlopen(url, timeout=30).read()
            im = Image.open(io.BytesIO(data)).convert("RGB")
            im.thumbnail((640, 640))
            im.save(dst, quality=92)
            return True
        except Exception as e:
            err = e
    print("FAIL", it["id"], err, flush=True); return False
with ThreadPoolExecutor(24) as ex:
    ok = sum(ex.map(get, items))
print(lst, ok, "/", len(items))
