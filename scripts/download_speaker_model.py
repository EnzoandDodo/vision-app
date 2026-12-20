"""聲紋（認出是誰在說話，全部在裝置上）用的模型：

- 3D-Speaker CAM++ 中文（阿里巴巴通義實驗室，Apache-2.0；sherpa-onnx 轉好的 ONNX，約 28 MB）
  一句話 → 192 維聲紋；和登記家人的聲紋比 cosine 相似度
  Android 不放進 APK：第一次用時從 GitHub 下載（檢查 SHA-256）；網頁版放在網站上

驗證：用 sherpa-onnx（Android 實際用的程式庫，同一個版本 1.12.40）算測試音檔的聲紋，再用這裡的 numpy 版前處理
（網頁版照這個寫：Kaldi fbank 80 維、樣本不乘 32768、每一維減掉整句的平均）跑同一個 ONNX，兩邊要幾乎一樣；
也檢查同一個人前後半句比較像、不同人比較不像。輸出：
  spk_out/（給網頁版）：speaker.onnx、speaker_check.json（網頁版載入時自我檢查用）
"""
import hashlib
import json
import shutil
import sys
import urllib.request
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
from download_asr_models import mel_banks, fetch as fetch_asr  # noqa: E402

WORK = HERE / "spk_work"
OUT = HERE / "spk_out"
URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"
SHA = "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25"
SIZE = 28_281_139


def fetch():
    p = WORK / "campplus.onnx"
    if not p.exists():
        WORK.mkdir(exist_ok=True)
        print("下載聲紋模型")
        req = urllib.request.Request(URL, headers={"User-Agent": "vision-app-build"})
        with urllib.request.urlopen(req) as r, open(str(p) + ".tmp", "wb") as f:
            shutil.copyfileobj(r, f)
        Path(str(p) + ".tmp").rename(p)
    h = hashlib.sha256(p.read_bytes()).hexdigest()
    assert h == SHA, f"聲紋模型 SHA-256 不符：{h}"
    assert p.stat().st_size == SIZE
    return p


def read_wav(p):
    import wave
    with wave.open(str(p)) as w:
        assert w.getframerate() == 16000 and w.getnchannels() == 1 and w.getsampwidth() == 2
        return np.frombuffer(w.readframes(w.getnframes()), np.int16).astype(np.float32) / 32768


def features(wave):
    """和 sherpa-onnx 的聲紋前處理相同（kaldi-native-fbank 預設值，和字幕的 SenseVoice 不一樣）：
    16 kHz、25 ms／10 ms、80 個 mel（20～7600 Hz）、Povey 窗、預強調 0.97、去直流、snip_edges=false（頭尾鏡像補）、
    樣本不乘 32768（normalize_samples=1）、FFT 512、功率譜、log（下限 FLT_EPSILON）；最後每一維減掉整句平均"""
    x = wave.astype(np.float64)
    fl, fs = 400, 160
    n = (len(x) + fs // 2) // fs
    if n <= 0:
        return np.zeros((0, 80), np.float32)
    idx = np.arange(n)[:, None] * fs + fs // 2 - fl // 2 + np.arange(fl)[None]
    idx = np.where(idx < 0, -idx - 1, idx)
    idx = np.where(idx >= len(x), 2 * len(x) - idx - 1, idx)
    fr = x[idx]
    fr = fr - fr.mean(1, keepdims=True)
    fr = np.concatenate([fr[:, :1] - 0.97 * fr[:, :1], fr[:, 1:] - 0.97 * fr[:, :-1]], 1)
    win = (0.5 - 0.5 * np.cos(2 * np.pi * np.arange(fl) / (fl - 1))) ** 0.85
    spec = np.abs(np.fft.rfft(fr * win, 512)) ** 2
    f = np.log(np.maximum(spec @ mel_banks(512, 80, high=-400.0).T, np.finfo(np.float32).eps))
    return (f - f.mean(0, keepdims=True)).astype(np.float32)


def embed_numpy(sess, wave):
    return sess.run(None, {"x": features(wave)[None]})[0][0]


def cos(a, b):
    return float(np.dot(a, b) / np.linalg.norm(a) / np.linalg.norm(b))


def main():
    import onnxruntime as ort
    import sherpa_onnx
    model = fetch()
    wavs = {n: read_wav(fetch_asr(n)) for n in ["zh.wav", "en.wav", "yue.wav"]}
    tests = {}
    for n, w in wavs.items():
        h = len(w) // 2
        tests[n + "_a"] = w[:h]
        tests[n + "_b"] = w[h:]

    ex = sherpa_onnx.SpeakerEmbeddingExtractor(sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=str(model), num_threads=1))
    sess = ort.InferenceSession(str(model), providers=["CPUExecutionProvider"])
    ref, mine = {}, {}
    for n, w in tests.items():
        s = ex.create_stream()
        s.accept_waveform(16000, w)
        s.input_finished()
        ref[n] = np.array(ex.compute(s), np.float32)
        mine[n] = embed_numpy(sess, w)
        c = cos(ref[n], mine[n])
        print(f"{n}: {len(w) / 16000:.1f} 秒，sherpa 和 numpy 相似度 {c:.6f}")
        assert c > 0.9999, f"{n} 前處理和 sherpa-onnx 不一樣"
    same = [cos(mine[f"{n}_a"], mine[f"{n}_b"]) for n in wavs]
    diff = [cos(mine[f"{a}_a"], mine[f"{b}_a"]) for a in wavs for b in wavs if a < b]
    print("同一個人：", [round(x, 3) for x in same], "不同人：", [round(x, 3) for x in diff])
    assert min(same) > max(diff), "同一個人應該比不同人像"

    OUT.mkdir(exist_ok=True)
    shutil.copy(model, OUT / "speaker.onnx")
    # 網頁版自我檢查：zh 前半句的樣本（取 2 秒）和 sherpa 算出的聲紋
    w = tests["zh.wav_a"][:32000]
    s = ex.create_stream(); s.accept_waveform(16000, w); s.input_finished()
    (OUT / "speaker_check.json").write_text(json.dumps({
        "samples": [round(float(x), 5) for x in w],
        "embedding": [round(float(x), 5) for x in ex.compute(s)],
    }))
    print("輸出", OUT)


if __name__ == "__main__":
    main()
