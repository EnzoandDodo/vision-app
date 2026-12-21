// 迎賓看板（和 Android 版 SignBoard.kt 相同）：整個畫面變成店門口的看板 —— 大字歡迎光臨、店名、輪播的字、
// Wi-Fi 和 QR Code、時間、叫號。鏡頭和辨識在後面照常跑：有人靠近就亮起來；沒人 1 分鐘就變暗（瀏覽器不能調螢幕亮度，用黑色蓋住）。
import { settings } from "./settings.js";

export const QR_PATH = "../vendor/qrcode-2.0.4/qrcode.mjs";   // 版本要和 package.json 一樣（build.mjs 會檢查）
const IDLE_MS = 60000;
const WELCOME = { zh: "歡迎光臨", en: "Welcome", ja: "いらっしゃいませ", ko: "어서 오세요" };

/** Wi-Fi QR Code（手機相機掃了直接連線） */
export function wifiQr(ssid, pass) {
  const esc = (s) => s.replace(/([\\;,:"])/g, "\\$1");
  return pass ? `WIFI:T:WPA;S:${esc(ssid)};P:${esc(pass)};;` : `WIFI:T:nopass;S:${esc(ssid)};;`;
}

/** QR Code → canvas（qrcode-generator，MIT，Kazuhiko Arase） */
export async function qrCanvas(text, size = 260) {
  const { default: qrcode } = await import(QR_PATH);
  qrcode.stringToBytes = (s) => Array.from(new TextEncoder().encode(s));
  const q = qrcode(0, "M");
  q.addData(text, "Byte");
  q.make();
  const n = q.getModuleCount(), m = 1, cell = Math.floor(size / (n + m * 2)), px = cell * (n + m * 2);
  const c = document.createElement("canvas"); c.width = c.height = px;
  const ctx = c.getContext("2d");
  ctx.fillStyle = "#fff"; ctx.fillRect(0, 0, px, px); ctx.fillStyle = "#000";
  for (let r = 0; r < n; r++) for (let k = 0; k < n; k++) if (q.isDark(r, k)) ctx.fillRect((k + m) * cell, (r + m) * cell, cell, cell);
  return c;
}

const el = (tag, style, text) => { const e = document.createElement(tag); if (style) e.style.cssText = style; if (text != null) e.textContent = text; return e; };

export class SignBoard {
  constructor(engine) { this.engine = engine; this.root = null; this.lastPersonAt = 0; this.timer = 0; this.tick = 0; }
  get showing() { return !!this.root; }

  async show() {
    if (this.root) return;
    this.lastPersonAt = performance.now();
    const r = el("div", "position:fixed;inset:0;z-index:1000;background:#101826;color:#fff;display:flex;flex-direction:column;text-align:center;padding:40px 24px 16px;box-sizing:border-box;font-family:system-ui,sans-serif");
    // 上面：店名、歡迎、輪播、叫號（置中、佔剩下的空間）；下面：QR Code（自己的位置，不會蓋到字）
    const main = el("div", "flex:1;min-height:0;display:flex;flex-direction:column;align-items:center;justify-content:center");
    if ((settings.signName || "").trim()) main.append(el("div", "font-size:min(7vw,6vh,44px);font-weight:bold;color:#ffd60a", settings.signName.trim()));
    this.welcome = el("div", "font-size:min(14vw,14vh,110px);font-weight:bold;margin:1vh 0");
    this.line = el("div", "font-size:min(6vw,5.5vh,40px);color:#dce6f0;min-height:1.3em");
    this.queue = el("div", "font-size:min(8vw,7vh,56px);font-weight:bold;color:#78c8ff;margin-top:1.5vh");
    main.append(this.welcome, this.line, this.queue);
    r.append(main);
    const bottom = el("div", "display:flex;justify-content:center;gap:32px;flex-wrap:wrap;padding-top:8px");
    const qrBox = async (content, caption) => {
      try {
        const c = await qrCanvas(content);
        c.style.cssText = "width:min(28vw,24vh,170px);height:auto;border-radius:6px";
        const box = el("div", "display:flex;flex-direction:column;align-items:center");
        box.append(c, el("div", "font-size:16px;margin-top:4px;white-space:pre-line", caption));
        bottom.append(box);
      } catch (e) { console.warn("QR Code 失敗", e); }
    };
    const wifi = (settings.signWifi || "").trim(), pass = settings.signWifiPass || "", url = (settings.signUrl || "").trim();
    if (wifi) await qrBox(wifiQr(wifi, pass), `📶 Wi-Fi：${wifi}` + (pass ? `\n密碼：${pass}` : ""));
    if (url) await qrBox(url, (settings.signUrlLabel || "").trim() || "掃描看更多");
    const review = (settings.voiceShopReviewUrl || "").trim();
    if (settings.voiceShopReview && review) await qrBox(review, "⭐ 幫我們留評論");
    r.append(bottom);
    this.clock = el("div", "position:absolute;top:12px;right:16px;font-size:22px;color:#aab4c3");
    this.dim = el("div", "position:absolute;inset:0;background:#000;opacity:0;pointer-events:none;transition:opacity .6s");
    const close = el("button", "position:absolute;top:8px;left:8px;background:none;border:0;color:#ffffff55;font-size:22px;padding:8px 14px;z-index:2", "✕");
    close.onclick = () => this.hide();
    r.append(this.clock, this.dim, close);
    this.onKey = (e) => { if (e.key === "Escape") this.hide(); };
    document.addEventListener("keydown", this.onKey);
    document.body.append(r);
    this.root = r;
    try { await document.documentElement.requestFullscreen?.(); } catch { /* 不支援 */ }
    this.tick = 0;
    this.update();
    this.timer = setInterval(() => { this.tick++; this.update(); }, 1000);
  }

  hide() {
    if (!this.root) return;
    clearInterval(this.timer);
    document.removeEventListener("keydown", this.onKey);
    this.root.remove(); this.root = null;
    if (document.fullscreenElement) document.exitFullscreen?.().catch(() => {});
  }

  /** 每一幀的物體：畫面上有人就亮起來 */
  onFrame(objects, PERSON = 0) {
    if (!objects.some((o) => o.cls === PERSON)) return;
    const wasIdle = performance.now() - this.lastPersonAt > IDLE_MS;
    this.lastPersonAt = performance.now();
    if (wasIdle && this.root) this.update();
  }

  update() {
    if (!this.root) return;
    const e = this.engine;
    const idle = settings.signDim !== false && performance.now() - this.lastPersonAt > IDLE_MS;
    this.dim.style.opacity = idle ? "0.75" : "0";
    const lang = e.guestLang?.() || "zh", all = Object.values(WELCOME);
    this.welcome.textContent = lang !== "zh" ? WELCOME[lang] : all[Math.floor(this.tick / 4) % all.length];
    const lines = ((settings.signText || "").trim() ? settings.signText : settings.voiceShopAnnounceText || "").split("\n").map((s) => s.trim()).filter(Boolean);
    const hol = e.holiday?.();
    if (hol) lines.unshift(`${hol.emoji} ${hol.zh}`);
    this.line.textContent = lines.length ? lines[Math.floor(this.tick / 6) % lines.length] : "";
    const q = e.queue;
    const showQ = settings.voiceShopQueue && q && (q.called || q.waiting);
    this.queue.textContent = showQ ? (q.called ? `🎫 請 ${q.called} 號` : "🎫 排隊叫號") + `　等候 ${q.waiting} 位` : "";
    this.queue.hidden = !showQ;
    const d = new Date();
    this.clock.textContent = d.toLocaleString("zh-TW", { month: "numeric", day: "numeric", weekday: "short", hour: "2-digit", minute: "2-digit", hour12: false });
  }
}
