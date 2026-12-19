// YOLO11n 物體偵測 + YOLOE 自訂物品（共用同一張 320x320 輸入圖），以及測速。
import { ort, fetchModel, createSession, createSessionWithFallback, availableBackends, withTimeout, BACKENDS } from "./runtime.js";
import { Vocab } from "./labels.js";
import { iou } from "./tracker.js";

export const SIZE = 320;
const BOXES = 2100;
const SCORE_THRESHOLD = 0.35, IOU_THRESHOLD = 0.5, MAX_DETECTIONS = 50;

const canvas = document.createElement("canvas");
canvas.width = canvas.height = SIZE;
const ctx = canvas.getContext("2d", { willReadFrequently: true });

/** 畫面 → 320x320（等比例縮放、四周補黑邊），NCHW RGB 0..1 */
export function preprocess(frame) {
  const upW = frame.width, upH = frame.height;
  const scale = SIZE / Math.max(upW, upH);
  const padX = (SIZE - upW * scale) / 2, padY = (SIZE - upH * scale) / 2;
  ctx.fillStyle = "#000";
  ctx.fillRect(0, 0, SIZE, SIZE);
  ctx.drawImage(frame, padX, padY, upW * scale, upH * scale);
  const px = ctx.getImageData(0, 0, SIZE, SIZE).data;
  const n = SIZE * SIZE;
  const data = new Float32Array(3 * n);
  for (let i = 0, j = 0; i < n; i++, j += 4) {
    data[i] = px[j] / 255;
    data[n + i] = px[j + 1] / 255;
    data[2 * n + i] = px[j + 2] / 255;
  }
  return { data, lb: { scale, padX, padY, upW, upH } };
}

const clamp01 = (v) => (v < 0 ? 0 : v > 1 ? 1 : v);

/** 輸出 [C, 2100]（cx,cy,w,h 像素 + 分數），轉成 0..1 座標的偵測框並做 NMS */
export function decode(out, nCls, lb, threshold, clsOf = (c) => c, maxDet = MAX_DETECTIONS) {
  const cands = [];
  for (let i = 0; i < BOXES; i++) {
    let best = 0, bestCls = -1;
    for (let c = 0; c < nCls; c++) {
      const s = out[(4 + c) * BOXES + i];
      if (s > best) { best = s; bestCls = c; }
    }
    if (best < threshold) continue;
    const cx = out[i], cy = out[BOXES + i], w = out[2 * BOXES + i], h = out[3 * BOXES + i];
    cands.push({
      left: clamp01((cx - w / 2 - lb.padX) / lb.scale / lb.upW),
      top: clamp01((cy - h / 2 - lb.padY) / lb.scale / lb.upH),
      right: clamp01((cx + w / 2 - lb.padX) / lb.scale / lb.upW),
      bottom: clamp01((cy + h / 2 - lb.padY) / lb.scale / lb.upH),
      score: best, cls: clsOf(bestCls),
    });
  }
  cands.sort((a, b) => b.score - a.score);
  const keep = [];
  for (const d of cands) {
    if (keep.length >= maxDet) break;
    if (!keep.some((k) => k.cls === d.cls && iou(k, d) > IOU_THRESHOLD)) keep.push(d);
  }
  return keep;
}

export class Detector {
  constructor(session, ep) { this.session = session; this.ep = ep; this.label = BACKENDS[ep]; }

  static async open(ep) {
    return new Detector(await createSession(await fetchModel("yolo11n.onnx"), ep), ep);
  }

  async infer(data) {
    const r = await this.session.run({ images: new ort.Tensor("float32", data, [1, 3, SIZE, SIZE]) });
    return r.output0.data;
  }

  /** 回傳 {detections, preMs, inferMs, postMs, input} */
  async detect(frame) {
    const t0 = performance.now();
    const input = preprocess(frame);
    const t1 = performance.now();
    const out = await this.infer(input.data);
    const t2 = performance.now();
    const detections = decode(out, 80, input.lb, SCORE_THRESHOLD);
    return { detections, input, preMs: t1 - t0, inferMs: t2 - t1, postMs: performance.now() - t2 };
  }

  release() { this.session?.release?.(); this.session = null; }
}

/**
 * 測速：每種硬體都跑同一張畫面，結果要和 CPU 一致（GPU 可能算錯），選最快的。
 * onMessage 顯示進度。回傳 {detector, results}
 */
export async function benchmark(frame, onMessage) {
  const input = preprocess(frame);
  const eps = await availableBackends();
  const results = [];
  let ref = null;
  // CPU 先跑，當作正確答案
  const order = ["wasm", ...eps.filter((e) => e !== "wasm")];
  let best = null;
  for (const ep of order) {
    onMessage?.(`測速中：${BACKENDS[ep]}…`);
    let session = null;
    try {
      const bytes = await fetchModel("yolo11n.onnx");
      session = await withTimeout(createSession(bytes, ep), 60000, "載入");
      const det = new Detector(session, ep);
      let out = await withTimeout(det.infer(input.data), 30000, "第一次執行");
      for (let i = 0; i < 2; i++) out = await det.infer(input.data);
      const times = [];
      for (let i = 0; i < 8; i++) {
        const t = performance.now();
        await det.infer(input.data);
        times.push(performance.now() - t);
      }
      times.sort((a, b) => a - b);
      const ms = times[Math.floor(times.length / 2)];
      let diff = 0;
      if (ref) {
        // 只比對有東西的框：座標差（像素）、分數差
        for (let i = 0; i < BOXES; i++) {
          let s = 0;
          for (let c = 0; c < 80; c++) s = Math.max(s, ref[(4 + c) * BOXES + i]);
          for (let c = 0; c < 80; c++) diff = Math.max(diff, Math.abs(out[(4 + c) * BOXES + i] - ref[(4 + c) * BOXES + i]) * 40);
          if (s < 0.25) continue;
          for (let k = 0; k < 4; k++) diff = Math.max(diff, Math.abs(out[k * BOXES + i] - ref[k * BOXES + i]));
        }
      } else {
        ref = Float32Array.from(out);
      }
      // diff 單位：像素（分數差 ×40，0.05 分 = 2 像素）
      const ok = diff <= 4;
      results.push({ ep, label: BACKENDS[ep], ms, diff, ok });
      if (ok && (!best || ms < best.ms)) {
        best?.det.release();
        best = { det, ms };
        session = null;   // 留著用
      }
    } catch (e) {
      console.warn(ep, e);
      results.push({ ep, label: BACKENDS[ep], error: String(e.message || e) });
    } finally {
      if (session && (!best || best.det.session !== session)) session.release?.();
    }
  }
  if (!best) throw new Error("所有硬體都無法執行模型");
  return { detector: best.det, results };
}

/** YOLOE 自訂物品：兩個輸入（影像 + 每種物品的文字特徵），最多 16 種 */
export class CustomDetector {
  static K = 16;
  static THRESHOLD = 0.30;

  constructor(session, ep) {
    this.session = session; this.ep = ep;
    this.cls = new Float32Array(CustomDetector.K * Vocab.DIM);
    this.slots = [];
  }

  static async open(ep) {
    const bytes = await fetchModel("custom_yoloe.onnx");
    const r = await createSessionWithFallback(bytes, ep);
    return new CustomDetector(r.session, r.ep);
  }

  setItems(items) {
    const list = items.slice(0, CustomDetector.K);
    if (list.join() === this.slots.join()) return;
    this.cls.fill(0);
    list.forEach((idx, i) => this.cls.set(Vocab.vectors.subarray(idx * Vocab.DIM, (idx + 1) * Vocab.DIM), i * Vocab.DIM));
    this.slots = list;
  }

  async detect(input) {
    if (!this.slots.length) return [];
    const r = await this.session.run({
      images: new ort.Tensor("float32", input.data, [1, 3, SIZE, SIZE]),
      cls_pe: new ort.Tensor("float32", this.cls, [1, CustomDetector.K, Vocab.DIM]),
    });
    const n = this.slots.length;
    return decode(r.output0.data, n, input.lb, CustomDetector.THRESHOLD, (c) => Vocab.BASE + this.slots[c], 20);
  }

  release() { this.session?.release?.(); this.session = null; }
}
