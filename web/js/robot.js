// 居家機器人功能（規則和 Android 版 Scene.kt、SceneMonitor.kt、FallDetector.kt、DepthEstimator.kt 相同）：
//  - 認房間：先比對教過的房間，沒教過就用內建房間種類（客廳、廚房…）
//  - 危險：火焰／濃煙、地上有水（連續 4 次裡 3 次超過門檻才算）
//  - 檢查點：教過的門、窗、燈、爐火的狀態；晚上或沒人時提醒
//  - 單鏡頭估距離（公尺）
//  - 跌倒／躺在地上不動（MediaPipe 姿勢模型）
// 房間和檢查點只存影像特徵（數字），不存照片，只在這台裝置。
import { settings } from "./settings.js";
import { fetchModel, fetchModelText, fetchModelBuffer } from "./runtime.js";
import { idb, f32ToB64, b64ToF32 } from "./storage.js";
import { mediapipeFileset } from "./pet.js";
import { PoseLandmarker } from "../vendor/mediapipe/vision_bundle.mjs";

const DIM = 512;
export const SCENE_EVERY_MS = 1000, TEACH_EVERY_MS = 500, DEPTH_EVERY_MS = 1000;
const ROOM_MIN = 0.75, ROOM_MARGIN = 0.02, ZERO_SHOT_MIN = 0.6, CHECK_MIN = 0.82, HAZARD_MIN = 0.6;
export const ROOM_SAMPLES = 20, STATE_SAMPLES = 10;
const MAX_SAMPLES = 40;
export const REMIND_NONE = 0, REMIND_NIGHT = 1, REMIND_UNATTENDED = 2;

const dot = (a, b, off = 0) => { let s = 0; for (let i = 0; i < a.length; i++) s += a[i] * b[off + i]; return s; };
const normalize = (v) => { const n = Math.hypot(...v) || 1; return v.map((x) => x / n); };

// ---------------- 背景執行緒（場景特徵、距離圖） ----------------
class RobotModels {
  constructor(wantGpu) {
    this.worker = new Worker(new URL("./robot_worker.js", import.meta.url), { type: "module" });
    this.pending = new Map(); this.nextId = 1; this.ep = {}; this.onProgress = null;
    this.worker.onmessage = (e) => {
      const m = e.data;
      if (m.type === "progress") { this.onProgress?.(m.got, m.total, m.label); return; }
      if (m.type === "loaded") { this.ep[m.name] = m.ep; console.info("居家模型", m.name, m.ep, m.note); return; }
      const p = this.pending.get(m.id);
      if (!p) return;
      this.pending.delete(m.id);
      if (m.type === "error") p.reject(new Error(m.message)); else p.resolve(m);
    };
    this.worker.postMessage({ type: "init", wantGpu });
  }
  call(type, data) {
    return new Promise((resolve, reject) => {
      const id = this.nextId++;
      this.pending.set(id, { resolve, reject });
      this.worker.postMessage({ type, id, data }, [data.buffer]);
    });
  }
  release() { this.worker.terminate(); for (const p of this.pending.values()) p.reject(new Error("已關閉")); this.pending.clear(); }
}

let models = null;
export function robotModels(wantGpu) { return (models ??= new RobotModels(wantGpu)); }
export function releaseRobotModels() { models?.release(); models = null; }

/** canvas → NCHW 0..1 */
export function toNCHW(ctx, size) {
  const d = ctx.getImageData(0, 0, size, size).data, hw = size * size, out = new Float32Array(3 * hw);
  for (let i = 0; i < hw; i++) { out[i] = d[i * 4] / 255; out[hw + i] = d[i * 4 + 1] / 255; out[2 * hw + i] = d[i * 4 + 2] / 255; }
  return out;
}

export const canvas2d = (w, h) => {
  const c = typeof OffscreenCanvas !== "undefined" ? new OffscreenCanvas(w, h) : Object.assign(document.createElement("canvas"), { width: w, height: h });
  return c.getContext("2d", { willReadFrequently: true });
};

// ---------------- 場景文字特徵 ----------------
export const SceneVocab = {
  kinds: [], keys: [], names: [], vecs: null, logitScale: 100,
  async load() {
    if (this.vecs) return this;
    const j = JSON.parse(await fetchModelText("scene_vocab.json"));
    const bin = await fetchModelBuffer("scene_vocab.bin");
    if (bin.byteLength !== j.kinds.length * DIM * 4) throw new Error("scene_vocab.bin 大小不符");
    Object.assign(this, { kinds: j.kinds, keys: j.keys, names: j.names, logitScale: j.logitScale ?? 100, vecs: new Float32Array(bin) });
    return this;
  },
  /** 先生／小姐：只在 gender 的描述之間比，夠確定才回傳名稱，不確定回傳 null */
  gender(e, min = 0.85) {
    const idx = this.kinds.map((k, i) => (k === "gender" ? i : -1)).filter((i) => i >= 0);
    if (!idx.length) return null;
    const s = idx.map((i) => dot(e, this.vecs, i * DIM) * this.logitScale), m = Math.max(...s);
    const by = {}, name = {};
    idx.forEach((i, j) => { by[this.keys[i]] = (by[this.keys[i]] || 0) + Math.exp(s[j] - m); name[this.keys[i]] = this.names[i]; });
    const sum = Object.values(by).reduce((a, b) => a + b, 0);
    const [k, v] = Object.entries(by).sort((a, b) => b[1] - a[1])[0];
    return v / sum >= min ? name[k] : null;
  },
  probs(e) {
    const s = this.kinds.map((k, i) => (k === "gender" ? -Infinity : dot(e, this.vecs, i * DIM) * this.logitScale));
    const m = Math.max(...s), ex = s.map((v) => Math.exp(v - m)), sum = ex.reduce((a, b) => a + b, 0);
    return ex.map((v) => v / sum);
  },
  hazards(p) {
    const out = {};
    p.forEach((v, i) => { if (this.kinds[i] === "hazard") out[this.keys[i]] = (out[this.keys[i]] || 0) + v; });
    return out;
  },
  room(e) {
    const idx = this.kinds.map((k, i) => (k === "room" ? i : -1)).filter((i) => i >= 0);
    if (!idx.length) return null;
    const s = idx.map((i) => dot(e, this.vecs, i * DIM) * this.logitScale);
    const m = Math.max(...s), ex = s.map((v) => Math.exp(v - m)), sum = ex.reduce((a, b) => a + b, 0);
    const best = s.indexOf(m);
    return { name: this.names[idx[best]], prob: ex[best] / sum };
  },
};

// ---------------- 教過的房間和檢查點（IndexedDB，只存特徵） ----------------
const score = (vecs, e, top = 3) => {
  if (!vecs.length) return -1;
  const s = vecs.map((v) => dot(e, v)).sort((a, b) => b - a).slice(0, top);
  return s.reduce((a, b) => a + b, 0) / s.length;
};

export const places = {
  rooms: [],          // {name, vecs: [Float32Array]}
  checkpoints: [],    // {name, room, states: [{name, vecs}], remindState, remindMode, lastState, lastSeen}
  loaded: false,
  async load() {
    if (this.loaded) return this;
    try {
      const d = await idb.get("kv", "home_places");
      const samples = (s) => ({ name: s.name, vecs: s.vecs.map(b64ToF32) });
      this.rooms = (d?.rooms || []).map(samples);
      this.checkpoints = (d?.checkpoints || []).map((c) => ({ ...c, states: c.states.map(samples) }));
    } catch (e) { console.error("讀取房間／檢查點失敗", e); }
    this.loaded = true;
    return this;
  },
  save() {
    const samples = (s) => ({ name: s.name, vecs: s.vecs.map(f32ToB64) });
    return idb.set("kv", "home_places", {
      rooms: this.rooms.map(samples),
      checkpoints: this.checkpoints.map((c) => ({ ...c, states: c.states.map(samples) })),
    }).catch((e) => console.error("儲存房間／檢查點失敗", e));
  },
  async clear() { this.rooms = []; this.checkpoints = []; await idb.del("kv", "home_places"); },
  room(name) { return this.rooms.find((r) => r.name === name); },
  checkpoint(name) { return this.checkpoints.find((c) => c.name === name); },
  removeRoom(name) { this.rooms = this.rooms.filter((r) => r.name !== name); return this.save(); },
  removeCheckpoint(name) { this.checkpoints = this.checkpoints.filter((c) => c.name !== name); return this.save(); },
  add(target, e) { target.vecs.push(e); while (target.vecs.length > MAX_SAMPLES) target.vecs.shift(); },
  roomFor(name) { let r = this.room(name); if (!r) this.rooms.push((r = { name, vecs: [] })); return r; },
  stateFor(cp, state) { let s = cp.states.find((x) => x.name === state); if (!s) cp.states.push((s = { name: state, vecs: [] })); return s; },
  checkpointFor(name, room, template = {}) {
    let c = this.checkpoint(name);
    if (!c) this.checkpoints.push((c = { name, room, states: [], remindState: null, remindMode: REMIND_NIGHT, lastState: null, lastSeen: 0, ...template }));
    return c;
  },
  bestRoom(e) {
    if (!this.rooms.length) return null;
    const s = this.rooms.map((r) => [r.name, score(r.vecs, e)]).sort((a, b) => b[1] - a[1]);
    return { name: s[0][0], score: s[0][1], margin: s[0][1] - (s[1]?.[1] ?? 0) };
  },
  matchCheckpoint(e, min) {
    let best = null;
    for (const c of this.checkpoints) {
      if (c.states.length < 2) continue;
      const s = c.states.map((st) => [st.name, score(st.vecs, e)]).sort((a, b) => b[1] - a[1]);
      if (s[0][1] < min || s[0][1] - s[1][1] < 0.005) continue;
      if (!best || s[0][1] > best.score) best = { cp: c, state: s[0][0], score: s[0][1] };
    }
    return best;
  },
};

// ---------------- 場景辨識 ----------------
export class SceneMonitor {
  /** events: {onAlert(key, message, cooldownMs), onRoomChanged(room), onTeach(text, done)} */
  constructor(wantGpu, events) {
    this.models = robotModels(wantGpu);
    this.events = events;
    this.ctx = canvas2d(256, 256);
    this.busy = false; this.lastRun = 0; this.error = null; this.lastMs = 0;
    this.room = null; this.roomTaught = false; this.hazards = {}; this.lastCheckpoint = null;
    this.personSeenAt = 0; this.teach = null; this.teachCount = 0;
    this.recentRooms = []; this.hazardHist = {}; this.stateSince = {};
    this.ready = Promise.all([SceneVocab.load(), places.load()]).catch((e) => { this.error = String(e.message || e); });
  }
  get isTeaching() { return this.teach !== null; }
  startTeach(t) { this.teachCount = 0; this.teach = t; }
  cancelTeach() { if (this.teach) { this.teach = null; this.events.onTeach("已取消", true); } }

  /** 每幀呼叫：時間到、背景沒在忙，就取中間的 256×256 交給背景執行緒 */
  offer(frame) {
    if (this.error) return;
    const now = performance.now();
    if (this.busy || now - this.lastRun < (this.teach ? TEACH_EVERY_MS : SCENE_EVERY_MS)) return;
    this.lastRun = now;
    this.busy = true;
    const s = 256 / Math.min(frame.width, frame.height), w = frame.width * s, h = frame.height * s;
    this.ctx.drawImage(frame, (256 - w) / 2, (256 - h) / 2, w, h);
    const data = toNCHW(this.ctx, 256);
    (async () => {
      await this.ready;
      if (this.error) return;
      const r = await this.models.call("embed", data);
      this.lastMs = r.ms;
      this.handle(normalize(r.out), performance.now());
    })().catch((e) => { console.error("場景辨識失敗", e); this.error = String(e.message || e); })
      .finally(() => { this.busy = false; });
  }

  handle(e, now) {
    if (this.teach) { this.doTeach(this.teach, e); return; }

    // ---- 房間 ----
    const best = places.bestRoom(e);
    let raw = null;
    if (best && best.score >= ROOM_MIN && best.margin >= ROOM_MARGIN) raw = [best.name, true];
    else { const z = SceneVocab.room(e); if (z && z.prob >= ZERO_SHOT_MIN) raw = [z.name, false]; }
    this.recentRooms.push(raw);
    while (this.recentRooms.length > 5) this.recentRooms.shift();
    const counts = new Map();
    for (const r of this.recentRooms) if (r) { const k = r.join("|"); counts.set(k, (counts.get(k) || 0) + 1); }
    let top = null;
    for (const [k, v] of counts) if (!top || v > top[1]) top = [k, v];
    let next;
    if (top && top[1] >= 3) { const [n, t] = top[0].split("|"); next = [n, t === "true"]; }
    else if (this.room && [...counts].some(([k, v]) => k.split("|")[0] === this.room && v >= 2)) next = [this.room, this.roomTaught];
    else if (this.recentRooms.length >= 5 && !counts.size) next = null;
    else next = this.room ? [this.room, this.roomTaught] : null;
    if ((next?.[0] ?? null) !== this.room) {
      this.room = next?.[0] ?? null;
      this.roomTaught = next?.[1] ?? false;
      this.events.onRoomChanged(this.room);
    }

    // ---- 危險 ----
    const hz = SceneVocab.hazards(SceneVocab.probs(e));
    this.hazards = hz;
    for (const [key, p] of Object.entries(hz)) {
      const hist = (this.hazardHist[key] ??= []);
      hist.push(p);
      while (hist.length > 4) hist.shift();
      if (hist.filter((v) => v >= HAZARD_MIN).length < 3) continue;
      const where = this.room ? `（${this.room}）` : "";
      if (key === "fire" && settings.robotFireAlert) this.events.onAlert("scene_fire", `🔥 可能有火焰或濃煙${where}`, 120000);
      if (key === "water" && settings.robotWaterAlert) this.events.onAlert("scene_water", `💧 地上可能有水${where}`, 600000);
    }

    // ---- 檢查點 ----
    const m = places.matchCheckpoint(e, CHECK_MIN);
    if (!m) return;
    const { cp, state } = m;
    this.lastCheckpoint = [cp.name, state];
    const wall = Date.now(), changed = cp.lastState !== state;
    if (changed) this.stateSince[cp.name] = now;
    if (changed || wall - cp.lastSeen > 60000) {
      cp.lastState = state; cp.lastSeen = wall;
      if (this.room && !cp.room) cp.room = this.room;
      places.save();
    } else cp.lastSeen = wall;
    if (state !== cp.remindState) return;
    const label = `🏠 ${cp.name}：${state}${cp.room ? `（${cp.room}）` : ""}`;
    if (cp.remindMode === REMIND_NIGHT) {
      if (isNight()) this.events.onAlert("cp_" + cp.name, label, 6 * 3600000);
    } else if (cp.remindMode === REMIND_UNATTENDED) {
      const limit = settings.robotUnattendedMinutes * 60000;
      const since = (this.stateSince[cp.name] ??= now);
      if (now - since >= limit && now - this.personSeenAt >= limit) {
        this.events.onAlert("cp_" + cp.name, `${label}，但 ${settings.robotUnattendedMinutes} 分鐘沒看到人`, 600000);
      }
    }
  }

  doTeach(t, e) {
    if (t.room !== undefined && t.state === undefined) {
      places.add(places.roomFor(t.room), e);
      if (++this.teachCount >= ROOM_SAMPLES) {
        this.teach = null; places.save(); this.recentRooms = [];
        this.events.onTeach(`✅ 記住了「${t.room}」（教得越多個角度越準）`, true);
      } else this.events.onTeach(`📍 教房間「${t.room}」：${this.teachCount}/${ROOM_SAMPLES}\n請慢慢轉一圈，讓鏡頭看到房間各個方向`, false);
    } else {
      const cp = places.checkpointFor(t.checkpoint, t.cpRoom || "");
      places.add(places.stateFor(cp, t.state), e);
      if (++this.teachCount >= STATE_SAMPLES) {
        this.teach = null; places.save();
        this.events.onTeach(`✅ 記住了「${t.checkpoint}：${t.state}」`, true);
      } else this.events.onTeach(`🏠 教「${t.checkpoint}：${t.state}」：${this.teachCount}/${STATE_SAMPLES}\n鏡頭對著它，稍微移動一點角度`, false);
    }
  }
}

export function isNight() {
  const h = new Date().getHours(), start = settings.robotNightHour;
  return start > 6 ? h >= start || h < 6 : h >= start && h < 6;
}

// ---------------- 單鏡頭估距離 ----------------
export const GRID = 77;
export class DepthEstimator {
  constructor(wantGpu) {
    this.models = robotModels(wantGpu);
    this.ctx = canvas2d(308, 308);
    this.busy = false; this.lastRun = 0; this.map = null; this.mapAt = 0; this.lastMs = 0; this.error = null;
  }
  get ep() { return this.models.ep.depth; }
  offer(frame) {
    if (this.error) return;
    const now = performance.now();
    if (this.busy || now - this.lastRun < DEPTH_EVERY_MS) return;
    this.lastRun = now; this.busy = true;
    this.ctx.drawImage(frame, 0, 0, 308, 308);   // 不保持比例（模型就是這樣校正的）
    this.models.call("depth", toNCHW(this.ctx, 308))
      .then((r) => { this.map = r.out; this.mapAt = performance.now(); this.lastMs = r.ms; })
      .catch((e) => { console.error("距離估計失敗", e); this.error = String(e.message || e); })
      .finally(() => { this.busy = false; });
  }
  /** 框（0..1）的距離（公尺）：框中間偏下取較近的 30%；沒有距離圖或太舊回傳 null */
  distance(o) {
    const m = this.map;
    if (!m || performance.now() - this.mapAt > 3000) return null;
    const w = o.right - o.left, h = o.bottom - o.top, cl = (v, lo) => Math.min(Math.max(Math.floor(v * GRID), lo), GRID - 1);
    const x0 = cl(o.left + w * 0.25, 0), x1 = cl(o.right - w * 0.25, x0);
    const y0 = cl(o.top + h * 0.4, 0), y1 = cl(o.bottom - h * 0.05, y0);
    const v = [];
    for (let y = y0; y <= y1; y++) for (let x = x0; x <= x1; x++) v.push(m[y * GRID + x]);
    v.sort((a, b) => a - b);
    return v[Math.min(Math.floor(v.length * 0.3), v.length - 1)];
  }
}

// ---------------- 跌倒／躺在地上 ----------------
// 跌倒時臀部一下子會移動很多（站→地上約畫面高的 3 成），追蹤距離要放寬，不然會當成另一個人
const TRACK_DIST = 0.6;
const POSE_W = 256, UPRIGHT = 35, LYING = 60, FALL_WINDOW_MS = 1500, FALL_DROP = 0.10, MOVE_STILL = 0.03;

export class FallDetector {
  constructor(landmarker) {
    this.landmarker = landmarker; this.tracks = []; this.lastTs = 0;
    this.ctx = null;
  }
  static async open(useGpu) {
    const fs = await mediapipeFileset();
    const buf = await fetchModel("pose_landmarker_lite.task");
    const mk = (delegate) => PoseLandmarker.createFromOptions(fs, {
      baseOptions: { modelAssetBuffer: buf, delegate }, runningMode: "VIDEO", numPoses: 2,
      minPoseDetectionConfidence: 0.5, minPosePresenceConfidence: 0.5, minTrackingConfidence: 0.5,
    });
    let lm;
    try { lm = await mk(useGpu ? "GPU" : "CPU"); } catch (e) { if (!useGpu) throw e; console.warn("姿勢模型 GPU 失敗，改用 CPU", e); lm = await mk("CPU"); }
    return new FallDetector(lm);
  }

  /** frame：轉正後的畫面。回傳 {people, fall, lying, lyingMs, ms} */
  process(frame) {
    const t0 = performance.now();
    const h = Math.round(frame.height * POSE_W / frame.width);
    if (!this.ctx || this.ctx.canvas.height !== h) this.ctx = canvas2d(POSE_W, h);
    this.ctx.drawImage(frame, 0, 0, POSE_W, h);
    let ts = performance.now();
    if (ts <= this.lastTs) ts = this.lastTs + 1;
    this.lastTs = ts;
    const r = this.landmarker.detectForVideo(this.ctx.canvas, ts);
    return { ...this.analyze(r.landmarks || [], h / POSE_W, performance.now()), ms: performance.now() - t0 };
  }

  /** 和 Android 版相同的判斷（分開寫方便測試）。aspect = 高/寬，y 換成「畫面寬」單位 */
  analyze(all, aspect, now) {
    const people = [];
    let fall = null, lying = null, lyingMs = 0;
    for (const lm of all) {
      const vis = (i) => lm[i].visibility ?? 0;
      if (Math.min(vis(11), vis(12)) < 0.4 && Math.min(vis(23), vis(24)) < 0.4) continue;
      const sx = (lm[11].x + lm[12].x) / 2, sy = (lm[11].y + lm[12].y) / 2 * aspect;
      const hx = (lm[23].x + lm[24].x) / 2, hy = (lm[23].y + lm[24].y) / 2 * aspect;
      const angle = Math.atan2(Math.abs(sx - hx), hy - sy) * 180 / Math.PI;
      const pts = lm.filter((p) => (p.visibility ?? 0) > 0.3);
      if (pts.length < 6) continue;
      const c01 = (v) => Math.min(Math.max(v, 0), 1);
      const box = { left: c01(Math.min(...pts.map((p) => p.x))), top: c01(Math.min(...pts.map((p) => p.y))),
        right: c01(Math.max(...pts.map((p) => p.x))), bottom: c01(Math.max(...pts.map((p) => p.y))) };
      const isLying = angle > LYING;
      const p = { box, angle, lying: isLying, hipX: hx, hipY: hy / aspect };

      let tr = null, bestD = TRACK_DIST;
      for (const t of this.tracks) { const d = Math.hypot(t.x - hx, t.y - hy); if (d < bestD) { bestD = d; tr = t; } }
      if (!tr) this.tracks.push((tr = { x: hx, y: hy, hist: [], lyingSince: 0, stillSince: 0, seenAt: 0 }));
      const moved = Math.hypot(tr.x - hx, tr.y - hy);
      tr.x = hx; tr.y = hy; tr.seenAt = now;
      tr.hist.push({ t: now, angle, hipY: hy });
      while (tr.hist.length && now - tr.hist[0].t > 2000) tr.hist.shift();

      if (isLying) {
        if (!tr.lyingSince) tr.lyingSince = now;
        if (moved > MOVE_STILL || !tr.stillSince) tr.stillSince = now;
        if (tr.hist.some((s) => now - s.t <= FALL_WINDOW_MS && s.angle < UPRIGHT && hy - s.hipY > FALL_DROP)) fall = p;
        const still = now - tr.stillSince;
        if (still > lyingMs || !lying) { lyingMs = Math.max(lyingMs, still); lying = p; }
      } else { tr.lyingSince = 0; tr.stillSince = 0; }
      people.push(p);
    }
    this.tracks = this.tracks.filter((t) => now - t.seenAt <= 3000);
    return { people, fall, lying, lyingMs };
  }

  release() { this.landmarker?.close(); }
}
