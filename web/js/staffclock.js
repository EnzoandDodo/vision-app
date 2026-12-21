// 店員打卡（和 Android 版 StaffClock.kt 相同規則）：登記的家人（店員）每天第一次被認出＝上班，最後一次被認出＝下班。
// 留 100 天，只存在這個瀏覽器（localStorage）。
import { dayKey } from "./customers.js";

export const KEEP_DAYS = 100;
const KEY = "staff_clock", SAVE_MS = 60000;
const pad = (n) => String(n).padStart(2, "0");
export const hm = (t) => { const d = new Date(t); return `${pad(d.getHours())}:${pad(d.getMinutes())}`; };
/** 「8 小時 5 分」 */
export function dur(ms) { const m = Math.max(0, Math.floor(ms / 60000)); return m >= 60 ? `${Math.floor(m / 60)} 小時 ${m % 60} 分` : `${m} 分`; }

export class StaffClock {
  constructor(store = globalThis.localStorage) {
    this.store = store; this.dirtyAt = 0; this.savedAt = 0;
    try { this.days = JSON.parse(store?.getItem(KEY) || "{}"); } catch { this.days = {}; }   // 日期 → { 名字: [第一次, 最後一次] }
  }

  /** 認出一位店員；回傳 true＝今天第一次看到（上班） */
  see(name, now = Date.now()) {
    const d = (this.days[dayKey(now)] ||= {});
    this.dirtyAt = now;
    if (d[name]) { d[name][1] = now; if (now - this.savedAt > SAVE_MS) this.save(now); return false; }
    d[name] = [now, now];
    this.save(now);
    return true;
  }

  day(t = Date.now()) { return this.days[dayKey(t)] || {}; }

  /** 「小美 08:55～18:02（9 小時 7 分）；阿明 …」（沒人回傳空字串） */
  dayText(t = Date.now()) { return Object.entries(this.day(t)).map(([n, [a, b]]) => `${n} ${hm(a)}～${hm(b)}（${dur(b - a)}）`).join("；"); }

  /** 某個月（yyyy-MM）每個人：[上班幾天, 總毫秒] */
  month(ym) {
    const out = {};
    for (const [k, d] of Object.entries(this.days)) if (k.startsWith(ym)) for (const [n, [a, b]] of Object.entries(d)) {
      const v = (out[n] ||= [0, 0]); v[0]++; v[1] += b - a;
    }
    return out;
  }

  monthDays(ym) { return Object.keys(this.days).filter((k) => k.startsWith(ym)).sort().map((k) => [k, this.days[k]]); }

  monthText(ym) {
    const m = Object.entries(this.month(ym));
    return m.length ? `${ym} 出勤：` + m.map(([n, [c, ms]]) => `${n} ${c} 天、共 ${dur(ms)}`).join("；") : `${ym} 沒有出勤紀錄`;
  }

  /** 一段日期（含頭尾，yyyy-MM-dd）每個人上班幾天、總時數；沒人是 null */
  rangeText(from, to) {
    const out = {};
    for (const [k, d] of Object.entries(this.days)) if (k >= from && k <= to) for (const [n, [a, b]] of Object.entries(d)) {
      const v = (out[n] ||= [0, 0]); v[0]++; v[1] += b - a;
    }
    const e = Object.entries(out);
    return e.length ? "店員出勤：" + e.map(([n, [c, ms]]) => `${n} ${c} 天、共 ${dur(ms)}`).join("；") : null;
  }

  clear() { this.days = {}; this.save(); }
  saveIfDirty() { if (this.dirtyAt > this.savedAt) this.save(); }

  save(now = Date.now()) {
    const cut = dayKey(now - KEEP_DAYS * 86400000);
    for (const k of Object.keys(this.days)) if (k < cut) delete this.days[k];
    try { this.store?.setItem(KEY, JSON.stringify(this.days)); this.savedAt = now; } catch { /* 存不下：下次再試 */ }
  }
}
