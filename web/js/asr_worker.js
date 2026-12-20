// 說話字幕（語音轉文字）在背景執行緒跑：和 Android 版 Captioner.kt 相同的規則
//  - 麥克風樣本（瀏覽器的取樣率）→ 16 kHz → Silero VAD（每 512 個樣本）判斷有沒有人說話
//  - 說話中每秒辨識一次目前這句（會更新），停頓 0.6 秒算一句結束
//  - SenseVoice（int8，約 240 MB）：Kaldi fbank 80 維 → 每 6 幀接 7 幀 → CMVN → CTC
//    前處理和 scripts/download_asr_models.py 的 numpy 版相同（那邊已和 sherpa-onnx 1.12.40 比對過）
//  - 簡體 → 臺灣正體（OpenCC 對照表）
// 聲音和文字都只在這台裝置：文字只傳回畫面顯示，不存。
import { fetchModel, fetchModelText, createSession, progress, ort } from "./runtime.js";
import { features as spkFeatures, normalize, identify, cos, MIN_SECONDS } from "./voiceprint.js";

const RATE = 16000, WIN = 512;
const START = 0.5, KEEP = 0.35, END_SILENCE = RATE * 0.6, PRE_ROLL = RATE * 0.5, MAX_SENTENCE = RATE * 15;
const PARTIAL_EVERY_MS = 1000, SHOW_MS = 8000;

progress.onProgress = (got, total, label) => postMessage({ type: "progress", got, total, label });

let vad = null, asr = null, tokens = null, s2tw = null, meta = null;
let vadH = new Float32Array(128), vadC = new Float32Array(128);

// ---------------- 重新取樣（串流的 windowed-sinc 低通 + 內插） ----------------
export class Resampler {
  constructor(inRate, outRate = RATE, half = 16) {
    this.step = inRate / outRate;
    this.fc = Math.min(1, outRate / inRate);        // 截止頻率（相對輸入的 Nyquist）
    this.half = Math.ceil(half / this.fc);           // 核心半寬（輸入樣本數）
    this.buf = new Float32Array(0);
    this.t = 0;                                      // 下一個輸出樣本在 buf 裡的位置
  }
  push(x) {
    const b = new Float32Array(this.buf.length + x.length);
    b.set(this.buf); b.set(x, this.buf.length);
    if (this.step === 1) { this.buf = new Float32Array(0); return b; }
    const out = [], H = this.half, fc = this.fc;
    while (this.t + H < b.length) {
      const c = Math.floor(this.t);
      let s = 0, ws = 0;
      for (let k = c - H + 1; k <= c + H; k++) {
        const d = this.t - k;
        const xx = Math.PI * fc * d;
        const sinc = d === 0 ? 1 : Math.sin(xx) / xx;
        const w = 0.5 + 0.5 * Math.cos(Math.PI * d / (H + 1));   // Hann 窗
        const v = sinc * w;
        ws += v;
        if (k >= 0) s += b[k] * v;
      }
      out.push(s / ws);
      this.t += this.step;
    }
    // 丟掉用不到的舊樣本
    const drop = Math.max(0, Math.floor(this.t) - H);
    this.buf = b.slice(drop);
    this.t -= drop;
    return Float32Array.from(out);
  }
}

// ---------------- Kaldi fbank ----------------
const FL = 400, FS = 160, NFFT = 512, NMEL = 80;
const HAMMING = Float64Array.from({ length: FL }, (_, i) => 0.54 - 0.46 * Math.cos(2 * Math.PI * i / (FL - 1)));
const MEL = (() => {
  const mel = (f) => 1127 * Math.log(1 + f / 700);
  const lo = mel(20), hi = mel(8000), delta = (hi - lo) / (NMEL + 1);
  const banks = [];
  for (let m = 0; m < NMEL; m++) {
    const l = lo + m * delta, c = l + delta, r = c + delta;
    const w = new Float64Array(NFFT / 2 + 1);
    let first = -1, last = -1;
    for (let k = 0; k < NFFT / 2; k++) {      // Kaldi 不用最後一點
      const f = mel(k * RATE / NFFT);
      if (f > l && f < r) {
        w[k] = Math.max(0, Math.min((f - l) / (c - l), (r - f) / (r - c)));
        if (first < 0) first = k;
        last = k;
      }
    }
    banks.push({ w, first, last });
  }
  return banks;
})();

function fft(re, im) {   // 原地 radix-2
  const n = re.length;
  for (let i = 1, j = 0; i < n; i++) {
    let bit = n >> 1;
    for (; j & bit; bit >>= 1) j ^= bit;
    j ^= bit;
    if (i < j) { [re[i], re[j]] = [re[j], re[i]]; [im[i], im[j]] = [im[j], im[i]]; }
  }
  for (let len = 2; len <= n; len <<= 1) {
    const ang = -2 * Math.PI / len, wr = Math.cos(ang), wi = Math.sin(ang);
    for (let i = 0; i < n; i += len) {
      let cr = 1, ci = 0;
      for (let k = 0; k < len / 2; k++) {
        const a = i + k, b = a + len / 2;
        const tr = re[b] * cr - im[b] * ci, ti = re[b] * ci + im[b] * cr;
        re[b] = re[a] - tr; im[b] = im[a] - ti; re[a] += tr; im[a] += ti;
        const t = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = t;
      }
    }
  }
}

export function fbank(wave) {
  const n = 1 + Math.floor((wave.length - FL) / FS);
  if (n <= 0) return { data: new Float32Array(0), frames: 0 };
  const out = new Float32Array(n * NMEL);
  const re = new Float64Array(NFFT), im = new Float64Array(NFFT), fr = new Float64Array(FL);
  const EPS = 1.1920928955078125e-7;
  for (let t = 0; t < n; t++) {
    let mean = 0;
    for (let i = 0; i < FL; i++) { fr[i] = wave[t * FS + i] * 32768; mean += fr[i]; }
    mean /= FL;
    for (let i = 0; i < FL; i++) fr[i] -= mean;
    re.fill(0); im.fill(0);
    for (let i = FL - 1; i > 0; i--) re[i] = (fr[i] - 0.97 * fr[i - 1]) * HAMMING[i];
    re[0] = (fr[0] - 0.97 * fr[0]) * HAMMING[0];
    fft(re, im);
    for (let m = 0; m < NMEL; m++) {
      const { w, first, last } = MEL[m];
      let s = 0;
      for (let k = first; k <= last; k++) s += (re[k] * re[k] + im[k] * im[k]) * w[k];
      out[t * NMEL + m] = Math.log(Math.max(s, EPS));
    }
  }
  return { data: out, frames: n };
}

/** 每 6 幀取一次、接 7 幀（不補幀，和 sherpa-onnx 1.12 相同），再做 CMVN */
export function lfrCmvn(f, negMean, invStd, m = 7, n = 6) {
  const k = Math.floor((f.frames - m) / n) + 1;
  if (k <= 0) return { data: new Float32Array(0), frames: 0 };
  const D = NMEL * m, out = new Float32Array(k * D);
  for (let i = 0; i < k; i++) {
    out.set(f.data.subarray(i * n * NMEL, (i * n + m) * NMEL), i * D);
    for (let j = 0; j < D; j++) out[i * D + j] = (out[i * D + j] + negMean[j]) * invStd[j];
  }
  return { data: out, frames: k };
}

// ---------------- 簡體 → 臺灣正體 ----------------
function convert(text) {
  for (const [table, max] of [[s2tw.st, s2tw.stMax], [s2tw.tw, s2tw.twMax]]) {
    const chars = Array.from(text);
    let out = "", i = 0;
    while (i < chars.length) {
      let hit = null, len = 0;
      for (let l = Math.min(max, chars.length - i); l > 0; l--) {
        const w = chars.slice(i, i + l).join("");
        if (Object.hasOwn(table, w)) { hit = table[w]; len = l; break; }
      }
      if (hit !== null) { out += hit; i += len; } else { out += chars[i]; i++; }
    }
    text = out;
  }
  return text;
}

// ---------------- 模型 ----------------
// voiceOnly：只認是誰在說話（聲紋），不辨識說話內容：只載入 VAD（0.6 MB）和聲紋模型（28 MB），iPhone 也跑得動
let voiceOnly = false;
async function init(only = false) {
  voiceOnly = only;
  if (voiceOnly) { vad = await createSession(await fetchModel("asr_vad.onnx"), "wasm"); return; }
  const check = JSON.parse(await fetchModelText("asr_check.json"));
  meta = { negMean: Float32Array.from(check.meta.neg_mean.split(",").map(Number)), invStd: Float32Array.from(check.meta.inv_stddev.split(",").map(Number)),
    withItn: parseInt(check.meta.with_itn, 10) };
  s2tw = JSON.parse(await fetchModelText("asr_s2tw.json"));
  tokens = [];
  for (const line of (await fetchModelText("asr_tokens.txt")).split("\n")) {
    const i = line.lastIndexOf(" ");
    if (i > 0) tokens[parseInt(line.slice(i + 1), 10)] = line.slice(0, i);
  }
  vad = await createSession(await fetchModel("asr_vad.onnx"), "wasm");
  asr = await createSession(await fetchModel("sense_voice.onnx"), "wasm");   // int8：只用 CPU
}

// ---------------- 聲紋（認出是誰在說話） ----------------
let spk = null, spkOn = false, spkLoading = null, prints = {};
async function loadSpeaker() {
  const old = progress.onProgress;
  progress.onProgress = (got, total) => postMessage({ type: "spkProgress", got, total });
  let bytes, check;
  try {
    bytes = await fetchModel("speaker.onnx");
    check = JSON.parse(await fetchModelText("speaker_check.json"));
  } finally { progress.onProgress = old; }
  // 下載完才排進訊息佇列：和字幕辨識輪流跑，不同時執行
  const job = chain.then(async () => {
    const s = await createSession(bytes, "wasm");
    const c = cos(await embed(Float32Array.from(check.samples), s), check.embedding);
    if (c < 0.999) throw new Error(`聲紋自我檢查失敗（${c.toFixed(4)}）`);
    spk = s;
    postMessage({ type: "spkReady" });
  });
  chain = job.catch(() => {});   // 失敗也不能卡住後面的訊息
  await job;
}
async function embed(samples, s = spk) {
  const f = spkFeatures(samples);
  const r = await s.run({ x: new ort.Tensor("float32", f.data, [1, f.frames, 80]) });
  return normalize(r.embedding.data);
}
async function speakerOf(all) {
  if (!spkOn || !spk || all.length < RATE * MIN_SECONDS) return {};   // 模型還在下載就先不認
  const emb = await embed(all);
  return { emb, who: identify(prints, emb) };
}

async function vadProb(w) {
  const r = await vad.run({ x: new ort.Tensor("float32", w, [1, WIN]), h: new ort.Tensor("float32", vadH, [2, 1, 64]), c: new ort.Tensor("float32", vadC, [2, 1, 64]) });
  vadH = Float32Array.from(r.new_h.data); vadC = Float32Array.from(r.new_c.data);
  return r.prob.data[0];
}

export async function recognize(samples) {
  const x = lfrCmvn(fbank(samples), meta.negMean, meta.invStd);
  if (!x.frames) return "";
  const r = await asr.run({
    x: new ort.Tensor("float32", x.data, [1, x.frames, 560]),
    x_length: new ort.Tensor("int32", Int32Array.of(x.frames), [1]),
    language: new ort.Tensor("int32", Int32Array.of(0), [1]),
    text_norm: new ort.Tensor("int32", Int32Array.of(meta.withItn), [1]),
  });
  const lg = r.logits.data, T = r.logits.dims[1], V = r.logits.dims[2];
  const ids = [];
  let prev = -1;
  for (let t = 0; t < T; t++) {
    let best = 0, bv = -Infinity;
    for (let v = 0; v < V; v++) { const s = lg[t * V + v]; if (s > bv) { bv = s; best = v; } }
    if (best !== prev && best !== 0) ids.push(best);
    prev = best;
  }
  return ids.slice(4).map((i) => tokens[i] ?? "").join("").replaceAll("▁", " ").trim();
}

// ---------------- 斷句 ----------------
let resampler = null, pending = new Float32Array(0), preRoll = [], speech = null, silence = 0, lastPartial = 0;
let finals = [], shown = null, lastMs = 0;

function show(partial, now, onlyExpire = false) {
  const before = finals.length;
  finals = finals.filter(([t]) => now - t <= SHOW_MS);
  if (onlyExpire && before === finals.length) return;
  const lines = finals.map(([, s]) => s);
  if (partial) lines.push(partial + "…");
  const text = lines.join("\n") || null;
  if (text !== shown) { shown = text; postMessage({ type: "caption", text, ms: lastMs }); }
}

function join(chunks) {
  const n = chunks.reduce((a, c) => a + c.length, 0), all = new Float32Array(n);
  let o = 0;
  for (const c of chunks) { all.set(c, o); o += c.length; }
  return all;
}
async function decode(chunks, all = join(chunks)) {
  const t0 = performance.now();
  const text = convert(await recognize(all));
  lastMs = performance.now() - t0;
  return text;
}

// 裝置自己在念（語音播報、鸚鵡模式）：丟掉正在收的那句，免得把自己的聲音當成有人說話
function mute(rate) {
  resampler ??= new Resampler(rate);
  pending = new Float32Array(0); preRoll = []; speech = null; silence = 0;
  show(null, performance.now(), true);
}

async function feed(raw, rate) {
  resampler ??= new Resampler(rate);
  const x = resampler.push(raw);
  const all = new Float32Array(pending.length + x.length);
  all.set(pending); all.set(x, pending.length);
  let off = 0;
  const now = performance.now();
  while (off + WIN <= all.length) {
    const w = all.slice(off, off + WIN);
    off += WIN;
    const p = await vadProb(w);
    if (!speech) {
      preRoll.push(w);
      while (preRoll.length * WIN > PRE_ROLL) preRoll.shift();
      if (p >= START) { speech = { chunks: preRoll, size: preRoll.length * WIN }; preRoll = []; silence = 0; lastPartial = now; }
    } else {
      speech.chunks.push(w); speech.size += WIN;
      silence = p < KEEP ? silence + WIN : 0;
      if (silence >= END_SILENCE || speech.size >= MAX_SENTENCE) {
        const all = join(speech.chunks);
        speech = null;
        if (voiceOnly) {
          const { emb, who } = await speakerOf(all);
          if (who) finals.push([now, `🎙️ ${who}在說話`]);
          if (emb) postMessage({ type: "final", text: "", who: who || null, emb });
          while (finals.length > 2) finals.shift();
          show(null, now);
          continue;
        }
        const text = await decode(null, all);
        if (text) {
          const { emb, who } = await speakerOf(all);
          finals.push([now, who ? `${who}：${text}` : text]);
          postMessage({ type: "final", text, who: who || null, emb: emb || null });
        }
        while (finals.length > 2) finals.shift();
        show(null, now);
      }
    }
  }
  pending = all.slice(off);
  // 說話中的這句：聲音沒有積著等處理時才更新（慢的裝置少更新幾次，但不丟聲音）
  if (speech && !voiceOnly && queued <= 1 && now - lastPartial >= Math.max(PARTIAL_EVERY_MS, lastMs * 2) && speech.size >= RATE / 2) {
    lastPartial = now;
    show(await decode(speech.chunks), now);
  } else show(null, now, true);
}

function reset() {
  resampler = null; pending = new Float32Array(0); preRoll = []; speech = null; finals = [];
  vadH = new Float32Array(128); vadC = new Float32Array(128);
  if (shown !== null) { shown = null; postMessage({ type: "caption", text: null }); }
}

// 訊息依序處理（辨識是非同步的，不能交錯）
let chain = Promise.resolve(), queued = 0;
onmessage = (e) => {
  const m = e.data;
  if (m.type === "audio") {
    if (queued > 40) { chain = chain.then(reset); return; }   // 積了 10 秒以上：裝置太慢，丟掉、重新開始
    queued++;
  }
  chain = chain.then(async () => {
    try {
      if (m.type === "init") { await init(!!m.voiceOnly); postMessage({ type: "ready" }); }
      else if (m.type === "audio") { if (m.muted) mute(m.rate); else await feed(m.samples, m.rate); }
      else if (m.type === "reset") reset();
      else if (m.type === "voiceprint") {
        spkOn = !!m.on; prints = m.prints || {};
        // 第一次打開：在背景下載、載入模型（不擋字幕）
        if (spkOn && !spk) spkLoading ??= loadSpeaker().catch((e) => { spkLoading = null; postMessage({ type: "spkError", message: e.message || String(e) }); });
      }
      else if (m.type === "recognize") { const t = await recognize(m.samples); postMessage({ type: "result", id: m.id, text: t, tw: convert(t) }); }
    } catch (err) {
      postMessage({ type: "error", message: err.message || String(err), during: m.type });
    } finally { if (m.type === "audio") queued--; }
  });
};
