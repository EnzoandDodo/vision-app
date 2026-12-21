// 商店模式的熟客和來客統計（只存在這個瀏覽器，加密存在 IndexedDB，不上傳）。和 Android 版 Customers.kt 相同規則：
//  - 熟客：沒登記的客人用臉部特徵自動記成「客人 #12」（可以在名單裡取名字）
//    相似度 ≥ MATCH 就是同一位；隔 30 分鐘以上再看到才算「又來一次」；2 分鐘沒看到算這次離開（記停留時間）
//    每位留最多 3 個不同角度的特徵；90 天沒來就刪掉；最多 1000 位
//  - 來客統計：每天每小時來了幾位（畫面上人數變多，看不到臉的也算）、新客／回頭客（認得臉的才算）、平均停留；留 90 天
import { f32ToB64, b64ToF32 } from "./storage.js";

export const MATCH = 0.40, NEW_VISIT_MS = 30 * 60000, END_VISIT_MS = 2 * 60000, MAX_EMBS = 3;
export const KEEP_DAYS = 90, MAX_CUSTOMERS = 1000, REGULAR_VISITS = 2;
const DAY_MS = 24 * 3600000;
const KEY = "shop_customers";

const pad = (n) => String(n).padStart(2, "0");
export const dayKey = (t) => { const d = new Date(t); return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`; };
const dot = (a, b) => { let s = 0; for (let i = 0; i < a.length; i++) s += a[i] * b[i]; return s; };
const newDay = () => ({ hours: new Array(24).fill(0), newCount: 0, returning: 0, dwellMs: 0, dwellN: 0 });
export const dayTotal = (d) => d.hours.reduce((a, b) => a + b, 0);
export const labelOf = (c) => c.name || `客人 #${c.id}`;

export class Customers {
  /** store：{ load: async () => obj|null, save: async (obj) => void }（測試可以換掉） */
  constructor(store) {
    this.store = store; this.customers = []; this.days = {}; this.nextId = 1;
    this.dirtyAt = 0; this.savedAt = 0;
    this.ready = this.load();
  }

  // ---------------- 熟客 ----------------

  /** 看到一位客人的臉。回傳 { c: 哪一位, newVisit: 這次來店第一次看到 } */
  see(emb, now = Date.now()) {
    let best = null, bestSim = -1;
    for (const c of this.customers) for (const e of c.embs) { const s = dot(emb, e); if (s > bestSim) { bestSim = s; best = c; } }
    let c = best && bestSim >= MATCH ? best : null;
    if (!c) {
      c = { id: this.nextId++, name: "", embs: [], visits: 0, firstSeen: now, lastSeen: 0, visitStart: 0, open: false, totalMs: 0, gender: null, prevSeen: 0 };
      this.customers.push(c);
    }
    if (c.embs.length < MAX_EMBS && (!c.embs.length || Math.max(...c.embs.map((e) => dot(emb, e))) < 0.8)) c.embs.push(Float32Array.from(emb));
    const newVisit = c.visits === 0 || now - c.lastSeen > NEW_VISIT_MS;
    if (newVisit) {
      this.endVisit(c);
      c.prevSeen = c.visits === 0 ? 0 : c.lastSeen;
      c.visits++; c.visitStart = now; c.open = true;
      const d = this.dayOf(now);
      if (c.visits === 1) d.newCount++; else d.returning++;
    } else c.open = true;   // 短暫離開又回來：算同一次
    c.lastSeen = now;
    this.dirty(now);
    return { c, newVisit };
  }

  endVisit(c) {
    if (!c.open) return;
    c.open = false;
    const ms = c.lastSeen - c.visitStart;
    if (ms > 0 && ms < 12 * 3600000) {
      c.totalMs += ms;
      const d = this.dayOf(c.visitStart); d.dwellMs += ms; d.dwellN++;
    }
  }

  /** 每分鐘左右呼叫：太久沒看到的客人這次來店結束，存檔 */
  sweep(now = Date.now()) {
    for (const c of this.customers) if (c.open && now - c.lastSeen > END_VISIT_MS) { this.endVisit(c); this.dirty(now); }
    if (this.dirtyAt > this.savedAt && now - this.savedAt > 30000) this.save(now);
  }

  regulars() {
    return this.customers.filter((c) => c.visits >= REGULAR_VISITS || c.name || c.note)
      .sort((a, b) => (b.visits - a.visits) || (b.lastSeen - a.lastSeen));
  }
  count() { return this.customers.length; }
  /** 店員寫的備註（「喜歡無糖」）：來店時推播、AI 也知道 */
  setNote(id, note) { const c = this.customers.find((x) => x.id === id); if (c) c.note = note.trim().slice(0, 100); this.save(); }
  rename(id, name) { const c = this.customers.find((x) => x.id === id); if (c) c.name = name.trim().slice(0, 12); this.save(); }
  remove(id) { this.customers = this.customers.filter((x) => x.id !== id); this.save(); }
  clearCustomers() { this.customers = []; this.save(); }

  // ---------------- 來客統計 ----------------

  dayOf(t) { const k = dayKey(t); return this.days[k] ||= newDay(); }

  /** 畫面上的客人變多了 n 位（ShopGreeter.onArrive） */
  arrived(n, now = Date.now()) {
    if (n <= 0) return;
    this.dayOf(now).hours[new Date(now).getHours()] += n;
    this.dirty(now);
  }

  today(now = Date.now()) { return this.days[dayKey(now)] || newDay(); }
  lastDays(n, now = Date.now()) {
    const out = [];
    for (let i = n - 1; i >= 0; i--) { const k = dayKey(now - i * DAY_MS); out.push([k, this.days[k] || newDay()]); }
    return out;
  }
  clearStats() { this.days = {}; this.save(); }

  /** 給助理的一句話 */
  summary(now = Date.now()) {
    const d = this.today(now);
    const avg = d.dwellN ? `，平均停留 ${Math.max(1, Math.floor(d.dwellMs / d.dwellN / 60000))} 分鐘` : "";
    return `今天來客 ${dayTotal(d)} 位（認得臉的：新客 ${d.newCount}、回頭客 ${d.returning}）${avg}`;
  }

  /** 打烊報告：「12/21 來客 58 位（新客 21、回頭客 9），平均停留 12 分鐘；最忙 12～13 點（15 位）；比昨天多 5 位」 */
  report(dayMs) {
    const d = this.days[dayKey(dayMs)] || newDay(), y = this.days[dayKey(dayMs - DAY_MS)];
    const dt = new Date(dayMs);
    let s = `${dt.getMonth() + 1}/${dt.getDate()} 來客 ${dayTotal(d)} 位`;
    if (d.newCount + d.returning) s += `（新客 ${d.newCount}、回頭客 ${d.returning}）`;
    if (d.dwellN) s += `，平均停留 ${Math.max(1, Math.floor(d.dwellMs / d.dwellN / 60000))} 分鐘`;
    const peak = d.hours.indexOf(Math.max(...d.hours));
    if (d.hours[peak] > 0) s += `；最忙 ${peak}～${peak + 1} 點（${d.hours[peak]} 位）`;
    if (y) { const diff = dayTotal(d) - dayTotal(y); s += diff > 0 ? `；比昨天多 ${diff} 位` : diff < 0 ? `；比昨天少 ${-diff} 位` : "；和昨天一樣"; }
    return s;
  }

  // ---------------- 存檔 ----------------

  dirty(now) { this.dirtyAt = now; if (now - this.savedAt > 30000) this.save(now); }

  prune(now) {
    const cut = now - KEEP_DAYS * DAY_MS;
    this.customers = this.customers.filter((c) => c.lastSeen >= cut || c.name || c.note);
    if (this.customers.length > MAX_CUSTOMERS) {
      // 太多了：先丟沒名字、只來過一次、最久沒來的
      const drop = new Set([...this.customers].sort((a, b) => (!!a.name - !!b.name) || (a.visits - b.visits) || (a.lastSeen - b.lastSeen))
        .slice(0, this.customers.length - MAX_CUSTOMERS));
      this.customers = this.customers.filter((c) => !drop.has(c));
    }
    const cutDay = dayKey(cut);
    for (const k of Object.keys(this.days)) if (k < cutDay) delete this.days[k];
  }

  async save(now = Date.now()) {
    this.prune(now);
    this.savedAt = now;
    const obj = {
      next: this.nextId, days: this.days,
      customers: this.customers.map((c) => ({ ...c, embs: c.embs.map(f32ToB64) })),
    };
    try { await this.store?.save(obj); } catch (e) { console.warn("熟客存檔失敗", e); }
  }

  async load() {
    try {
      const j = await this.store?.load();
      if (!j) return;
      this.nextId = j.next || 1;
      this.days = j.days || {};
      this.customers = (j.customers || []).map((c) => ({ ...c, embs: (c.embs || []).map(b64ToF32) }));
    } catch (e) { console.warn("熟客讀取失敗", e); }
  }
}

/** 瀏覽器用：加密存在 IndexedDB（和人臉名單一樣） */
export async function browserStore() {
  const { saveEncrypted, loadEncrypted } = await import("./storage.js");
  return { load: () => loadEncrypted(KEY), save: (o) => saveEncrypted(KEY, o) };
}
