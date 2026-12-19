// CLAP 聲音模型在背景執行緒（Web Worker）跑：模型大（約 150 MB），在主執行緒跑會讓畫面卡住。
// 訊息：init → ready；embed（48 kHz、10 秒波形）→ 512 維特徵；text（英文描述）→ 文字特徵（已正規化）
import { fetchModel, fetchModelText, createSession, progress } from "./runtime.js";
import { BpeTokenizer } from "./bpe.js";

let audio = null, text = null, tok = null;

progress.onProgress = (got, total, label) => postMessage({ type: "progress", got, total, label });

/** 和 scripts/export_clap.py 的 check_wave() 同一個公式：驗證 GPU 算的結果對不對 */
function checkWave() {
  const x = new Float32Array(480000);
  for (let i = 0; i < x.length; i++) {
    const t = i / 48000;
    x[i] = 0.3 * Math.sin(2 * Math.PI * 440 * t) + 0.2 * Math.sin(2 * Math.PI * 1234.5 * t) * (Math.sin(2 * Math.PI * 0.7 * t) > 0 ? 1 : 0);
  }
  return x;
}

const cosine = (a, b) => {
  let d = 0, na = 0, nb = 0;
  for (let i = 0; i < a.length; i++) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; }
  return d / Math.sqrt(na * nb);
};

async function runAudio(session, wave) {
  const { ort } = await import("./runtime.js");
  const r = await session.run({ waveform: new ort.Tensor("float32", wave, [1, 480000]) });
  return r[session.outputNames[0]].data;
}

async function init({ wantGpu, check }) {
  const bytes = await fetchModel("clap_audio.onnx");
  let ep = "wasm", note = "";
  if (wantGpu && self.navigator?.gpu) {
    try {
      const s = await createSession(bytes, "webgpu");
      const t0 = performance.now();
      const e = await runAudio(s, checkWave());
      const c = cosine(e, check);
      if (c >= 0.995) { audio = s; ep = "webgpu"; note = `GPU 驗證 cos ${c.toFixed(4)}，${Math.round(performance.now() - t0)} ms`; }
      else { s.release?.(); note = `GPU 結果不對（cos ${c.toFixed(3)}），改用 CPU`; }
    } catch (e) { console.warn("CLAP WebGPU", e); note = "這台電腦的瀏覽器不能用 GPU 跑，改用 CPU"; }
  }
  if (!audio) audio = await createSession(bytes, "wasm");
  postMessage({ type: "ready", ep, note });
}

async function embedText(texts) {
  if (!text) {
    tok = new BpeTokenizer(JSON.parse(await fetchModelText("clap_bpe.json")));
    text = await createSession(await fetchModel("clap_text.onnx"), "wasm");   // int8 量化版：只能用 CPU
  }
  const { ort } = await import("./runtime.js");
  const out = [];
  for (const s of texts) {
    const ids = tok.encode(s);
    const r = await text.run({ input_ids: new ort.Tensor("int64", BigInt64Array.from(ids.map(BigInt)), [1, ids.length]) });
    const v = Float32Array.from(r[text.outputNames[0]].data);
    const n = Math.hypot(...v);
    out.push(Array.from(v, (x) => x / n));
  }
  return out;
}

onmessage = async (e) => {
  const m = e.data;
  try {
    if (m.type === "init") await init(m);
    else if (m.type === "embed") {
      const t0 = performance.now();
      const emb = await runAudio(audio, m.wave);
      postMessage({ type: "embed", id: m.id, emb: Float32Array.from(emb), ms: performance.now() - t0 });
    } else if (m.type === "text") {
      postMessage({ type: "text", id: m.id, vecs: await embedText(m.texts) });
    }
  } catch (err) {
    postMessage({ type: "error", id: m.id, message: err.message || String(err), during: m.type });
  }
};
