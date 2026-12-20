"""台灣腔女聲（網頁版用）：聯發科 Breeze2-VITS（從 BreezyVoice 精簡，給手機用的 VITS 模型）

- Android 不放進 APK：在「選擇聲音」選它時才從 Hugging Face 下載（BreezeVoice.kt，同一個版本、同樣的 SHA-256），用 sherpa-onnx 合成
- 網頁版放在網站上（選了才下載），用 onnxruntime-web 跑同一個 ONNX；文字 → 注音 token 的前處理照 sherpa-onnx 1.12.40
  （character-lexicon.cc、phrase-matcher.cc：最長 10 字查詞典、標點斷句、add_blank、silence_scale 0.2）寫在 web/js/tts_worker.js

驗證：noise_scale 設 0（不隨機），sherpa-onnx 和這裡的 Python 版前處理 + onnxruntime 產生的聲音要一樣；
網頁版用輸出的 tts_check.json（每句的 token）自我檢查。
輸出 tts_out/：breeze2_vits.onnx、breeze2_lexicon.txt、breeze2_tokens.txt、tts_check.json
"""
import hashlib
import json
import shutil
import urllib.request
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
WORK = HERE / "tts_work"
OUT = HERE / "tts_out"

BASE = "https://huggingface.co/MediaTek-Research/Breeze2-VITS-onnx/resolve/4592eb1dc4222707c7a6482d3df4bc263c441041/"
FILES = {
    "breeze2-vits.onnx": "13c5d190f911e8ab78db460749b5216663ea0b9497d4d4a2f35800b86fa4d6cf",
    "lexicon.txt": "fee63cb838fd0fb295292df8e42fcf5470204b4ced1f4fea8a9a01ef6cc1255e",
    "tokens.txt": "34b035b9aeb070df6188b022f29c00e0e142c7ade9f25611ced65db5e9cc8402",
}
TESTS = ["爸爸，你好", "注意，畫面上有刀。在客廳，我看到媽媽、一位陌生人、電視、沙發等", "銀行行長走在行人道上！長大了嗎？",
         "好 開始找鑰匙", "現在三點二十五分，電量百分之八十", "嗯…對—是", "她說：「好」；然後？"]


def fetch(name):
    WORK.mkdir(exist_ok=True)
    p = WORK / name
    if not p.exists():
        print("下載", name)
        urllib.request.urlretrieve(BASE + name, p)
    got = hashlib.sha256(p.read_bytes()).hexdigest()
    assert got == FILES[name], f"{name} SHA-256 不符：{got}"
    return p


# ---- 前處理（和 sherpa-onnx 1.12.40 CharacterLexicon 相同；網頁版 tts_worker.js 照這個寫）----
PUNCT = set([",", ".", "!", "?", ":", "\"", "'", "，", "。", "！", "？", "“", "”", "‘", "’"])
def load_tokens(p):
    t = {}
    for line in open(p, encoding="utf-8"):
        line = line.rstrip("\n")
        if not line: continue
        i = line.rindex(" "); t[line[:i]] = int(line[i+1:])
    for a, b in [(",", "，"), (".", "。"), ("!", "！"), ("?", "？"), (":", "："), ("\"", "“"), ("\"", "”"), ("'", "‘"), ("'", "’"), (";", "；")]:
        if a in t and b not in t: t[b] = t[a]
        if a not in t and b in t: t[a] = t[b]
    if "、" not in t and "，" in t: t["、"] = t["，"]
    if ";" not in t and "," in t: t[";"] = t[","]
    return t
def load_lex(p, tok):
    w2 = {}
    for line in open(p, encoding="utf-8"):
        parts = line.split()
        if not parts: continue
        w = parts[0].lower()
        if w in w2: continue
        ids = [tok[x] for x in parts[1:] if x in tok]   # ConvertTokensToIds：有不認得的就整個丟掉
        if len(ids) != len(parts) - 1: ids = []
        if ids: w2[w] = ids
    return w2
def isalpha_or_punct(ch):
    o = ord(ch[0]) if ch else 0
    return o < 128 and (ch[0].isalpha() or (33 <= o <= 126 and not ch[0].isalnum()))
def frontend(text, tok, w2):
    chars = [c for c in text if not c.isspace()]  # SplitUtf8：空白不留
    words = []
    for i, c in enumerate(chars):
        if i == 0: words.append(c)
        elif c == " " or c in PUNCT:
            if words[-1] == " " or words[-1] in PUNCT: continue
            words.append(c)
        else: words.append(c)
    phrases, i, n = [], 0, len(words)
    while i < n:
        w = None
        if not isalpha_or_punct(words[i]):
            end = min(i + 9, n - 1)
            while end > i:
                tw = "".join(words[i:end+1])
                if isalpha_or_punct(tw[-1]): end -= 1; continue
                if tw in w2: w = tw; i = end + 1; break
                end -= 1
        if w is None: w = words[i]; i += 1
        phrases.append(w)
    sents, cur = [], []
    def ids_of(w):
        if w in w2: return w2[w]
        if w in tok: return [tok[w]]
        out = []
        for c in w:
            if c in w2: out += ids_of(c)
        return out
    for w in phrases:
        ids = ids_of(w)
        if not ids: continue
        cur += ids
        if w in PUNCT: sents.append(cur); cur = []
    if cur: sents.append(cur)
    return sents
def add_blank(x):
    out = [0] * (2 * len(x) + 1)
    for i, v in enumerate(x): out[2*i+1] = v
    return out
def scale_silence(s, sr, scale=0.2):
    th = int(sr * 0.2); iv = []; last = -1; n = len(s)
    for i in range(n):
        if abs(s[i]) <= 0.01:
            if last == -1: last = i
            continue
        if last != -1 and i - last < th: last = -1; continue
        if last != -1: iv.append((last, i)); last = -1
    if last != -1 and n - last > th: iv.append((last, n))
    if not iv: return s
    out = []; i = 0
    for a, b in iv:
        out.append(s[i:a]); i = b; out.append(s[a:a + int((b - a) * scale)])
    out.append(s[i:])
    return np.concatenate(out)


def synth(sess, ids):
    x = np.array([add_blank(ids)], dtype=np.int64)
    y = sess.run(None, {"x": x, "x_length": np.array([x.shape[1]], dtype=np.int64),
                        "noise_scale": np.array([0.0], dtype=np.float32), "length_scale": np.array([1.0], dtype=np.float32),
                        "noise_scale_w": np.array([0.0], dtype=np.float32), "sid": np.array([0], dtype=np.int64)})[0]
    return scale_silence(y.reshape(-1), 22050)


def main():
    import onnxruntime as ort
    import sherpa_onnx

    model, lex, tokf = fetch("breeze2-vits.onnx"), fetch("lexicon.txt"), fetch("tokens.txt")
    tok = load_tokens(tokf)
    w2 = load_lex(lex, tok)
    sess = ort.InferenceSession(str(model), providers=["CPUExecutionProvider"])
    meta = sess.get_modelmeta().custom_metadata_map
    assert meta.get("sample_rate") == "22050" and meta.get("add_blank") == "1", meta
    tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(
        model=sherpa_onnx.OfflineTtsModelConfig(vits=sherpa_onnx.OfflineTtsVitsModelConfig(
            model=str(model), lexicon=str(lex), tokens=str(tokf), noise_scale=0.0, noise_scale_w=0.0), num_threads=2),
        max_num_sentences=1))
    check = []
    for text in TESTS:
        ref = np.array(tts.generate(text, sid=0, speed=1.0).samples)
        sents = frontend(text, tok, w2)
        mine = np.concatenate([synth(sess, s) for s in sents])
        diff = float(np.abs(ref - mine).max()) if len(ref) == len(mine) else None
        print(f"  {text}：sherpa {len(ref)}、Python {len(mine)} 個樣本，最大差 {diff}")
        assert diff is not None and diff < 1e-3, "前處理和 sherpa-onnx 結果不同"
        check.append({"text": text, "sentences": sents})

    OUT.mkdir(exist_ok=True)
    shutil.copy(model, OUT / "breeze2_vits.onnx")
    shutil.copy(lex, OUT / "breeze2_lexicon.txt")
    shutil.copy(tokf, OUT / "breeze2_tokens.txt")
    (OUT / "tts_check.json").write_text(json.dumps(check, ensure_ascii=False))
    print("完成：台灣腔女聲", model.stat().st_size // 1_000_000, "MB")


if __name__ == "__main__":
    main()
