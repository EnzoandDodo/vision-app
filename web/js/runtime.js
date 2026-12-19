// 載入 ONNX Runtime Web、下載模型（有進度、存在快取）、測速選擇最快又正確的硬體。
import * as ort from "../vendor/ort/ort.min.mjs";

export { ort };

// 用這個檔的位置算（在 Web Worker 裡也對）
const MODEL_DIR = new URL("../models/", import.meta.url).href;
let manifest = null;

async function getManifest() {
  if (!manifest) {
    const r = await fetch(MODEL_DIR + "manifest.json", { cache: "no-cache" });
    if (!r.ok) throw new Error("找不到模型清單（manifest.json）");
    manifest = await r.json();
  }
  return manifest;
}

/** 模型網址：加上內容雜湊，模型沒變就直接用快取（service worker 會存起來） */
export async function modelUrl(name) {
  const m = (await getManifest())[name];
  if (!m) throw new Error("沒有這個模型：" + name);
  return `${MODEL_DIR}${name}?h=${m.sha256.slice(0, 12)}`;
}

/** 進度回報：onProgress(已下載 bytes, 全部 bytes, 名稱) */
export const progress = { onProgress: null };

async function fetchWithProgress(url, total, label, loadedBefore = 0, grandTotal = total) {
  const r = await fetch(url);
  if (!r.ok) throw new Error(`下載失敗 ${url}（HTTP ${r.status}）`);
  if (!r.body || !progress.onProgress) return new Uint8Array(await r.arrayBuffer());
  const reader = r.body.getReader();
  const chunks = [];
  let got = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    chunks.push(value);
    got += value.length;
    progress.onProgress?.(loadedBefore + got, grandTotal, label);
  }
  const out = new Uint8Array(got);
  let o = 0;
  for (const c of chunks) { out.set(c, o); o += c.length; }
  return out;
}

/** 下載模型檔（大檔案是分塊存放，在這裡接回來），並檢查大小 */
export async function fetchModel(name) {
  const m = (await getManifest())[name];
  if (!m) throw new Error("沒有這個模型：" + name);
  const tag = m.sha256.slice(0, 12);
  let bytes;
  if (m.parts) {
    bytes = new Uint8Array(m.size);
    let off = 0;
    for (const p of m.parts) {
      const part = await fetchWithProgress(`${MODEL_DIR}${p}?h=${tag}`, m.size, name, off, m.size);
      bytes.set(part, off);
      off += part.length;
    }
  } else {
    bytes = await fetchWithProgress(`${MODEL_DIR}${name}?h=${tag}`, m.size, name);
  }
  if (bytes.length !== m.size) throw new Error(`${name} 大小不符（下載不完整）`);
  return bytes;
}

export async function fetchModelText(name) { return new TextDecoder().decode(await fetchModel(name)); }
export async function fetchModelBuffer(name) { return (await fetchModel(name)).buffer; }

// ---- ONNX Runtime 初始化 ----
let ortReady = null;

/** ORT 的 WebAssembly 檔超過 Cloudflare 單檔 25 MB 上限，分塊下載後接回來交給 ORT */
export function initOrt() {
  if (!ortReady) {
    ortReady = (async () => {
      ort.env.wasm.wasmPaths = new URL("../vendor/ort/", import.meta.url).href;
      // 多執行緒需要 cross-origin isolation（_headers 已設定 COOP/COEP）
      ort.env.wasm.numThreads = self.crossOriginIsolated ? Math.min(4, navigator.hardwareConcurrency || 2) : 1;
      ort.env.logLevel = "error";
      const info = await (await fetch(new URL("../vendor/ort/wasm.json", import.meta.url))).json();
      const buf = new Uint8Array(info.size);
      let off = 0;
      for (const p of info.parts) {
        const part = await fetchWithProgress(new URL(`../vendor/ort/${p}?h=${info.sha256.slice(0, 12)}`, import.meta.url),
          info.size, "ONNX Runtime", off, info.size);
        buf.set(part, off);
        off += part.length;
      }
      ort.env.wasm.wasmBinary = buf.buffer;
    })();
  }
  return ortReady;
}

// ---- 硬體（execution provider）----
// 不用 WebGL：ONNX Runtime 的 WebGL 後端算 YOLO11 的注意力層（C2PSA）結果不對（實測驗證不過）
export const BACKENDS = {
  webgpu: "GPU（WebGPU）",
  wasm: "CPU（WebAssembly）",
};

// 這台裝置執行 WebGPU 時出過錯（例如 iOS Safari 的「no GPU data for input」），之後就不再用它；
// 按「重新測速」會再給它一次機會（系統更新後可能就好了）
export const gpuBroken = {
  get: () => localStorage.getItem("webgpuBroken") === "1",
  set: (v) => (v ? localStorage.setItem("webgpuBroken", "1") : localStorage.removeItem("webgpuBroken")),
};

export async function availableBackends() {
  const list = [];
  try {
    if (!gpuBroken.get() && navigator.gpu && (await navigator.gpu.requestAdapter())) list.push("webgpu");
  } catch { /* 沒有 WebGPU */ }
  list.push("wasm");
  return list;
}

const sessionOpts = (ep) => ({ executionProviders: [ep], graphOptimizationLevel: "all" });

// 所有模型共用同一個 GPU 後端：一次只跑一個模型，避免互相干擾
let runQueue = Promise.resolve();

export async function createSession(bytes, ep) {
  await initOrt();
  const session = await ort.InferenceSession.create(bytes, sessionOpts(ep));
  const run = session.run.bind(session);
  session.run = (...args) => {
    const p = runQueue.then(() => run(...args));
    runQueue = p.catch(() => {});
    return p;
  };
  return session;
}

/** 先試指定硬體，不行就退回 CPU。回傳 {session, ep} */
export async function createSessionWithFallback(bytes, ep) {
  if (ep !== "wasm") {
    try {
      return { session: await createSession(bytes, ep), ep };
    } catch (e) {
      console.warn(`${ep} 無法載入，改用 CPU`, e);
    }
  }
  return { session: await createSession(bytes, "wasm"), ep: "wasm" };
}

export function withTimeout(promise, ms, what) {
  let t;
  return Promise.race([
    promise.finally(() => clearTimeout(t)),
    new Promise((_, rej) => { t = setTimeout(() => rej(new Error(`${what}逾時`)), ms); }),
  ]);
}
