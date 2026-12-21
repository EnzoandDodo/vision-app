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
const newDay = () => ({ hours: new Array(24).fill(0), newCount: 0, returning: 0, dwellMs: 0, dwellN: 0, good: 0, ok: 0, bad: 0, rewards: 0 });
export const dayTotal = (d) => d.hours.reduce((a, b) => a + b, 0);
export const labelOf = (c) => c.name || `客人 #${c.id}`;
/** 現在集了幾點（上次兌換之後來了幾次） */
export const stampsOf = (c) => Math.max(0, (c.visits || 0) - (c.stampBase || 0));
/** 「滿意度 85%（😊 17、😐 2、😞 1）」；沒人回答是 null */
export function satText(good = 0, ok = 0, bad = 0) {
  const n = good + ok + bad;
  return n ? `滿意度 ${Math.round(good * 100 / n)}%（😊 ${good}、😐 ${ok}、😞 ${bad}）` : null;
}
const startOfDay = (t) => { const d = new Date(t); d.setHours(0, 0, 0, 0); return +d; };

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
    return this.customers.filter((c) => c.visits >= REGULAR_VISITS || c.name || c.note || c.birthday)
      .sort((a, b) => (b.visits - a.visits) || (b.lastSeen - a.lastSeen));
  }
  count() { return this.customers.length; }
  /** 店員寫的備註（「喜歡無糖」）：來店時推播、AI 也知道 */
  setNote(id, note) { const c = this.customers.find((x) => x.id === id); if (c) c.note = note.trim().slice(0, 100); this.save(); }
  rename(id, name) { const c = this.customers.find((x) => x.id === id); if (c) c.name = name.trim().slice(0, 12); this.save(); }
  /** 生日：「12/25」「1225」「12-25」都可以；空白＝刪掉。回傳存的「MM-DD」，看不懂回傳 null */
  setBirthday(id, text) {
    const c = this.customers.find((x) => x.id === id);
    if (!c) return null;
    const t = String(text || "").trim();
    if (!t) { c.birthday = ""; this.save(); return ""; }
    const m = t.match(/^(\d{1,2})\D+(\d{1,2})$/) || t.match(/^(\d{2})(\d{2})$/);
    if (!m) return null;
    const mo = +m[1], d = +m[2];
    if (mo < 1 || mo > 12 || d < 1 || d > 31) return null;
    c.birthday = `${pad(mo)}-${pad(d)}`;
    this.save();
    return c.birthday;
  }

  /** 生日在今天或過去 days 天內、今年還沒祝過：回傳 true（並記成祝過了） */
  birthdayDue(c, now = Date.now(), days = 7) {
    if (!c.birthday || c.birthday.length !== 5) return false;
    const mo = +c.birthday.slice(0, 2), d = +c.birthday.slice(3);
    const year = new Date(now).getFullYear();
    for (const y of [year, year - 1]) {   // 今年或去年的生日（12/30 生日、1/2 來店）
      if ((c.bdayYear || 0) >= y) continue;
      const diff = Math.round((startOfDay(now) - +new Date(y, mo - 1, d)) / DAY_MS);
      if (diff >= 0 && diff <= days) { c.bdayYear = y; this.save(); return true; }
    }
    return false;
  }

  /** 集滿了：點數歸零、記一次兌換 */
  redeem(c, now = Date.now()) { c.stampBase = c.visits; c.rewards = (c.rewards || 0) + 1; this.dayOf(now).rewards = (this.dayOf(now).rewards || 0) + 1; this.save(now); }

  /** 店員手動調整點數 */
  setStamps(id, n) { const c = this.customers.find((x) => x.id === id); if (c) { c.stampBase = c.visits - Math.max(0, n); this.save(); } }

  /** 滿意度：2 滿意、1 普通、0 不滿意 */
  survey(score, now = Date.now()) {
    const d = this.dayOf(now), k = score === 2 ? "good" : score === 1 ? "ok" : "bad";
    d[k] = (d[k] || 0) + 1;
    this.dirty(now);
  }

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
    const sat = satText(d.good, d.ok, d.bad);
    if (sat) s += "；" + sat;
    if (d.rewards) s += `；集點兌換 ${d.rewards} 次`;
    return s;
  }

  /** 某天（含）開始的 7 天：[[時間, 那天]] */
  week(startMs) { return Array.from({ length: 7 }, (_, i) => { const t = startMs + i * DAY_MS; return [t, this.days[dayKey(t)] || newDay()]; }); }

  /** 週報：startMs 是那週星期一（當天任何時間） */
  weekReport(startMs) {
    const w = this.week(startMs), prev = this.week(startMs - 7 * DAY_MS);
    const sum = (arr, f) => arr.reduce((a, [, d]) => a + (f(d) || 0), 0);
    const total = sum(w, dayTotal), prevTotal = sum(prev, dayTotal);
    const md = (t) => { const d = new Date(t); return `${d.getMonth() + 1}/${d.getDate()}`; };
    const wd = (t) => "週" + "日一二三四五六"[new Date(t).getDay()];
    const lines = [];
    let head = `${md(w[0][0])}～${md(w[6][0])} 一週來客 ${total} 位`;
    if (prevTotal > 0) {
      const diff = total - prevTotal, pct = Math.round(diff * 100 / prevTotal);
      head += diff > 0 ? `（比前一週多 ${diff} 位，+${pct}%）` : diff < 0 ? `（比前一週少 ${-diff} 位，${pct}%）` : "（和前一週一樣）";
    }
    lines.push(head);
    const open = w.filter(([, d]) => dayTotal(d) > 0);
    if (open.length) {
      const best = open.reduce((a, b) => (dayTotal(b[1]) > dayTotal(a[1]) ? b : a));
      const worst = open.reduce((a, b) => (dayTotal(b[1]) < dayTotal(a[1]) ? b : a));
      let s = `有營業的 ${open.length} 天平均 ${Math.round(total / open.length)} 位；最忙 ${wd(best[0])}（${dayTotal(best[1])} 位）`;
      if (open.length > 1) s += `，最少 ${wd(worst[0])}（${dayTotal(worst[1])} 位）`;
      lines.push(s);
      const hours = new Array(24).fill(0);
      for (const [, d] of w) d.hours.forEach((n, h) => { hours[h] += n; });
      const peak = hours.indexOf(Math.max(...hours));
      if (hours[peak] > 0) lines.push(`最忙時段 ${peak}～${peak + 1} 點（一週 ${hours[peak]} 位）`);
    }
    const nw = sum(w, (d) => d.newCount), rt = sum(w, (d) => d.returning), dn = sum(w, (d) => d.dwellN), dw = sum(w, (d) => d.dwellMs);
    if (nw + rt > 0 || dn > 0) {
      let s = nw + rt > 0 ? `新客 ${nw}、回頭客 ${rt}` : "";
      if (dn > 0) s += (s ? "；" : "") + `平均停留 ${Math.max(1, Math.floor(dw / dn / 60000))} 分鐘`;
      lines.push(s);
    }
    const sat = satText(sum(w, (d) => d.good), sum(w, (d) => d.ok), sum(w, (d) => d.bad));
    if (sat) lines.push(sat);
    const rw = sum(w, (d) => d.rewards);
    if (rw) lines.push(`集點兌換 ${rw} 次`);
    return lines.join("\n");
  }

  // ---------------- 存檔 ----------------

  dirty(now) { this.dirtyAt = now; if (now - this.savedAt > 30000) this.save(now); }

  prune(now) {
    const cut = now - KEEP_DAYS * DAY_MS;
    this.customers = this.customers.filter((c) => c.lastSeen >= cut || c.name || c.note || c.birthday);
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
