// 寵物個體辨識：MediaPipe Image Embedder（mobilenet_v3_small，和手機版同一個模型）
// 只在畫面上有貓狗時才跑；每隻每 2 秒確認一次。
import { FilesetResolver, ImageEmbedder, GestureRecognizer } from "../vendor/mediapipe/vision_bundle.mjs";
import { fetchModel } from "./runtime.js";
import { CAT, DOG, NAMES } from "./labels.js";
import { l2normalize } from "./storage.js";

let fileset = null;
export async function mediapipeFileset() {
  if (!fileset) fileset = FilesetResolver.forVisionTasks(new URL("../vendor/mediapipe/wasm", import.meta.url).href);
  return fileset;
}
export { GestureRecognizer };

export const PET_THRESHOLD = 0.60;
const MARGIN = 0.05, SIZE = 224, RECHECK_MS = 2000, ENROLL_SAMPLES = 8, ENROLL_INTERVAL_MS = 300,
  ENROLL_TIMEOUT_MS = 25000, ENROLL_MIN_PX = 80;
export const SPECIES = new Set([CAT, DOG]);
export const petKey = (cls, name) => `${cls}|${name}`;
export const petSpecies = (key) => parseInt(key.split("|")[0], 10);
export const petName = (key) => key.slice(key.indexOf("|") + 1);

export class PetPipeline {
  constructor(embedder, db) {
    this.embedder = embedder; this.db = db;
    this.states = new Map(); this.enrolling = null; this.samples = []; this.onEnrollStatus = null;
    this.canvas = Object.assign(document.createElement("canvas"), { width: SIZE, height: SIZE });
    this.ctx = this.canvas.getContext("2d");
  }

  static async open(db) {
    const fs = await mediapipeFileset();
    const buf = await fetchModel("pet_embedder.tflite");
    const embedder = await ImageEmbedder.createFromOptions(fs, {
      baseOptions: { modelAssetBuffer: buf, delegate: "CPU" },
      l2Normalize: true, quantize: false, runningMode: "IMAGE",
    });
    return new PetPipeline(embedder, db);
  }

  get isEnrolling() { return this.enrolling !== null; }
  startEnroll(cls, name) { this.enrolling = { cls, name }; this.samples = []; this.enrollStart = performance.now(); this.lastSample = 0; }
  cancelEnroll() { if (this.enrolling) { this.enrolling = null; this.onEnrollStatus?.("已取消登記", true); } }

  embed(frame, o) {
    const upW = frame.width, upH = frame.height;
    const cx = (o.left + o.right) / 2 * upW, cy = (o.top + o.bottom) / 2 * upH;
    const side = Math.max((o.right - o.left) * upW, (o.bottom - o.top) * upH) * 1.1;
    const c = this.ctx;
    c.fillStyle = "#000";
    c.fillRect(0, 0, SIZE, SIZE);
    c.drawImage(frame, cx - side / 2, cy - side / 2, side, side, 0, 0, SIZE, SIZE);
    const r = this.embedder.embed(this.canvas);
    return l2normalize(Float32Array.from(r.embeddings[0].floatEmbedding));
  }

  /** 回傳 Map(追蹤 id → "咪咪 87%") */
  async process(frame, objects) {
    const now = performance.now();
    const pets = objects.filter((o) => SPECIES.has(o.cls));
    if (this.enrolling) { await this.enroll(frame, pets, now); return new Map(); }
    const ids = new Set(pets.map((p) => p.id));
    for (const k of [...this.states.keys()]) if (!ids.has(k)) this.states.delete(k);
    if (!pets.length || !this.db.count()) return new Map();
    const due = pets.filter((o) => now - (this.states.get(o.id)?.lastCheck ?? -1e9) >= RECHECK_MS)
      .sort((a, b) => (this.states.get(a.id)?.lastCheck ?? 0) - (this.states.get(b.id)?.lastCheck ?? 0));
    for (const o of due.slice(0, 1)) {
      const e = this.embed(frame, o);
      const m = this.db.match(e, (k) => petSpecies(k) === o.cls, MARGIN);
      this.states.set(o.id, { name: m ? petName(m.name) : null, similarity: m?.similarity ?? 0, lastCheck: now });
    }
    const out = new Map();
    for (const o of pets) {
      const s = this.states.get(o.id);
      if (s?.name) out.set(o.id, `${s.name} ${Math.round(s.similarity * 100)}%`);
    }
    return out;
  }

  async enroll(frame, pets, now) {
    const { cls, name } = this.enrolling;
    const st = this.onEnrollStatus;
    const label = `登記${NAMES[cls]}「${name}」`;
    if (now - this.enrollStart > ENROLL_TIMEOUT_MS) { this.enrolling = null; st?.("登記逾時，請再試一次", true); return; }
    const same = pets.filter((p) => p.cls === cls);
    const n = this.samples.length;
    if (!same.length) st?.(`${label}：找不到${NAMES[cls]}（${n}/${ENROLL_SAMPLES}）`, false);
    else if (same.length > 1) st?.(`${label}：畫面中只能有一隻${NAMES[cls]}`, false);
    else if ((same[0].right - same[0].left) * frame.width < ENROLL_MIN_PX || (same[0].bottom - same[0].top) * frame.height < ENROLL_MIN_PX) {
      st?.(`${label}：請靠近一點`, false);
    } else if (now - this.lastSample >= ENROLL_INTERVAL_MS) {
      this.samples.push(this.embed(frame, same[0]));
      this.lastSample = now;
      if (this.samples.length >= ENROLL_SAMPLES) {
        await this.db.add(petKey(cls, name), this.samples);
        this.enrolling = null; this.states.clear();
        st?.(`已登記${NAMES[cls]}「${name}」`, true);
      } else st?.(`${label}：請拍不同角度（${this.samples.length}/${ENROLL_SAMPLES}）`, false);
    }
  }

  release() { this.embedder?.close(); }
}
