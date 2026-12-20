// 商店模式：客人來的時候說「歡迎光臨」，離開的時候說「謝謝光臨」。和 Android 版 ShopGreeter.kt 相同規則：
//  - 不靠追蹤 ID（人被擋住一下 ID 就會換），而是看「畫面上有幾個客人」；臉被認出是登記家人（店員）的人不算
//  - 人數變多並維持 1 秒 → 歡迎光臨；變少並維持 3 秒 → 謝謝光臨；同一句至少隔 5 秒（一群人陸續進來只說一次）
import { PERSON } from "./labels.js";

export const ARRIVE_MS = 1000, LEAVE_MS = 3000, REPEAT_MS = 5000;
export const WELCOME = "歡迎光臨", THANKS = "謝謝光臨";

export class ShopGreeter {
  constructor(say) { this.say = say; this.stable = 0; this.changeSince = 0; this.lastWelcome = -REPEAT_MS; this.lastThanks = -REPEAT_MS; }
  reset() { this.stable = 0; this.changeSince = 0; }

  /** 每一幀呼叫：objects 追蹤中的物體、faces 人臉（座標都是 0..1） */
  frame(now, objects, faces) {
    const family = faces.filter((f) => f.state === "KNOWN");
    const count = objects.filter((o) => o.cls === PERSON && !family.some((f) => {
      const cx = (f.left + f.right) / 2, cy = (f.top + f.bottom) / 2;
      return cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom;
    })).length;
    this.update(now, count);
  }

  update(now, count) {
    if (count === this.stable) { this.changeSince = 0; return; }
    if (!this.changeSince) this.changeSince = now;
    const held = now - this.changeSince;
    if (count > this.stable && held >= ARRIVE_MS) {
      this.stable = count; this.changeSince = 0;
      if (now - this.lastWelcome >= REPEAT_MS) { this.lastWelcome = now; this.say(WELCOME); }
    } else if (count < this.stable && held >= LEAVE_MS) {
      this.stable = count; this.changeSince = 0;
      if (now - this.lastThanks >= REPEAT_MS) { this.lastThanks = now; this.say(THANKS); }
    }
  }
}
