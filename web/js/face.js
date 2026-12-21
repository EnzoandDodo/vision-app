// 人臉：YuNet 偵測 → 追蹤 → SFace 特徵 → 比對名單（和 Android 版 FacePipeline.kt 相同規則）
// 只認得「已登記、同意登記」的人；其他人一律顯示「陌生人」，不做任何身分查詢。
import { ort, fetchModel, createSessionWithFallback } from "./runtime.js";
import { l2normalize } from "./storage.js";

const W = 320, H = 256;
const STRIDES = [8, 16, 32];
const SCORE_THRESHOLD = 0.6, NMS_THRESHOLD = 0.3;
const TEMPLATE = [38.2946, 51.6963, 73.5318, 51.5014, 56.0252, 71.7366, 41.5493, 92.3655, 70.7299, 92.2041];

const STRANGER_RECHECK_MS = 700, KNOWN_RECHECK_MS = 2000, MAX_EMBEDS_PER_FRAME = 2, MAX_MISSES = 5;
const ENROLL_SAMPLES = 5, ENROLL_INTERVAL_MS = 400, ENROLL_TIMEOUT_MS = 20000, ENROLL_MIN_FACE_PX = 60;
export const MATCH_THRESHOLD = 0.363;   // OpenCV 建議的 SFace cosine 門檻

function faceIou(a, b) {
  const iw = Math.max(0, Math.min(a.x + a.w, b.x + b.w) - Math.max(a.x, b.x));
  const ih = Math.max(0, Math.min(a.y + a.h, b.y + b.h) - Math.max(a.y, b.y));
  const inter = iw * ih;
  return inter / (a.w * a.h + b.w * b.h - inter);
}

/** 5 個特徵點 → ArcFace 範本的相似變換（最小平方法），回傳 [a, b, tx, ty] */
export function similarity(src) {
  let psx = 0, psy = 0, qsx = 0, qsy = 0;
  for (let i = 0; i < 5; i++) { psx += src[2 * i]; psy += src[2 * i + 1]; qsx += TEMPLATE[2 * i]; qsy += TEMPLATE[2 * i + 1]; }
  psx /= 5; psy /= 5; qsx /= 5; qsy /= 5;
  let den = 0, na = 0, nb = 0;
  for (let i = 0; i < 5; i++) {
    const px = src[2 * i] - psx, py = src[2 * i + 1] - psy;
    const qx = TEMPLATE[2 * i] - qsx, qy = TEMPLATE[2 * i + 1] - qsy;
    den += px * px + py * py; na += px * qx + py * qy; nb += px * qy - py * qx;
  }
  const a = na / den, b = nb / den;
  return [a, b, qsx - (a * psx - b * psy), qsy - (b * psx + a * psy)];
}

export class FacePipeline {
  constructor(det, emb, db) {
    this.det = det; this.emb = emb; this.db = db;
    this.tracks = []; this.nextId = 1;
    this.enrollName = null; this.samples = []; this.onEnrollStatus = null;
    this.c1 = Object.assign(document.createElement("canvas"), { width: W, height: H });
    this.x1 = this.c1.getContext("2d", { willReadFrequently: true });
    this.c2 = Object.assign(document.createElement("canvas"), { width: 112, height: 112 });
    this.x2 = this.c2.getContext("2d", { willReadFrequently: true });
  }

  static async open(ep, db) {
    const [a, b] = await Promise.all([fetchModel("yunet_256x320.onnx"), fetchModel("sface.onnx")]);
    const det = await createSessionWithFallback(a, ep === "webgpu" ? "webgpu" : "wasm");
    const emb = await createSessionWithFallback(b, ep === "webgpu" ? "webgpu" : "wasm");
    return new FacePipeline(det.session, emb.session, db);
  }

  get isEnrolling() { return this.enrollName !== null; }
  startEnroll(name) { this.enrollName = name; this.samples = []; this.enrollStart = performance.now(); this.lastSample = 0; }
  cancelEnroll() { if (this.enrollName) { this.enrollName = null; this.onEnrollStatus?.("已取消登記", true); } }

  async detect(frame) {
    const upW = frame.width, upH = frame.height;
    const s = Math.min(W / upW, H / upH);
    this.x1.fillStyle = "#000";
    this.x1.fillRect(0, 0, W, H);
    this.x1.drawImage(frame, 0, 0, upW * s, upH * s);
    const px = this.x1.getImageData(0, 0, W, H).data;
    const n = W * H, data = new Float32Array(3 * n);
    for (let i = 0, j = 0; i < n; i++, j += 4) {   // BGR 0..255
      data[i] = px[j + 2]; data[n + i] = px[j + 1]; data[2 * n + i] = px[j];
    }
    const o = await this.det.run({ [this.det.inputNames[0]]: new ort.Tensor("float32", data, [1, 3, H, W]) });
    const faces = [];
    for (const stride of STRIDES) {
      const cls = o["cls_" + stride].data, obj = o["obj_" + stride].data;
      const bbox = o["bbox_" + stride].data, kps = o["kps_" + stride].data;
      const cols = W / stride;
      for (let idx = 0; idx < cls.length; idx++) {
        const score = Math.sqrt(Math.min(Math.max(cls[idx], 0), 1) * Math.min(Math.max(obj[idx], 0), 1));
        if (score < SCORE_THRESHOLD) continue;
        const r = Math.floor(idx / cols), c = idx % cols;
        const cx = (c + bbox[idx * 4]) * stride, cy = (r + bbox[idx * 4 + 1]) * stride;
        const w = Math.exp(bbox[idx * 4 + 2]) * stride, h = Math.exp(bbox[idx * 4 + 3]) * stride;
        const lm = new Float32Array(10);
        for (let k = 0; k < 5; k++) {
          lm[2 * k] = (kps[idx * 10 + 2 * k] + c) * stride / s;
          lm[2 * k + 1] = (kps[idx * 10 + 2 * k + 1] + r) * stride / s;
        }
        faces.push({ x: (cx - w / 2) / s, y: (cy - h / 2) / s, w: w / s, h: h / s, score, lm });
      }
    }
    faces.sort((a, b) => b.score - a.score);
    const keep = [];
    for (const f of faces) if (!keep.some((k) => faceIou(k, f) > NMS_THRESHOLD)) keep.push(f);
    return keep;
  }

  async embed(frame, face) {
    const [a, b, tx, ty] = similarity(face.lm);
    const x = this.x2;
    x.setTransform(1, 0, 0, 1, 0, 0);
    x.fillStyle = "#000";
    x.fillRect(0, 0, 112, 112);
    x.setTransform(a, b, -b, a, tx, ty);
    x.drawImage(frame, 0, 0);
    x.setTransform(1, 0, 0, 1, 0, 0);
    const px = x.getImageData(0, 0, 112, 112).data;
    const n = 112 * 112, data = new Float32Array(3 * n);
    for (let i = 0, j = 0; i < n; i++, j += 4) {   // RGB 0..255
      data[i] = px[j]; data[n + i] = px[j + 1]; data[2 * n + i] = px[j + 2];
    }
    const o = await this.emb.run({ [this.emb.inputNames[0]]: new ort.Tensor("float32", data, [1, 3, 112, 112]) });
    return l2normalize(o[this.emb.outputNames[0]].data);
  }

  /** personPresent：YOLO 有看到人才跑（省電）。回傳 {faces, ms} */
  async process(frame, personPresent) {
    const t0 = performance.now();
    const now = t0;
    if (!personPresent && !this.enrollName) { this.tracks = []; return { faces: [], ms: 0 }; }
    const upW = frame.width, upH = frame.height;
    const faces = await this.detect(frame);
    let labels;
    if (this.enrollName) {
      const name = this.enrollName;
      await this.enroll(name, frame, faces, now);
      labels = faces.map((f) => this.label(f, upW, upH, "ENROLLING", name, 0));
    } else {
      labels = await this.recognize(frame, faces, now, upW, upH);
    }
    return { faces: labels, ms: performance.now() - t0 };
  }

  async enroll(name, frame, faces, now) {
    const st = this.onEnrollStatus;
    if (now - this.enrollStart > ENROLL_TIMEOUT_MS) { this.enrollName = null; st?.("登記逾時，請再試一次", true); return; }
    const n = this.samples.length;
    if (!faces.length) st?.(`登記「${name}」：找不到臉（${n}/${ENROLL_SAMPLES}）`, false);
    else if (faces.length > 1) st?.(`登記「${name}」：畫面中只能有一張臉`, false);
    else if (faces[0].w < ENROLL_MIN_FACE_PX) st?.(`登記「${name}」：請靠近一點`, false);
    else if (now - this.lastSample >= ENROLL_INTERVAL_MS) {
      this.samples.push(await this.embed(frame, faces[0]));
      this.lastSample = now;
      const k = this.samples.length;
      if (k >= ENROLL_SAMPLES) {
        await this.db.add(name, this.samples);
        this.enrollName = null; this.tracks = [];
        st?.(`已登記「${name}」`, true);
      } else st?.(`登記「${name}」：請慢慢左右轉頭（${k}/${ENROLL_SAMPLES}）`, false);
    }
  }

  async recognize(frame, faces, now, upW, upH) {
    const matched = new Set(), current = [];
    for (const f of faces) {
      let best = null, bestIou = 0.3;
      for (const t of this.tracks) {
        if (matched.has(t)) continue;
        const v = faceIou(t.face, f);
        if (v > bestIou) { bestIou = v; best = t; }
      }
      const t = best ? Object.assign(best, { face: f, misses: 0 })
        : { id: this.nextId++, face: f, name: null, similarity: 0, checked: false, lastEmbed: 0, misses: 0, strangerStreak: 0 };
      matched.add(t); current.push(t);
    }
    for (const t of this.tracks) if (!matched.has(t) && ++t.misses <= MAX_MISSES) current.push(t);
    this.tracks = current;

    const due = this.tracks.filter((t) => t.misses === 0 && this.needsCheck(t, now))
      .sort((a, b) => (a.checked - b.checked) || (a.lastEmbed - b.lastEmbed));
    for (const t of due.slice(0, MAX_EMBEDS_PER_FRAME)) {
      const e = await this.embed(frame, t.face);
      const m = this.db.match(e);
      t.name = m?.name ?? null;
      t.strangerStreak = m ? 0 : t.strangerStreak + 1;
      t.emb = m ? null : e;
      t.similarity = m?.similarity ?? this.db.bestSimilarity(e);
      t.checked = true; t.lastEmbed = now;
    }
    return this.tracks.filter((t) => t.misses === 0).map((t) => {
      const state = !t.checked ? "PENDING" : t.name ? "KNOWN" : "STRANGER";
      return this.label(t.face, upW, upH, state, t.name, t.similarity, t.id, t.strangerStreak >= 2, state === "STRANGER" ? t.emb : null);
    });
  }

  needsCheck(t, now) {
    if (!t.checked) return true;
    return now - t.lastEmbed >= (t.name ? KNOWN_RECHECK_MS : STRANGER_RECHECK_MS);
  }

  label(f, upW, upH, state, name, sim, trackId = 0, confirmedStranger = false, embedding = null) {
    const c = (v) => Math.min(Math.max(v, 0), 1);
    return { left: c(f.x / upW), top: c(f.y / upH), right: c((f.x + f.w) / upW), bottom: c((f.y + f.h) / upH),
      state, name, similarity: sim, trackId, confirmedStranger, embedding };
  }

  release() { this.det?.release?.(); this.emb?.release?.(); }
}
