"""CLAP 開放詞彙聲音辨識（網頁版、電腦用）：LAION larger_clap_general（Apache-2.0），用 Xenova 轉好的 ONNX。

產生（放在 scripts/clap_out/，export_web_models.py 會複製到 web/models/）：
  clap_audio.onnx   輸入 waveform [1,480000]（48 kHz、10 秒，-1～1；短的聲音要先重複補滿）
                    → 內含前處理（Hann 窗 STFT 1024/480 → 64 個 slaney mel → dB），和 HuggingFace
                      ClapFeatureExtractor 的結果比對過 → 輸出 audio_embeds [1,512]（還沒正規化）
                    權重存 FP16（前處理的 DFT 係數保持 FP32），計算是 FP32
  clap_vocab.json/.bin  clap_prompts.json 每個描述的文字特徵（已正規化，float32 N×512）
  clap_text.onnx    文字模型（int8 量化版），給電腦上「自己輸入英文描述」用；輸入 input_ids（RoBERTa BPE）
  clap_bpe.json     文字斷詞用的詞表和合併規則（網頁用 JS 斷詞，和 tokenizers 套件比對過）
"""
import hashlib
import json
import shutil
import urllib.request
from pathlib import Path

import numpy as np
import onnx
from onnx import helper, numpy_helper, TensorProto
import onnxruntime as ort

from onnx_fp16 import fp16_weights

ROOT = Path(__file__).resolve().parent
WORK = ROOT / "clap_work"
OUT = ROOT / "clap_out"
REPO = "Xenova/larger_clap_general"
REV = "d78c3994912c441f0151a5cc44d86f6b7bf4c861"
FILES = {
    "onnx/audio_model.onnx": "6192254e7f5c9a921dfd095105216c31ef70f508f910f3b926b7fc373b41f770",
    "onnx/text_model.onnx": "386413c758300d8f2be107b9fefbc049945b1b1b302938b01039af0ad4984595",
    "onnx/text_model_quantized.onnx": "045614ce697750cf8876cb965ebfad3ef2d0ae7900dda897d7569f7be86521cd",
    "tokenizer.json": "dc239041d98de27ffc3975473a1a23e3db4c937b23c138c38bbc66588bd247e5",
    "vocab.json": "ed19656ea1707df69134c4af35c8ceda2cc9860bf2c3495026153a133670ab5e",
    "merges.txt": "1ce1664773c50f3e0cc8842619a93edc4624525b728b188a9e0be33b7726adc5",
    "preprocessor_config.json": "9739f58296aa6f9ac18008fd0150fb2649bc554985fbde86d0a4041c882ac753",
}
SR, N_FFT, HOP, N_MELS, SAMPLES = 48000, 1024, 480, 64, 480000
FRAMES = 1 + SAMPLES // HOP          # 1001


def fetch():
    WORK.mkdir(exist_ok=True)
    for name, sha in FILES.items():
        dst = WORK / name
        if not (dst.exists() and hashlib.sha256(dst.read_bytes()).hexdigest() == sha):
            dst.parent.mkdir(parents=True, exist_ok=True)
            urllib.request.urlretrieve(f"https://huggingface.co/{REPO}/resolve/{REV}/{name}", dst)
            got = hashlib.sha256(dst.read_bytes()).hexdigest()
            if got != sha:
                dst.unlink()
                raise SystemExit(f"{name} SHA-256 不符：{got}")
        print("ok", name)


def _slaney_mel() -> np.ndarray:
    # 和 transformers 的 ClapFeatureExtractor.mel_filters_slaney 同一個呼叫（那個類別要 PyTorch 才能建立，這裡直接用）
    from transformers.audio_utils import mel_filter_bank
    cfg = json.loads((WORK / "preprocessor_config.json").read_text())
    assert cfg["truncation"] == "rand_trunc" and cfg["padding"] == "repeatpad", cfg
    return mel_filter_bank(num_frequency_bins=N_FFT // 2 + 1, num_mel_filters=N_MELS, min_frequency=cfg["frequency_min"],
                           max_frequency=cfg["frequency_max"], sampling_rate=SR, norm="slaney", mel_scale="slaney")


def reference_features(wave: np.ndarray) -> np.ndarray:
    """HuggingFace 的前處理（當作標準答案）：ClapFeatureExtractor._np_extract_fbank_features(wave, mel_filters_slaney)"""
    from transformers.audio_utils import spectrogram, window_function
    m = spectrogram(wave, window_function(N_FFT, "hann"), frame_length=N_FFT, hop_length=HOP, power=2.0,
                    mel_filters=_slaney_mel(), log_mel="dB").T
    return m[None, None].astype(np.float32)


def frontend() -> onnx.ModelProto:
    """waveform [1,480000] → input_features [1,1,1001,64]，和 ClapFeatureExtractor（rand_trunc：slaney mel）相同"""
    mel = _slaney_mel().astype(np.float32)                      # (513, 64)
    assert mel.shape == (N_FFT // 2 + 1, N_MELS), mel.shape
    n = np.arange(N_FFT)
    win = 0.5 - 0.5 * np.cos(2 * np.pi * n / N_FFT)             # periodic Hann（和 transformers window_function 相同）
    k = np.arange(N_FFT // 2 + 1)[:, None]
    ang = 2 * np.pi * k * n[None, :] / N_FFT
    w = np.concatenate([win * np.cos(ang), -win * np.sin(ang)]).astype(np.float32)[:, None, :]   # (1026,1,1024)
    inits = [
        numpy_helper.from_array(w, "fe_dft"),
        numpy_helper.from_array(mel, "fe_mel"),
        numpy_helper.from_array(np.array([0, N_FFT // 2, 0, N_FFT // 2], np.int64), "fe_pads"),
        numpy_helper.from_array(np.array([1e-10], np.float32), "fe_floor"),
        numpy_helper.from_array(np.array([10 / np.log(10)], np.float32), "fe_db"),
        numpy_helper.from_array(np.array([N_FFT // 2 + 1, N_FFT // 2 + 1], np.int64), "fe_split"),
    ]
    nodes = [
        helper.make_node("Pad", ["waveform", "fe_pads"], ["fe_p"], mode="reflect"),            # center=True
        helper.make_node("Unsqueeze", ["fe_p"], ["fe_u"], axes=[1]),
        helper.make_node("Conv", ["fe_u", "fe_dft"], ["fe_c"], strides=[HOP]),                  # [1,1026,1001]
        helper.make_node("Split", ["fe_c"], ["fe_re", "fe_im"], axis=1, split=[N_FFT // 2 + 1] * 2),
        helper.make_node("Mul", ["fe_re", "fe_re"], ["fe_re2"]),
        helper.make_node("Mul", ["fe_im", "fe_im"], ["fe_im2"]),
        helper.make_node("Add", ["fe_re2", "fe_im2"], ["fe_pow"]),                              # |X|²
        helper.make_node("Transpose", ["fe_pow"], ["fe_t"], perm=[0, 2, 1]),                   # [1,1001,513]
        helper.make_node("MatMul", ["fe_t", "fe_mel"], ["fe_m"]),                               # [1,1001,64]
        helper.make_node("Max", ["fe_m", "fe_floor"], ["fe_mx"]),
        helper.make_node("Log", ["fe_mx"], ["fe_ln"]),
        helper.make_node("Mul", ["fe_ln", "fe_db"], ["fe_dbv"]),                                # 10·log10
        helper.make_node("Unsqueeze", ["fe_dbv"], ["input_features"], axes=[1]),
    ]
    inits = [i for i in inits if i.name != "fe_split"]
    g = helper.make_graph(nodes, "clap_frontend",
                          [helper.make_tensor_value_info("waveform", TensorProto.FLOAT, [1, SAMPLES])],
                          [helper.make_tensor_value_info("input_features", TensorProto.FLOAT, [1, 1, FRAMES, N_MELS])],
                          inits)
    m = helper.make_model(g, opset_imports=[helper.make_opsetid("", 11)])
    m.ir_version = 6
    onnx.checker.check_model(m)
    return m


def check_wave() -> np.ndarray:
    """網頁用來驗證 GPU 結果的固定波形（JS 用同一個公式產生）"""
    t = np.arange(SAMPLES, dtype=np.float64) / SR
    x = 0.3 * np.sin(2 * np.pi * 440 * t) + 0.2 * np.sin(2 * np.pi * 1234.5 * t) * (np.sin(2 * np.pi * 0.7 * t) > 0)
    return x.astype(np.float32)


def test_waves(rng) -> list[np.ndarray]:
    t = np.arange(SAMPLES) / SR
    return [
        (0.1 * rng.standard_normal(SAMPLES)).astype(np.float32),
        (0.4 * np.sin(2 * np.pi * 440 * t) * (t % 1 < 0.3) + 0.02 * rng.standard_normal(SAMPLES)).astype(np.float32),
        (0.3 * np.sin(2 * np.pi * np.cumsum(800 + 600 * np.sin(2 * np.pi * 0.4 * t)) / SR)).astype(np.float32),
    ]


def audio_model():
    rng = np.random.default_rng(0)
    fe = frontend()
    sf = ort.InferenceSession(fe.SerializeToString(), providers=["CPUExecutionProvider"])
    for wv in test_waves(rng):
        ref = reference_features(wv)
        got = sf.run(None, {"waveform": wv[None]})[0]
        assert got.shape == ref.shape, (got.shape, ref.shape)
        diff = np.abs(got - ref)
        # 極小的能量（-80 dB 以下，接近 FP32 的精度極限）會有一點點差，不影響結果
        loud = ref > -80
        print(f"前處理 vs ClapFeatureExtractor：-80 dB 以上最大差 {diff[loud].max():.4f} dB、全部平均 {diff.mean():.5f} dB")
        if diff[loud].max() > 0.05 or diff.mean() > 0.01:
            raise SystemExit("前處理和 HuggingFace 不一致")

    # 固定輸入大小、簡化圖（Xenova 的圖有很多動態形狀運算）
    src = onnx.load(str(WORK / "onnx/audio_model.onnx"))
    inp = src.graph.input[0]
    for d, v in zip(inp.type.tensor_type.shape.dim, [1, 1, FRAMES, N_MELS]):
        d.ClearField("dim_param"); d.dim_value = v
    fixed = WORK / "audio_fixed.onnx"
    onnx.save(src, str(fixed))
    import onnxslim
    slim = onnxslim.slim(str(fixed))
    print("簡化後節點數", len(src.graph.node), "→", len(slim.graph.node))
    merged = onnx.compose.merge_models(fe, slim, io_map=[("input_features", "input_features")])
    full = WORK / "clap_audio_fp32.onnx"
    onnx.save(merged, str(full))
    OUT.mkdir(exist_ok=True)
    fp16_weights(full, OUT / "clap_audio.onnx", skip_prefix="fe_")

    # 驗證：（波形 → 我們的模型 FP16 權重）vs（HuggingFace 前處理 → 原本的 FP32 模型）
    ref_s = ort.InferenceSession(str(WORK / "onnx/audio_model.onnx"), providers=["CPUExecutionProvider"])
    new_s = ort.InferenceSession(str(OUT / "clap_audio.onnx"), providers=["CPUExecutionProvider"])
    for wv in test_waves(rng):
        a = ref_s.run(None, {"input_features": reference_features(wv)})[0][0]
        b = new_s.run(None, {"waveform": wv[None]})[0][0]
        cos = float(a @ b / np.linalg.norm(a) / np.linalg.norm(b))
        print(f"clap_audio（FP16 權重、含前處理）vs 原本：cos {cos:.5f}")
        if cos < 0.999:
            raise SystemExit("clap_audio 和原本差太多")
    print("clap_audio.onnx", (OUT / "clap_audio.onnx").stat().st_size // 1_000_000, "MB")
    e = new_s.run(None, {"waveform": check_wave()[None]})[0][0]
    (WORK / "check.json").write_text(json.dumps([round(float(v), 6) for v in e]))


def text_features():
    from tokenizers import Tokenizer
    tok = Tokenizer.from_file(str(WORK / "tokenizer.json"))
    items = json.loads((ROOT / "clap_prompts.json").read_text())["items"]
    s32 = ort.InferenceSession(str(WORK / "onnx/text_model.onnx"), providers=["CPUExecutionProvider"])
    s8 = ort.InferenceSession(str(WORK / "onnx/text_model_quantized.onnx"), providers=["CPUExecutionProvider"])
    vecs, cos8 = [], []
    for it in items:
        ids = np.array([tok.encode(it[1]).ids], np.int64)
        v = s32.run(None, {"input_ids": ids})[0][0]
        q = s8.run(None, {"input_ids": ids})[0][0]
        v = v / np.linalg.norm(v)
        cos8.append(float(v @ q / np.linalg.norm(q)))
        vecs.append(v.astype(np.float32))
    print(f"文字模型 int8 vs FP32：cos 平均 {np.mean(cos8):.4f}、最低 {np.min(cos8):.4f}")
    if np.min(cos8) < 0.95:
        raise SystemExit("int8 文字模型差太多")
    OUT.mkdir(exist_ok=True)
    np.stack(vecs).tofile(OUT / "clap_vocab.bin")
    (OUT / "clap_vocab.json").write_text(json.dumps({
        "dim": 512,
        "names": [it[0] for it in items],
        "prompts": [it[1] for it in items],
        "background": [bool(it[2]) if len(it) > 2 else False for it in items],
        "check": json.loads((WORK / "check.json").read_text()),   # check_wave() 的結果（沒正規化）
    }, ensure_ascii=False))
    shutil.copy(WORK / "onnx/text_model_quantized.onnx", OUT / "clap_text.onnx")
    # 網頁斷詞用：詞表 + 合併規則（RoBERTa byte-level BPE）
    vocab = json.loads((WORK / "vocab.json").read_text())
    merges = [l for l in (WORK / "merges.txt").read_text().split("\n")[1:] if l.strip()]
    (OUT / "clap_bpe.json").write_text(json.dumps({"vocab": vocab, "merges": merges}, ensure_ascii=False))
    # 比對用：網頁的 JS 斷詞要和 tokenizers 一樣（web/tools/test_bpe.mjs 會讀，CI 檢查）
    samples = [it[1] for it in items] + ["Tapping on a GLASS window!!", "dog's bark, 2 times", "café  noise"]
    (WORK / "bpe_samples.json").write_text(json.dumps([[s, tok.encode(s).ids] for s in samples], ensure_ascii=False))
    print("詞彙", len(items), "個")


if __name__ == "__main__":
    shutil.rmtree(OUT, ignore_errors=True)
    fetch()
    audio_model()
    text_features()
