"""說話字幕（語音轉文字，全部在裝置上）用的檔案：

- SenseVoice-Small int8（FunAudioLLM，sherpa-onnx 轉好的 ONNX，約 240 MB；中文、英文、粵語、日文、韓文）
  Android 不放進 APK：第一次打開字幕時從 Hugging Face 下載（檢查 SHA-256）；網頁版放在網站上（打開才下載）
- Silero VAD（MIT，0.6 MB）：判斷什麼時候有人在說話，只把說話的片段交給 SenseVoice
- 簡體 → 臺灣正體對照表（OpenCC，Apache-2.0）：SenseVoice 輸出簡體字

驗證：用 sherpa-onnx（Android 實際用的程式庫，同一個版本 1.12.40）辨識測試音檔，再用這裡的 numpy 版前處理（網頁版照這個寫）
跑同一個 ONNX，兩邊文字要一樣。輸出：
  app/src/main/assets/asr_vad.onnx、asr_s2tw.json
  asr_out/（給網頁版）：sense_voice.onnx、asr_tokens.txt、asr_vad.onnx、asr_s2tw.json、asr_check.json
"""
import hashlib
import json
import shutil
import urllib.request
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
WORK = HERE / "asr_work"
OUT = HERE / "asr_out"
ASSETS = HERE.parent / "app" / "src" / "main" / "assets"

SV = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/"
OPENCC = "https://raw.githubusercontent.com/BYVoid/OpenCC/556ed22496d650bd0b13b6c163be9814637970ae/data/dictionary/"
FILES = {
    "model.int8.onnx": (SV + "model.int8.onnx", "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
    "tokens.txt": (SV + "tokens.txt", "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"),
    "zh.wav": (SV + "test_wavs/zh.wav", None),
    "en.wav": (SV + "test_wavs/en.wav", None),
    "yue.wav": (SV + "test_wavs/yue.wav", None),
    "silero_vad.onnx": ("https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
                        "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"),
    **{f: (OPENCC + f, None) for f in ["STCharacters.txt", "STPhrases.txt", "TWVariants.txt",
                                        "TWPhrasesIT.txt", "TWPhrasesName.txt", "TWPhrasesOther.txt"]},
}


def fetch(name):
    url, sha = FILES[name]
    p = WORK / name
    if not p.exists():
        WORK.mkdir(exist_ok=True)
        print("下載", name)
        req = urllib.request.Request(url, headers={"User-Agent": "vision-app-build"})
        with urllib.request.urlopen(req) as r, open(str(p) + ".tmp", "wb") as f:
            shutil.copyfileobj(r, f)
        Path(str(p) + ".tmp").rename(p)
    if sha:
        h = hashlib.sha256(p.read_bytes()).hexdigest()
        assert h == sha, f"{name} SHA-256 不符：{h}"
    return p


# ---------------- 簡體 → 臺灣正體 ----------------
def load_dict(*names):
    d = {}
    for n in names:
        for line in fetch(n).read_text(encoding="utf-8").splitlines():
            if "\t" not in line:
                continue
            k, v = line.split("\t", 1)
            d.setdefault(k, v.split(" ")[0])
    return d


def build_s2tw():
    st = load_dict("STPhrases.txt", "STCharacters.txt")
    tw = load_dict("TWPhrasesIT.txt", "TWPhrasesName.txt", "TWPhrasesOther.txt", "TWVariants.txt")
    st = {k: v for k, v in st.items() if k != v}
    tw = {k: v for k, v in tw.items() if k != v}
    return {"st": st, "tw": tw, "stMax": max(map(len, st)), "twMax": max(map(len, tw))}


def convert(text, d):
    """最長詞優先：先簡→繁，再換成臺灣用詞（網頁版、Android 用同樣的做法）"""
    for table, mx in ((d["st"], d["stMax"]), (d["tw"], d["twMax"])):
        out, i = [], 0
        while i < len(text):
            for n in range(min(mx, len(text) - i), 0, -1):
                w = text[i:i + n]
                if w in table:
                    out.append(table[w]); i += n
                    break
            else:
                out.append(text[i]); i += 1
        text = "".join(out)
    return text


# ---------------- 前處理（和 sherpa-onnx 的 SenseVoice 設定相同） ----------------
def fbank(wave):
    """Kaldi fbank：16 kHz、25 ms／10 ms、80 個 mel、Hamming 窗、預強調 0.97、去直流、snip_edges、
    樣本先乘 32768（模型 normalize_samples=0）、FFT 512、功率譜、log（下限 FLT_EPSILON）"""
    x = wave.astype(np.float64) * 32768
    fl, fs, nfft, nmel = 400, 160, 512, 80
    n = 1 + (len(x) - fl) // fs
    if n <= 0:
        return np.zeros((0, nmel), np.float32)
    frames = np.stack([x[i * fs:i * fs + fl] for i in range(n)])
    frames = frames - frames.mean(1, keepdims=True)
    frames = np.concatenate([frames[:, :1] - 0.97 * frames[:, :1], frames[:, 1:] - 0.97 * frames[:, :-1]], 1)
    win = 0.54 - 0.46 * np.cos(2 * np.pi * np.arange(fl) / (fl - 1))
    frames = frames * win
    spec = np.abs(np.fft.rfft(frames, nfft)) ** 2
    return np.log(np.maximum(spec @ mel_banks(nfft, nmel).T, np.finfo(np.float32).eps)).astype(np.float32)


def mel_banks(nfft=512, nmel=80, sr=16000, low=20.0, high=0.0):
    mel = lambda f: 1127.0 * np.log(1 + f / 700.0)
    high = sr / 2 + high if high <= 0 else high
    lo, hi = mel(low), mel(high)
    delta = (hi - lo) / (nmel + 1)
    fft_mel = mel(np.arange(nfft // 2 + 1) * sr / nfft)
    b = np.zeros((nmel, nfft // 2 + 1))
    for m in range(nmel):
        l, c, r = lo + m * delta, lo + (m + 1) * delta, lo + (m + 2) * delta
        up = (fft_mel - l) / (c - l)
        down = (r - fft_mel) / (r - c)
        b[m] = np.maximum(0, np.minimum(up, down)) * ((fft_mel > l) & (fft_mel < r))
    b[:, -1] = 0   # Kaldi 只用到 nfft/2 之前的點
    return b


def lfr(f, m=7, n=6):
    """低幀率：每 6 幀取一次、把連續 7 幀接起來（560 維）。和 sherpa-onnx 1.12 相同（不在前面補幀）；
    sherpa-onnx 2.x 改成前面補 3 幀，實測測試音檔中文、英文、日文各錯一個字，所以不用"""
    k = (len(f) - m) // n + 1
    if k <= 0:
        return np.zeros((0, f.shape[1] * m), np.float32)
    return np.stack([f[i * n:i * n + m].reshape(-1) for i in range(k)]).astype(np.float32)


def recognize_numpy(sess, meta, tokens, wave):
    neg_mean = np.array(meta["neg_mean"].split(","), np.float32)
    inv_std = np.array(meta["inv_stddev"].split(","), np.float32)
    x = (lfr(fbank(wave)) + neg_mean) * inv_std
    logits = sess.run(None, {"x": x[None], "x_length": np.array([len(x)], np.int32),
                             "language": np.array([0], np.int32), "text_norm": np.array([int(meta["with_itn"])], np.int32)})[0][0]
    ids = logits.argmax(-1)
    out, prev = [], -1
    for i in ids:
        if i != prev and i != 0:
            out.append(int(i))
        prev = i
    return "".join(tokens[i] for i in out[4:]).replace("▁", " ").strip(), x


def main():
    import onnxruntime as ort
    import soundfile as sf

    d = build_s2tw()
    print(f"簡繁對照：{len(d['st'])} 條、臺灣用詞 {len(d['tw'])} 條")
    for s, want in [("开放时间早上9点至下午5点。", "開放時間早上9點至下午5點。"), ("这个软件的内存不够", "這個軟體的記憶體不夠"),
                    ("鼠标和打印机", "滑鼠和印表機")]:
        got = convert(s, d)
        print(" ", s, "→", got)
        assert got == want, (got, want)

    model, tok = fetch("model.int8.onnx"), fetch("tokens.txt")
    tokens = {}
    for line in tok.read_text(encoding="utf-8").splitlines():
        t, i = line.rsplit(" ", 1)
        tokens[int(i)] = t
    sess = ort.InferenceSession(str(model), providers=["CPUExecutionProvider"])
    meta = sess.get_modelmeta().custom_metadata_map

    import sherpa_onnx
    rec = sherpa_onnx.OfflineRecognizer.from_sense_voice(model=str(model), tokens=str(tok), use_itn=True, num_threads=2)
    check = {"meta": {k: meta[k] for k in ["neg_mean", "inv_stddev", "with_itn", "lfr_window_size", "lfr_window_shift"]}, "samples": []}
    for w in ["zh", "en", "yue"]:
        wave, sr = sf.read(str(fetch(f"{w}.wav")), dtype="float32")
        assert sr == 16000
        s = rec.create_stream(); s.accept_waveform(sr, wave); rec.decode_stream(s)
        ref = s.result.text.strip()
        mine, feats = recognize_numpy(sess, meta, tokens, wave)
        print(f"  {w}: sherpa「{ref}」 numpy「{mine}」 → {convert(mine, d)}")
        assert mine == ref, "numpy 前處理和 sherpa-onnx 結果不同"
        if w == "zh":   # 網頁版用來自我檢查：前 2 秒的特徵（前 20 列）
            check["zhFeatures"] = [round(float(v), 4) for v in feats[:20].reshape(-1)]
        check["samples"].append({"name": w, "text": ref, "tw": convert(ref, d)})

    # VAD：靜音機率要低、說話要高
    vad = ort.InferenceSession(str(fetch("silero_vad.onnx")), providers=["CPUExecutionProvider"])
    wave, _ = sf.read(str(fetch("zh.wav")), dtype="float32")
    h = np.zeros((2, 1, 64), np.float32); c = np.zeros((2, 1, 64), np.float32)
    probs = []
    for i in range(0, len(wave) - 512, 512):
        p, h, c = vad.run(None, {"x": wave[None, i:i + 512], "h": h, "c": c})
        probs.append(float(p[0, 0]))
    sil, h, c = vad.run(None, {"x": np.zeros((1, 512), np.float32), "h": np.zeros((2, 1, 64), np.float32), "c": np.zeros((2, 1, 64), np.float32)})
    print(f"  VAD：說話片段最高 {max(probs):.2f}，靜音 {float(sil[0, 0]):.3f}")
    assert max(probs) > 0.8 and float(sil[0, 0]) < 0.2

    ASSETS.mkdir(parents=True, exist_ok=True)
    js = json.dumps(d, ensure_ascii=False, separators=(",", ":"))
    (ASSETS / "asr_s2tw.json").write_text(js, encoding="utf-8")
    shutil.copy(fetch("silero_vad.onnx"), ASSETS / "asr_vad.onnx")
    OUT.mkdir(exist_ok=True)
    (OUT / "asr_s2tw.json").write_text(js, encoding="utf-8")
    shutil.copy(fetch("silero_vad.onnx"), OUT / "asr_vad.onnx")
    shutil.copy(model, OUT / "sense_voice.onnx")
    shutil.copy(tok, OUT / "asr_tokens.txt")
    (OUT / "asr_check.json").write_text(json.dumps(check, ensure_ascii=False))
    print("完成：asr_s2tw.json", len(js.encode()) // 1024, "KB")


if __name__ == "__main__":
    main()
