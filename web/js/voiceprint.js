// 聲紋：聽聲音認出是哪個家人在說話（全部在這台裝置上，聲音和聲紋都不上傳）。和 Android 版 VoicePrint.kt 相同規則：
//  - 模型：3D-Speaker CAM++ 中文（Apache-2.0，約 28 MB），一句話 → 192 維聲紋（在字幕的背景執行緒 asr_worker.js 算）
//  - 學：登記的家人「單獨」在鏡頭前、被認出時說的話，就加進他的聲紋（每人最多留最近 MAX_SAMPLES 句）
//    已經學過幾句後，和他自己的聲紋差太多（可能是電視或鏡頭外的人）、或比較像別人，就不學
//  - 認：學滿 MIN_SAMPLES 句的人才認；最像的人相似度要夠高、也要比第二像的人高一截
// 前處理和 scripts/download_speaker_model.py 的 numpy 版相同（那邊已和 sherpa-onnx 1.12.40 比對過）。
// 這個檔案的計算部分（features、identify…）背景執行緒也會用，不能在載入時碰 localStorage。
export const SPEAKER_MB = 28;
export const MAX_SAMPLES = 20, MIN_SAMPLES = 3, MIN_SECONDS = 1;
export const MATCH = 0.5, MARGIN = 0.1, LEARN_MIN = 0.3;
const KEY = "voiceprints";

// ---------------- 前處理：kaldi-native-fbank 預設值（Povey 窗、snip_edges=false、20～7600 Hz）＋ 減整句平均 ----------------
const RATE = 16000, FL = 400, FS = 160, NFFT = 512, NMEL = 80;
const POVEY = Float64Array.from({ length: FL }, (_, i) => Math.pow(0.5 - 0.5 * Math.cos(2 * Math.PI * i / (FL - 1)), 0.85));
const MEL = (() => {
  const mel = (f) => 1127 * Math.log(1 + f / 700);
  const lo = mel(20), hi = mel(RATE / 2 - 400), delta = (hi - lo) / (NMEL + 1);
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

/** 16 kHz 樣本 → { data: T×80, frames: T } */
export function features(wave) {
  const L = wave.length, n = Math.floor((L + FS / 2) / FS);
  const out = new Float32Array(n * NMEL);
  if (!n) return { data: out, frames: 0 };
  const re = new Float64Array(NFFT), im = new Float64Array(NFFT), fr = new Float64Array(FL);
  const EPS = 1.1920928955078125e-7;
  const sum = new Float64Array(NMEL);
  for (let t = 0; t < n; t++) {
    const st = t * FS + FS / 2 - FL / 2;
    let mean = 0;
    for (let i = 0; i < FL; i++) {
      let k = st + i;
      if (k < 0) k = -k - 1; else if (k >= L) k = 2 * L - k - 1;   // 頭尾鏡像補
      fr[i] = wave[k]; mean += fr[i];
    }
    mean /= FL;
    for (let i = 0; i < FL; i++) fr[i] -= mean;
    re.fill(0); im.fill(0);
    for (let i = FL - 1; i > 0; i--) re[i] = (fr[i] - 0.97 * fr[i - 1]) * POVEY[i];
    re[0] = (fr[0] - 0.97 * fr[0]) * POVEY[0];
    fft(re, im);
    for (let m = 0; m < NMEL; m++) {
      const { w, first, last } = MEL[m];
      let s = 0;
      for (let k = first; k <= last; k++) s += (re[k] * re[k] + im[k] * im[k]) * w[k];
      const v = Math.log(Math.max(s, EPS));
      out[t * NMEL + m] = v; sum[m] += v;
    }
  }
  for (let m = 0; m < NMEL; m++) sum[m] /= n;
  for (let t = 0; t < n; t++) for (let m = 0; m < NMEL; m++) out[t * NMEL + m] -= sum[m];
  return { data: out, frames: n };
}

// ---------------- 比對 ----------------
export function cos(a, b) {
  let d = 0, na = 0, nb = 0;
  for (let i = 0; i < a.length; i++) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; }
  return na && nb ? d / Math.sqrt(na * nb) : 0;
}
export function normalize(a) {
  let n = 0;
  for (const x of a) n += x * x;
  n = Math.sqrt(n);
  return n ? Float32Array.from(a, (x) => x / n) : Float32Array.from(a);
}
function centroid(list) {
  const c = new Float32Array(list[0].length);
  for (const a of list) for (let i = 0; i < c.length; i++) c[i] += a[i];
  return normalize(c);
}

/** prints：{ 名字: [聲紋…] }。這句是誰說的（學滿 MIN_SAMPLES 句的人才認）；認不出回傳 null */
export function identify(prints, emb) {
  const scores = Object.entries(prints).filter(([, l]) => l.length >= MIN_SAMPLES)
    .map(([p, l]) => [p, cos(emb, centroid(l))]).sort((a, b) => b[1] - a[1]);
  if (!scores.length) return null;
  const [name, best] = scores[0], second = scores[1]?.[1] ?? -1;
  return best >= MATCH && best - second >= MARGIN ? name : null;
}

// ---------------- 存在這個瀏覽器（只在主執行緒用） ----------------
function load() {
  try { return JSON.parse(localStorage.getItem(KEY) || "{}") || {}; } catch { return {}; }
}
function save(m) {
  for (const k of Object.keys(m)) if (!m[k]?.length) delete m[k];
  try { localStorage.setItem(KEY, JSON.stringify(m)); } catch {}
}

export const voicePrints = {
  all: () => load(),
  people: () => Object.keys(load()).sort(),
  count: (p) => (load()[p] || []).length,
  clear(p) { const m = load(); delete m[p]; save(m); },
  identify: (emb) => identify(load(), emb),
  /** 學：這句是 person 說的（他單獨在鏡頭前）。不像他、或比較像別人就不學；回傳有沒有學 */
  learn(person, emb) {
    const m = load();
    const list = m[person] || [];
    if (list.length >= MIN_SAMPLES && cos(emb, centroid(list)) < LEARN_MIN) return false;
    const other = identify(m, emb);
    if (other && other !== person) return false;
    m[person] = [...list, Array.from(emb, (x) => Math.round(x * 1e4) / 1e4)].slice(-MAX_SAMPLES);
    save(m);
    return true;
  },
};
