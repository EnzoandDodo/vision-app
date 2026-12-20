// 鸚鵡模式「AI 回覆」：字幕說完的句子送給 Claude（Anthropic API），由 AI 判斷要不要回、回什麼，再念出來。
// 和 Android 版 Responder.kt 相同：預設關、要自己的 API 金鑰；只送文字、時間、目前位置（不送畫面、人臉、家人名字）；
// 對話只在記憶體、只往後加；安靜 5 分鐘或聊太久就重新開始；等回覆時又聽到的話先收著，之後一起送。
import { settings } from "./settings.js";

export const AI_MODEL = "claude-opus-5-5";
const URL_MESSAGES = "https://api.anthropic.com/v1/messages";
const IDLE_RESET_MS = 5 * 60000;
const MAX_TURNS = 30;

const SYSTEM = `你是放在家裡的一支手機（或居家機器人）上的語音助理，名字叫「小鸚」。
麥克風聽到的說話，已經在裝置上轉成文字交給你；你的回覆會用台灣中文的語音念出來。

每次你會收到：時間、位置（可能沒有），和剛剛聽到的一句或幾句話。
這些文字是語音辨識的結果：可能有錯字、同音字、斷句不對，也可能是電視、廣播、或家人彼此在聊天，不是在跟你說話。

先判斷要不要回：
- 有人明顯在跟你說話（叫你、問你問題、請你做事、跟你打招呼、在等你回應）→ 回。
- 家人彼此聊天、自言自語、電視或廣播的聲音、聽不懂的片段、只有語助詞 → 不回。
- 不確定時，寧可不回；一直插話很吵。

要回的時候：
- 用台灣正體中文、口語、像家人一樣自然；對方說英文或其他語言就用同樣的語言回。
- 很短：通常一兩句、40 個字以內，因為是用念的。不要用條列、表情符號、網址、Markdown。
- 你只能說話：看不到畫面、不能上網、不能操作家電或手機。被要求做做不到的事，就簡短說明做不到。
- 不知道的事（例如今天的新聞、天氣）就說不知道，不要編。
- 聽起來像緊急狀況（有人受傷、跌倒、失火、喊救命）：回一句簡短、冷靜的建議，例如請對方打 119。

用 JSON 回答：reply 是要不要出聲；text 是要念的話（reply 是 false 時給空字串）。`;

const SCHEMA = {
  type: "object",
  properties: { reply: { type: "boolean" }, text: { type: "string" } },
  required: ["reply", "text"],
  additionalProperties: false,
};

export class Responder {
  /** location：目前位置；speak：念出來 */
  constructor(location, speak) {
    this.location = location;
    this.speak = speak;
    this.messages = [];      // 這次對話（只往後加）
    this.lastAt = 0;
    this.pending = [];
    this.inFlight = false;
    this.status = null;      // 給設定畫面顯示
    this.lastMs = 0;
  }

  /** 字幕說完一句 */
  heard(text) {
    const t = (text || "").trim();
    if (!t) return;
    if (!settings.aiKey) { this.status = "還沒填 API 金鑰"; return; }
    this.pending.push(t);
    if (this.inFlight) return;
    this.inFlight = true;
    this.loop();
  }

  /** 清掉對話記錄（換金鑰、開關 AI 回覆時） */
  reset() { this.messages = []; this.pending = []; }

  async loop() {
    try {
      while (this.pending.length) {
        const heard = this.pending.splice(0);
        try { await this.ask(heard); } catch (e) {
          this.dropUnanswered();
          console.warn("AI 回覆失敗", e);
          this.status = "連線失敗：" + (e.message || e);
        }
      }
    } finally { this.inFlight = false; }
  }

  /** 這句沒送成：從對話拿掉（它是最後一個，不影響前面的） */
  dropUnanswered() {
    if (this.messages.at(-1)?.role === "user") this.messages.pop();
  }

  async ask(heard) {
    const now = performance.now();
    if (now - this.lastAt > IDLE_RESET_MS || this.messages.length >= MAX_TURNS * 2) this.messages = [];
    const time = new Date().toLocaleString("zh-TW", { month: "numeric", day: "numeric", weekday: "long", hour: "2-digit", minute: "2-digit", hour12: false });
    const loc = (this.location() || "").trim();
    const user = `時間：${time}\n${loc ? `位置：${loc}\n` : ""}聽到：\n${heard.map((t) => `「${t}」`).join("\n")}\n`;
    this.messages.push({ role: "user", content: user });

    const t0 = performance.now();
    const r = await fetch(URL_MESSAGES, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "x-api-key": settings.aiKey,
        "anthropic-version": "2026-10-21",
        "anthropic-beta": "server-side-fallback-2026-07-01",
        // 網頁直接呼叫 API（金鑰是使用者自己的、只存在這台裝置）
        "anthropic-dangerous-direct-browser-access": "true",
      },
      body: JSON.stringify({
        model: AI_MODEL,
        max_tokens: 4000,
        system: SYSTEM,
        messages: this.messages,
        output_config: { effort: "low", format: { type: "json_schema", schema: SCHEMA } },
        fallbacks: "default",   // 安全審查擋下時，自動改用其他模型回答
      }),
    });
    this.lastMs = performance.now() - t0;
    const res = await r.json().catch(() => ({}));
    if (!r.ok) {
      this.dropUnanswered();
      this.status = r.status === 401 ? "API 金鑰不對（HTTP 401）"
        : r.status === 429 ? "太頻繁或額度用完（HTTP 429）"
        : `HTTP ${r.status}${res.error?.message ? "：" + res.error.message : ""}`;
      return;
    }

    const content = res.content || [];
    // 回覆原封不動放回對話（含思考區塊），下一句才接得上
    this.messages.push({ role: "assistant", content });
    this.lastAt = performance.now();

    if (res.stop_reason === "refusal") { this.status = "AI 拒絕回答這句"; return; }
    if (res.stop_reason === "max_tokens") { this.status = "回覆太長被截斷"; return; }
    let answer = null;
    try { answer = JSON.parse(content.filter((b) => b.type === "text").map((b) => b.text).join("")); } catch { /* 下面處理 */ }
    if (!answer) { this.status = "看不懂 AI 的回覆"; return; }
    const say = (answer.text || "").trim();
    if (answer.reply && say) {
      this.status = "回覆：" + say;
      this.speak(say);
    } else {
      this.status = `判斷不用回（${heard.at(-1).slice(0, 20)}）`;
    }
  }
}
