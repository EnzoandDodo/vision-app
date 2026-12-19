// CLAP：開放描述的聲音辨識（電腦版）。YAMNet 只認得固定 521 類；CLAP 把聲音和「文字描述」放在同一個空間比較，
// 所以內建的 115 種家裡常見聲音之外，也可以自己加描述（英文，例如 "a cat scratching a sofa"）。
// 模型在背景執行緒（clap_worker.js）跑；聲音只在記憶體裡分析：不錄音、不存檔、不上傳。
import { fetchModel, fetchModelText, gpuBroken } from "./runtime.js";
import { settings } from "./settings.js";

const RATE = 48000, N = 480000;   // 模型要 48 kHz、10 秒（不夠長就重複接起來，和訓練時一樣）
const SECONDS = 5;                // 每次看最近 5 秒
const EVERY_MS = 3000;            // 每 3 秒一次
const T = 50;                     // softmax 溫度（相似度 × 50）
export const SHOW_PROB = 0.5, SHOW_SIM = 0.25;

/** 線性內插重新取樣到 48 kHz */
function resample(x, rate) {
  if (rate === RATE) return x;
  const n = Math.floor(x.length * RATE / rate);
  const out = new Float32Array(n);
  const step = rate / RATE;
  for (let i = 0; i < n; i++) {
    const p = i * step, k = Math.floor(p), f = p - k;
    out[i] = x[k] * (1 - f) + (x[k + 1] ?? x[k]) * f;
  }
  return out;
}

/** 重複接到 10 秒（HF ClapFeatureExtractor 的 repeatpad） */
function repeatPad(x) {
  const out = new Float32Array(N);
  const reps = Math.floor(N / x.length);
  for (let r = 0; r < reps; r++) out.set(x, r * x.length);
  return out;
}

const VEC_KEY = "clapVecs";   // 自訂描述的文字特徵（只存這台裝置）
const loadVecs = () => { try { return JSON.parse(localStorage.getItem(VEC_KEY) || "{}"); } catch { return {}; } };

export class ClapMonitor {
  constructor(sound, onResult) {
    this.sound = sound;
    this.onResult = onResult;      // ({name, prob, sim, background, custom} | null) => void
    this.onStatus = null;          // (文字) => void：下載進度等
    this.running = false; this.ready = false; this.error = null;
    this.ep = ""; this.note = ""; this.lastMs = 0; this.busy = false;
    this.worker = null; this.pending = new Map(); this.seq = 0;
  }

  async start() {
    if (this.running) return true;
    this.running = true; this.error = null;
    try {
      await this.load();
    } catch (e) {
      console.error("CLAP 無法載入", e);
      this.error = e.message || String(e);
      this.running = false;
      return false;
    }
    if (!this.running) return false;
    clearInterval(this.timer);
    this.timer = setInterval(() => this.tick(), EVERY_MS);
    return true;
  }

  stop() {
    this.running = false;
    clearInterval(this.timer);
    this.onResult(null);
  }

  load() {
    this.loading ??= (async () => {
      const [meta, bin] = await Promise.all([fetchModelText("clap_vocab.json").then(JSON.parse), fetchModel("clap_vocab.bin")]);
      const all = new Float32Array(bin.buffer, bin.byteOffset, bin.byteLength / 4);
      this.vocab = meta.names.map((name, i) => ({ name, vec: all.subarray(i * meta.dim, (i + 1) * meta.dim), background: meta.background[i] }));
      this.dim = meta.dim;
      this.worker = new Worker(new URL("./clap_worker.js", import.meta.url), { type: "module" });
      this.worker.onmessage = (e) => this.onMessage(e.data);
      this.worker.onerror = (e) => { this.fail(e.message || "背景執行緒錯誤"); };
      const ready = new Promise((res, rej) => { this.pending.set("init", { res, rej }); });
      this.worker.postMessage({ type: "init", wantGpu: !gpuBroken.get(), check: meta.check });
      const r = await ready;
      this.ep = r.ep; this.note = r.note;
      this.onStatus?.(null);
      this.ready = true;
    })().catch((e) => { this.loading = null; this.worker?.terminate(); this.worker = null; throw e; });
    return this.loading;
  }

  fail(msg) {
    this.error = msg;
    for (const p of this.pending.values()) p.rej(new Error(msg));
    this.pending.clear();
  }

  onMessage(m) {
    if (m.type === "progress") {
      this.onStatus?.(`🎧 下載聲音模型 ${Math.round(m.got / m.total * 100)}%`);
      return;
    }
    const key = m.type === "ready" || (m.type === "error" && m.during === "init") ? "init" : m.id;
    const p = this.pending.get(key);
    if (!p) return;
    this.pending.delete(key);
    if (m.type === "error") p.rej(new Error(m.message)); else p.res(m);
  }

  call(msg, transfer = []) {
    const id = ++this.seq;
    return new Promise((res, rej) => {
      this.pending.set(id, { res, rej });
      this.worker.postMessage({ ...msg, id }, transfer);
    });
  }

  /** 內建 + 自訂描述 */
  classes() {
    const vecs = loadVecs();
    const custom = (settings.clapCustom || []).filter((c) => vecs[c.prompt]).map((c) => ({ name: c.name, vec: vecs[c.prompt], custom: true }));
    return [...this.vocab, ...custom];
  }

  async tick() {
    if (!this.running || !this.ready || this.busy || !this.sound.running) return;
    const r = this.sound.recent(SECONDS);
    if (!r) return;
    let e2 = 0;
    for (const v of r.samples) e2 += v * v;
    if (Math.sqrt(e2 / r.samples.length) < 0.001) { this.onResult(null); return; }   // 幾乎沒聲音：不用算
    const wave = repeatPad(resample(r.samples, r.rate));
    this.busy = true;
    try {
      const t0 = performance.now();
      const { emb } = await this.call({ type: "embed", wave }, [wave.buffer]);
      this.lastMs = performance.now() - t0;
      if (this.running) this.onResult(this.score(emb));
    } catch (e) {
      console.error("CLAP 辨識失敗", e);
      this.error = e.message || String(e);
      this.stop();
    } finally { this.busy = false; }
  }

  /** 和每個描述的相似度 → softmax，回傳最高的那個 */
  score(emb) {
    const n = Math.hypot(...emb);
    const list = this.classes();
    const sims = list.map((c) => { let d = 0; for (let i = 0; i < emb.length; i++) d += emb[i] * c.vec[i]; return d / n; });
    const mx = Math.max(...sims);
    const ex = sims.map((s) => Math.exp(T * (s - mx)));
    const sum = ex.reduce((a, b) => a + b, 0);
    let best = 0;
    for (let i = 1; i < sims.length; i++) if (sims[i] > sims[best]) best = i;
    const c = list[best];
    return { name: c.name, prob: ex[best] / sum, sim: sims[best], background: !!c.background, custom: !!c.custom };
  }

  /** 新增自訂描述：英文描述 → 文字特徵（第一次要下載約 127 MB 的文字模型） */
  async addCustom(name, prompt) {
    await this.load();
    const vecs = loadVecs();
    if (!vecs[prompt]) {
      const { vecs: [v] } = await this.call({ type: "text", texts: [prompt] });
      vecs[prompt] = v.map((x) => Math.round(x * 1e5) / 1e5);
      localStorage.setItem(VEC_KEY, JSON.stringify(vecs));
    }
    settings.clapCustom = [...(settings.clapCustom || []).filter((c) => c.name !== name), { name, prompt }];
  }

  removeCustom(name) {
    const list = (settings.clapCustom || []).filter((c) => c.name !== name);
    settings.clapCustom = list;
    const keep = new Set(list.map((c) => c.prompt));
    const vecs = loadVecs();
    for (const k of Object.keys(vecs)) if (!keep.has(k)) delete vecs[k];
    localStorage.setItem(VEC_KEY, JSON.stringify(vecs));
  }

  /** 全部描述的名稱（選警報用） */
  async names() {
    if (!this.vocab) {
      const meta = JSON.parse(await fetchModelText("clap_vocab.json"));
      return [...meta.names.filter((_, i) => !meta.background[i]), ...(settings.clapCustom || []).map((c) => c.name)];
    }
    return this.classes().filter((c) => !c.background).map((c) => c.name);
  }
}
