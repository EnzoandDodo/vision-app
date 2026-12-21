// 商店模式：客人來的時候「早安，先生您好，歡迎光臨」，離開的時候「謝謝光臨」，待久了主動問「需要幫忙嗎」。
// 和 Android 版 ShopGreeter.kt 相同規則：
//  - 不靠追蹤 ID（人被擋住一下 ID 就會換），而是看「畫面上有幾個客人」；臉被認出是登記家人（店員）的人不算
//  - 人數變多並維持 1 秒 → 歡迎（多一個：對最新出現的人；多好幾個：「各位好」）；變少並維持 3 秒 → 謝謝光臨
//  - 同一句至少隔 5 秒；有客人連續待 60 秒 → 主動關心一次（客人都走了才重新算）
// 這裡只決定「什麼時候說哪一種」，要說的話由 engine.js 組。
import { PERSON } from "./labels.js";

export const ARRIVE_MS = 1000, LEAVE_MS = 3000, REPEAT_MS = 5000, CARE_MS = 60000;

/** 5～10 點早安，11～17 點午安，其他晚安 */
export const timeWord = (hour = new Date().getHours()) => (hour >= 5 && hour <= 10 ? "早安" : hour >= 11 && hour <= 17 ? "午安" : "晚安");

export class ShopGreeter {
  constructor() { this.lastWelcome = -REPEAT_MS; this.lastThanks = -REPEAT_MS; this.onArrive = null; this.reset(); }
  // pending：要歡迎、但先等一下看清楚臉（認熟客）{ at, targetId }
  reset() { this.stable = 0; this.changeSince = 0; this.visitStart = 0; this.cared = false; this.pending = null; }

  /** 每一幀呼叫（座標 0..1）。回傳 { event, target }（target：最新出現的客人）或 null */
  frame(now, objects, faces) {
    const family = faces.filter((f) => f.state === "KNOWN");
    const customers = objects.filter((o) => o.cls === PERSON && !family.some((f) => {
      const cx = (f.left + f.right) / 2, cy = (f.top + f.bottom) / 2;
      return cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom;
    }));
    const event = this.update(now, customers.length);
    return event ? { event, target: customers.reduce((a, c) => (!a || c.id > a.id ? c : a), null) } : null;
  }

  update(now, count) {
    if (count === this.stable) {
      this.changeSince = 0;
      if (this.stable > 0 && !this.cared && this.visitStart && now - this.visitStart >= CARE_MS) { this.cared = true; return "CARE"; }
      return null;
    }
    if (!this.changeSince) this.changeSince = now;
    const held = now - this.changeSince;
    if (count > this.stable && held >= ARRIVE_MS) {
      const more = count - this.stable;
      this.onArrive?.(more);   // 來客統計（重複歡迎被壓掉的也算）
      if (this.stable === 0) { this.visitStart = now; this.cared = false; }
      this.stable = count; this.changeSince = 0;
      if (now - this.lastWelcome < REPEAT_MS) return null;
      this.lastWelcome = now;
      return more >= 2 ? "WELCOME_MANY" : "WELCOME";
    }
    if (count < this.stable && held >= LEAVE_MS) {
      this.stable = count; this.changeSince = 0;
      if (count === 0) { this.visitStart = 0; this.pending = null; }
      if (now - this.lastThanks < REPEAT_MS) return null;
      this.lastThanks = now;
      return "THANKS";
    }
    return null;
  }
}
