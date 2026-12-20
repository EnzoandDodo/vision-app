// 台灣腔女聲（聯發科 Breeze2-VITS）在背景執行緒合成：和 Android 版（sherpa-onnx 1.12.40）相同的前處理
//  - 文字 → 一個一個字 → 最長 10 字查詞典（注音）→ 遇到標點斷句（character-lexicon.cc、phrase-matcher.cc）
//  - 每句：token 中間插 0（add_blank）→ VITS（noise 0.667、noise_w 0.8）→ 超過 0.2 秒的停頓縮成 2 成（silence_scale）
//  前處理和 scripts/download_tts_models.py 的 Python 版相同（那邊已和 sherpa-onnx 比對過），載入時用 tts_check.json 自我檢查。
// 一句合成好就先傳回去播，第一句比較快出聲。念的文字只在這台裝置。
import { fetchModel, fetchModelText, createSession, progress, ort } from "./runtime.js";
import { normalize } from "./speechtext.js";

const RATE = 22050;
const PUNCT = new Set([",", ".", "!", "?", ":", "\"", "'", "，", "。", "！", "？", "“", "”", "‘", "’"]);

progress.onProgress = (got, total, label) => postMessage({ type: "progress", got, total, label });

let tts = null, tok = null, lex = null;
/** 打斷（插隊、停止）時主執行緒送來新的 gen：舊的句子不念了 */
let gen = 0;

function loadTokens(text) {
  const t = new Map();
  for (const line of text.split("\n")) {
    if (!line) continue;
    const i = line.lastIndexOf(" ");
    t.set(line.slice(0, i), parseInt(line.slice(i + 1), 10));
  }
  for (const [a, b] of [[",", "，"], [".", "。"], ["!", "！"], ["?", "？"], [":", "："], ["\"", "“"], ["\"", "”"], ["'", "‘"], ["'", "’"], [";", "；"]]) {
    if (t.has(a) && !t.has(b)) t.set(b, t.get(a));
    if (!t.has(a) && t.has(b)) t.set(a, t.get(b));
  }
  if (!t.has("、") && t.has("，")) t.set("、", t.get("，"));
  if (!t.has(";") && t.has(",")) t.set(";", t.get(","));
  return t;
}

function loadLexicon(text, tok) {
  const w2 = new Map();
  for (const line of text.split("\n")) {
    const parts = line.trim().split(/\s+/);
    if (!parts[0]) continue;
    const w = parts[0].toLowerCase();
    if (w2.has(w)) continue;
    const ids = parts.slice(1).map((p) => tok.get(p));
    if (ids.length && ids.every((i) => i !== undefined)) w2.set(w, ids);
  }
  return w2;
}

const alphaOrPunct = (ch) => {
  const o = ch.charCodeAt(0);
  return o < 128 && (/[A-Za-z]/.test(ch) || (o >= 33 && o <= 126 && !/[0-9]/.test(ch)));
};

/** 文字 → 每句的 token（和 sherpa-onnx CharacterLexicon 相同） */
export function frontend(text, tok, w2) {
  const words = [];
  for (const c of text) {
    if (/\s/.test(c)) continue;                       // SplitUtf8：空白不留
    if (words.length && PUNCT.has(c) && PUNCT.has(words.at(-1))) continue;   // 連續標點只留一個
    words.push(c);
  }
  const phrases = [];
  for (let i = 0; i < words.length;) {
    let w = null;
    if (!alphaOrPunct(words[i])) {
      for (let end = Math.min(i + 9, words.length - 1); end > i; end--) {
        const tw = words.slice(i, end + 1).join("");
        if (alphaOrPunct(tw.at(-1))) continue;
        if (w2.has(tw)) { w = tw; i = end + 1; break; }
      }
    }
    if (w === null) { w = words[i]; i++; }
    phrases.push(w);
  }
  const idsOf = (w) => {
    if (w2.has(w)) return w2.get(w);
    if (tok.has(w)) return [tok.get(w)];
    const out = [];
    for (const c of w) if (w2.has(c)) out.push(...idsOf(c));
    return out;
  };
  const sents = [];
  let cur = [];
  for (const w of phrases) {
    const ids = idsOf(w);
    if (!ids.length) continue;
    cur.push(...ids);
    if (PUNCT.has(w)) { sents.push(cur); cur = []; }
  }
  if (cur.length) sents.push(cur);
  return sents;
}

/** 超過 0.2 秒的停頓縮成 scale 倍（sherpa-onnx GeneratedAudio::ScaleSilence） */
function scaleSilence(s, scale = 0.2) {
  const th = Math.floor(RATE * 0.2), iv = [];
  let last = -1;
  for (let i = 0; i < s.length; i++) {
    if (Math.abs(s[i]) <= 0.01) { if (last === -1) last = i; continue; }
    if (last !== -1 && i - last < th) { last = -1; continue; }
    if (last !== -1) { iv.push([last, i]); last = -1; }
  }
  if (last !== -1 && s.length - last > th) iv.push([last, s.length]);
  if (!iv.length) return s;
  const out = [];
  let i = 0;
  for (const [a, b] of iv) {
    out.push(s.subarray(i, a));
    i = b;
    out.push(s.subarray(a, a + Math.floor((b - a) * scale)));
  }
  out.push(s.subarray(i));
  const r = new Float32Array(out.reduce((n, x) => n + x.length, 0));
  let o = 0;
  for (const x of out) { r.set(x, o); o += x.length; }
  return r;
}

async function synth(ids) {
  const x = new BigInt64Array(ids.length * 2 + 1);   // add_blank：前後和中間插 0
  ids.forEach((v, i) => { x[2 * i + 1] = BigInt(v); });
  const r = await tts.run({
    x: new ort.Tensor("int64", x, [1, x.length]),
    x_length: new ort.Tensor("int64", BigInt64Array.from([BigInt(x.length)]), [1]),
    noise_scale: new ort.Tensor("float32", Float32Array.from([0.667]), [1]),
    length_scale: new ort.Tensor("float32", Float32Array.from([1]), [1]),
    noise_scale_w: new ort.Tensor("float32", Float32Array.from([0.8]), [1]),
    sid: new ort.Tensor("int64", BigInt64Array.from([0n]), [1]),
  });
  return louder(scaleSilence(Float32Array.from(r.y.data)));
}

/** 模型的聲音很小（最大約 0.07）：每句放大到最大 0.8（最多 12 倍），和 Android 版相同 */
export function louder(s) {
  let peak = 0;
  for (const v of s) peak = Math.max(peak, Math.abs(v));
  const g = peak > 0 ? Math.min(12, 0.8 / peak) : 1;
  for (let i = 0; i < s.length; i++) s[i] *= g;
  return s;
}

async function init() {
  if (tts) return;
  tok = loadTokens(await fetchModelText("breeze2_tokens.txt"));
  lex = loadLexicon(await fetchModelText("breeze2_lexicon.txt"), tok);
  // 自我檢查：前處理要和 sherpa-onnx 一樣
  for (const c of JSON.parse(await fetchModelText("tts_check.json"))) {
    if (JSON.stringify(frontend(c.text, tok, lex)) !== JSON.stringify(c.sentences)) throw new Error("台灣腔語音前處理檢查失敗：" + c.text);
  }
  tts = await createSession(await fetchModel("breeze2_vits.onnx"), "wasm");
  await synth(frontend("你好", tok, lex)[0]);   // 暖機：第一次跑比較慢，先跑一次，真的要念時才快
}

let chain = Promise.resolve();
onmessage = (e) => {
  const m = e.data;
  if (m.type === "flush") { gen = m.gen; return; }
  chain = chain.then(async () => {
    try {
      if (m.type === "init") { await init(); postMessage({ type: "ready" }); }
      else if (m.type === "say") {
        if (m.gen !== gen) return postMessage({ type: "done", id: m.id });
        await init();
        for (const ids of frontend(normalize(m.text), tok, lex)) {
          if (m.gen !== gen) break;
          const samples = await synth(ids);
          if (m.gen !== gen) break;
          postMessage({ type: "audio", id: m.id, gen: m.gen, samples, rate: RATE }, [samples.buffer]);
        }
        postMessage({ type: "done", id: m.id });
      }
    } catch (err) {
      postMessage({ type: "error", message: err.message || String(err), id: m.id });
    }
  });
};
