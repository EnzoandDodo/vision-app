// 訂位：店員輸入「王先生 19:00 4 位」，客人到了（認出取了名字的熟客，或客人說「我有訂位，姓王」）就歡迎、推播帶位；
// 過了時間 15 分鐘還沒到就推播提醒。只存在這個瀏覽器（localStorage），過了那天就刪掉。和 Android 版 ShopReservations.kt 相同。
import { dayKey } from "./customers.js";

export const EARLY_MS = 60 * 60000, LATE_MS = 60 * 60000, NO_SHOW_MS = 15 * 60000;
const KEY = "shopReservations";
const SUFFIX = /(先生|小姐|太太|女士|老師|同學|醫師|經理)$/;

/** 「王先生」→「王」；比對用 */
export const core = (name) => (name || "").trim().replace(SUFFIX, "").replace(/ /g, "").toLowerCase();

/** 兩個名字是不是同一位（「王」和「王先生」、「王小明」和「小明」） */
export function sameName(a, b) {
  const x = core(a), y = core(b);
  if (!x || !y) return false;
  return x === y || (x.length >= 2 && y.includes(x)) || (y.length >= 2 && x.includes(y));
}

/** 預定的時間（毫秒） */
export function atOf(r) {
  const [h, m] = r.time.split(":").map(Number), [Y, M, D] = r.day.split("-").map(Number);
  return new Date(Y, M - 1, D, h || 0, m || 0).getTime();
}
/** 「王先生 19:00 4 位（靠窗）」 */
export const resLabel = (r) => `${r.name} ${r.time} ${r.size} 位` + (r.note ? `（${r.note}）` : "");

export class Reservations {
  constructor(store = globalThis.localStorage) {
    this.store = store;
    this.list = []; this.next = 1;
    try { const o = JSON.parse(store?.getItem(KEY) || "null"); if (o) { this.list = o.list || []; this.next = o.next || 1; } } catch { /* 壞掉就重來 */ }
  }
  all() { return [...this.list].sort((a, b) => (a.day + a.time).localeCompare(b.day + b.time)); }
  isEmpty() { return !this.list.some((r) => !r.arrived); }
  today(now = Date.now()) { return this.all().filter((r) => r.day === dayKey(now)); }
  add(name, day, time, size, note = "") {
    const r = { id: this.next++, name: name.trim().slice(0, 12), day, time, size: Math.min(99, Math.max(1, size | 0)), note: (note || "").trim().slice(0, 40), arrived: false, ns: false };
    this.list.push(r); this.save(); return r;
  }
  remove(id) { this.list = this.list.filter((r) => r.id !== id); this.save(); }
  setArrived(id, on) { const r = this.list.find((x) => x.id === id); if (r) { r.arrived = on; this.save(); } }
  /** 現在前後的、還沒到的訂位 */
  near(now = Date.now()) { return this.list.filter((r) => !r.arrived && now >= atOf(r) - EARLY_MS && now <= atOf(r) + LATE_MS); }
  closest(list, now) { return list.sort((a, b) => Math.abs(atOf(a) - now) - Math.abs(atOf(b) - now))[0] || null; }
  /** 名字對得上的 */
  match(name, now = Date.now()) { return this.closest(this.near(now).filter((r) => sameName(r.name, name)), now); }
  /** 客人說的一句話裡有沒有訂位的名字 */
  matchText(text, now = Date.now()) {
    const t = (text || "").replace(/ /g, "").toLowerCase();
    return this.closest(this.near(now).filter((r) => { const c = core(r.name); return c && t.includes(c); }), now);
  }
  /** 現在前後只有一筆還沒到的訂位：回傳它（客人只說「我有訂位」時用） */
  onlyOne(now = Date.now()) { const n = this.near(now); return n.length === 1 ? n[0] : null; }
  /** 過了時間還沒到、還沒提醒過的（回傳後記成提醒過了） */
  dueNoShows(now = Date.now()) {
    const out = this.list.filter((r) => !r.arrived && !r.ns && now - atOf(r) > NO_SHOW_MS && now - atOf(r) < 12 * 3600000);
    if (out.length) { out.forEach((r) => { r.ns = true; }); this.save(); }
    return out;
  }
  /** 給 AI 看：今天的訂位 */
  contextText(now = Date.now()) {
    const t = this.today(now);
    return t.length ? "今天的訂位：" + t.map((r) => resLabel(r) + (r.arrived ? "（已到）" : "")).join("；") : "";
  }
  save() {
    const today = dayKey(Date.now());
    this.list = this.list.filter((r) => r.day >= today);   // 過了的日子刪掉
    try { this.store?.setItem(KEY, JSON.stringify({ list: this.list, next: this.next })); } catch { /* 存不下 */ }
  }
}
