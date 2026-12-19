// 居家機器人的兩個模型在背景執行緒（Web Worker）跑，不拖慢主畫面：
//  - scene_clip.onnx（MobileCLIP-S0 影像模型）：256×256 → 512 維場景特徵
//  - depth.onnx（Depth Anything V2 室內公尺版）：308×308 → 77×77 距離圖（公尺）
// 訊息：init → ready；embed（NCHW 256）→ 特徵；depth（NCHW 308）→ 距離圖
// 用 GPU 時先拿固定測試圖比對雲端算好的答案，不對就改用 CPU（有些裝置的 WebGPU 會算錯）
import { fetchModel, fetchModelText, createSession, progress, ort } from "./runtime.js";

const sessions = {};   // scene、depth：{session, ep}
let wantGpu = false;

progress.onProgress = (got, total, label) => postMessage({ type: "progress", got, total, label });

/** 和 scripts/export_robot_models.py 的 test_image() 同一個公式，輸出 NCHW */
export function testImage(h, w) {
  const out = new Float32Array(3 * h * w), hw = h * w;
  const r0 = Math.floor(h / 4), r1 = Math.floor(h / 2), c0 = Math.floor(w / 5), c1 = Math.floor(w / 2);
  for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
    let px = [x / w, y / h, 0.5 + 0.5 * Math.sin(x / 9) * Math.cos(y / 13)];
    if (y >= r0 && y < r1 && x >= c0 && x < c1) px = [0.9, 0.2, 0.1];
    if ((y - 0.7 * h) ** 2 + (x - 0.7 * w) ** 2 < (0.12 * w) ** 2) px = [0.1, 0.3, 0.9];
    const i = y * w + x;
    out[i] = px[0]; out[hw + i] = px[1]; out[2 * hw + i] = px[2];
  }
  return out;
}

const cosine = (a, b) => {
  let d = 0, na = 0, nb = 0;
  for (let i = 0; i < a.length; i++) { d += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i]; }
  return d / Math.sqrt(na * nb);
};

/** 相對誤差的中位數 */
const medianRel = (a, b) => {
  const r = Array.from(a, (v, i) => Math.abs(v - b[i]) / Math.max(Math.abs(b[i]), 1e-3)).sort((x, y) => x - y);
  return r[r.length >> 1];
};

const MODELS = {
  scene: { file: "scene_clip.onnx", input: "pixel_values", size: 256, check: async () => JSON.parse(await fetchModelText("scene_vocab.json")).check,
    ok: (out, ref) => { const c = cosine(out, ref); return [c >= 0.99, `cos ${c.toFixed(4)}`]; } },
  depth: { file: "depth.onnx", input: "image", size: 308, check: async () => JSON.parse(await fetchModelText("depth_check.json")),
    ok: (out, ref) => { const r = medianRel(out, ref); return [r <= 0.03, `誤差 ${(r * 100).toFixed(1)}%`]; } },
};

async function run(session, m, data) {
  const r = await session.run({ [m.input]: new ort.Tensor("float32", data, [1, 3, m.size, m.size]) });
  return r[session.outputNames[0]].data;
}

/** 第一次用到才載入（深度模型 49 MB，沒開距離就不下載） */
async function open(name) {
  if (sessions[name]) return sessions[name];
  const m = MODELS[name];
  const bytes = await fetchModel(m.file);
  let s = null, ep = "wasm", note = "";
  if (wantGpu && self.navigator?.gpu) {
    try {
      const g = await createSession(bytes, "webgpu");
      const [ok, txt] = m.ok(await run(g, m, testImage(m.size, m.size)), await m.check());
      if (ok) { s = g; ep = "webgpu"; note = `GPU 驗證 ${txt}`; }
      else { g.release?.(); note = `GPU 結果不對（${txt}），改用 CPU`; }
    } catch (e) { console.warn(name, "WebGPU", e); note = "GPU 不能用，改用 CPU"; }
  }
  if (!s) s = await createSession(bytes, "wasm");
  sessions[name] = { session: s, ep, note };
  postMessage({ type: "loaded", name, ep, note });
  return sessions[name];
}

onmessage = async (e) => {
  const msg = e.data;
  try {
    if (msg.type === "init") { wantGpu = !!msg.wantGpu; postMessage({ type: "ready" }); return; }
    const name = msg.type === "embed" ? "scene" : "depth";
    const { session } = await open(name);
    const t0 = performance.now();
    const out = Float32Array.from(await run(session, MODELS[name], msg.data));
    postMessage({ type: msg.type, id: msg.id, out, ms: performance.now() - t0 }, [out.buffer]);
  } catch (err) {
    postMessage({ type: "error", id: msg.id, message: err.message || String(err), during: msg.type });
  }
};
