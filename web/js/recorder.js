// 錄影：乾淨的影片 + 每幀辨識記錄；回放時把框畫回去，並列出誰／什麼出現的時間軸。
// 影片存在這個瀏覽器的 App 私有空間（IndexedDB），要存到相簿要自己按「匯出」。
import { idb } from "./storage.js";
import { labelName } from "./labels.js";

const MAX_MS = 10 * 60 * 1000;            // 網頁版最長 10 分鐘（整段影片會先放在記憶體）
const TYPES = ["video/mp4;codecs=avc1", "video/mp4", "video/webm;codecs=vp9", "video/webm"];

export class Recorder {
  constructor() { this.rec = null; this.onChange = null; }
  get active() { return !!this.rec; }

  start(stream, frameW, frameH) {
    if (this.rec) return;
    const type = TYPES.find((t) => MediaRecorder.isTypeSupported?.(t)) || "";
    const vt = stream.getVideoTracks();
    const rec = new MediaRecorder(new MediaStream(vt), { mimeType: type || undefined, videoBitsPerSecond: 2_000_000 });
    this.chunks = [];
    this.log = [];
    this.type = rec.mimeType || type || "video/webm";
    this.frameW = frameW; this.frameH = frameH;
    this.startedAt = 0;
    rec.ondataavailable = (e) => e.data?.size && this.chunks.push(e.data);
    rec.onstart = () => { this.startedAt = performance.now(); this.onChange?.(true); };
    rec.onstop = () => this.finish();
    rec.start(1000);
    this.rec = rec;
    this.timer = setTimeout(() => this.stop(), MAX_MS);
  }

  stop() {
    clearTimeout(this.timer);
    if (this.rec && this.rec.state !== "inactive") this.rec.stop();
  }

  /** 每幀的辨識結果（座標是整個相機畫面的 0..1） */
  frame(objects, faces, petNames) {
    if (!this.rec || !this.startedAt) return;
    this.log.push({
      t: Math.round(performance.now() - this.startedAt),
      o: objects.map((o) => [o.cls, o.id, +o.score.toFixed(2), ...[o.left, o.top, o.right, o.bottom].map((v) => +v.toFixed(4)), petNames.get(o.id) || ""]),
      // 只存已登記的名字；陌生人不存任何身分資料
      f: faces.map((f) => [f.state, +f.similarity.toFixed(2), ...[f.left, f.top, f.right, f.bottom].map((v) => +v.toFixed(4)), f.state === "KNOWN" ? f.name : ""]),
    });
  }

  async finish() {
    const durationMs = this.startedAt ? performance.now() - this.startedAt : 0;
    const blob = new Blob(this.chunks, { type: this.type });
    const id = "rec_" + new Date().toISOString().replace(/[-:T]/g, "").slice(0, 15);
    this.rec = null;
    this.chunks = [];
    if (blob.size > 0) {
      await idb.set("blobs", id, blob);
      await idb.set("blobs", id + ".log", { frameW: this.frameW, frameH: this.frameH, durationMs, type: this.type, log: this.log });
      const list = (await idb.get("kv", "recordings")) || [];
      list.unshift({ id, time: Date.now(), durationMs, size: blob.size, type: this.type });
      await idb.set("kv", "recordings", list);
    }
    this.log = [];
    this.onChange?.(false, blob.size > 0 ? id : null);
  }
}

export const RecordingStore = {
  async list() { return (await idb.get("kv", "recordings")) || []; },
  video(id) { return idb.get("blobs", id); },
  log(id) { return idb.get("blobs", id + ".log"); },
  async remove(id) {
    await idb.del("blobs", id);
    await idb.del("blobs", id + ".log");
    await idb.set("kv", "recordings", (await this.list()).filter((r) => r.id !== id));
  },
  /** 時間軸：同一個人／東西 3 秒內再出現算同一段 */
  timeline(log) {
    const spans = new Map();
    for (const e of log) {
      const names = new Set();
      for (const o of e.o) if (o[0] !== 0) names.add(o[7] ? `${labelName(o[0])}：${o[7].replace(/ \d+%$/, "")}` : labelName(o[0]));
      for (const f of e.f) names.add(f[0] === "KNOWN" ? f[6] : f[0] === "STRANGER" ? "陌生人" : "人");
      for (const n of names) {
        const s = spans.get(n) || [];
        const last = s[s.length - 1];
        if (last && e.t - last[1] <= 3000) last[1] = e.t; else s.push([e.t, e.t]);
        spans.set(n, s);
      }
    }
    return [...spans.entries()].map(([name, s]) => ({ name, spans: s })).sort((a, b) => a.spans[0][0] - b.spans[0][0]);
  },
};

export function formatTime(ms) {
  const s = Math.floor(ms / 1000);
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, "0")}`;
}

/** 回放時找最接近的記錄（二分搜尋），超過 0.5 秒沒有記錄就不畫 */
export function entryAt(log, t) {
  let lo = 0, hi = log.length - 1, best = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (log[mid].t <= t) { best = mid; lo = mid + 1; } else hi = mid - 1;
  }
  if (best < 0 || t - log[best].t > 500) return null;
  return log[best];
}

/** 存到裝置：手機上用「分享」（可以存到相簿），電腦上直接下載 */
export async function exportVideo(id, blob) {
  const ext = blob.type.includes("mp4") ? "mp4" : "webm";
  const file = new File([blob], `${id}.${ext}`, { type: blob.type });
  if (navigator.canShare?.({ files: [file] })) {
    await navigator.share({ files: [file] });
    return "已開啟分享（選「儲存影片」就會存到相簿）";
  }
  const a = Object.assign(document.createElement("a"), { href: URL.createObjectURL(file), download: file.name });
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 60000);
  return "已下載";
}
