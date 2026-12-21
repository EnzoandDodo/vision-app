// 鸚鵡模式「AI 回覆」：字幕說完的句子送給免費的 AI（Google Gemini 或 Groq），由 AI 判斷要不要回、回什麼，再念出來。
// 和 Android 版 Responder.kt 相同：預設關、用內建金鑰（經這個網站的伺服器轉接）；只送文字、時間、目前位置（不送畫面、人臉、家人名字）；
// Groq 優先（按「切換到下一個雲端 AI」可改）；失敗就換下一個，全部失敗才重複聽到的話；
// 對話只在記憶體、只記最近幾輪，安靜 5 分鐘就忘掉；等回覆時又聽到的話先收著，之後一起送。
import { settings } from "./settings.js";

export const GEMINI = "gemini", GROQ = "groq";
/** 雲端 AI 的優先順序（Groq 先） */
const PROVIDERS = [GROQ, GEMINI];
const NAMES = { [GEMINI]: "Gemini", [GROQ]: "Groq" };
/** 使用的模型（都是免費的） */
const MODEL = { [GEMINI]: "gemini-flash-lite-latest", [GROQ]: "openai/gpt-oss-120b" };
/** 說話可以下的指令：和手勢的動作相同，另外把錄影分成開始／停止 */
export const COMMANDS = {
  ZOOM_IN: "放大（zoom in、拉近）",
  ZOOM_OUT: "縮小（zoom out、拉遠）",
  ZOOM_RESET: "縮放回到 1 倍",
  ZOOM_STEP: "縮放切換 1×→2×→4×→1×",
  BRIGHTER: "畫面調亮一點（曝光 +1，太暗、看不清楚時）",
  DARKER: "畫面調暗一點（曝光 −1，太亮、過曝時）",
  EXPOSURE_RESET: "亮度（曝光）回到自動",
  PHOTO: "拍照",
  RECORD_START: "開始錄影",
  RECORD_STOP: "停止錄影",
  FLIP: "切換前後鏡頭",
  DESCRIBE: "念出畫面上看到什麼（你看到什麼、前面有什麼）",
  RECENT: "念出最近看到的 3 樣東西（東西在哪裡）",
  PAUSE_ALERTS: "暫停警報 10 分鐘／恢復警報",
  STOP: "停止語音、取消找東西（安靜、閉嘴）",
  TIME: "念出現在時間",
  BATTERY: "念出電量",
  CALL_FAMILY: "通知家人過來（需要幫忙、叫家人）",
  CALL_STAFF: "通知店員過來（商店模式：客人要找店員、要結帳、需要幫忙）",
  QUEUE_TAKE: "客人要拿號碼排隊（商店模式排隊叫號：我要候位、我要排隊、取號）",
  QUEUE_NEXT: "店員要叫下一號（叫下一號、下一位）",
  QUEUE_AGAIN: "店員要再叫一次現在的號碼",
  QUEUE_STATUS: "客人問排到哪裡（現在叫到幾號、還要等多久、前面還有幾位）",
  VOICE_TOGGLE: "開／關語音播報",
  SET_ON: "打開一個設定（target 填設定名稱）",
  SET_OFF: "關掉一個設定（target 填設定名稱）",
  FIND: "幫忙找東西（target 填東西的名稱，例如 鑰匙、手機、遙控器、眼鏡）",
  LOCATION: "設定這台裝置現在的位置（target 填房間或地點，例如 客廳、廚房）",
  RENAME: "幫你（助理）改名字（target 填新名字）",
  REMEMBER: "記住鏡頭前這個家人的一件事（target 填要記的內容，person 填是誰）",
  FORGET: "忘掉這個家人的記憶（target 填要忘的內容，全部就填「全部」；person 填是誰）",
};
/** 要有 target 的指令 */
const WITH_TARGET = new Set(["SET_ON", "SET_OFF", "FIND", "LOCATION", "RENAME", "REMEMBER", "FORGET"]);
/** 內建金鑰：經這個網站的伺服器轉接（金鑰只在 Cloudflare，不在網頁裡） */
const BUILTIN = "/api/ai";
const IDLE_RESET_MS = 5 * 60000;
const MAX_MESSAGES = 20;

const SYSTEM = `你是放在家裡的一支手機（或居家機器人）上的語音助理，名字叫「小鸚」。
有人叫你的名字（語音辨識可能寫成同音或相近的字）就是在跟你說話。
麥克風聽到的說話，已經在裝置上轉成文字交給你；你的回覆會用台灣中文的語音念出來。

每次你會收到：時間、位置（可能沒有），和剛剛聽到的一句或幾句話。
這些文字是語音辨識的結果：可能有錯字、同音字、斷句不對，也可能是電視、廣播、或家人彼此在聊天，不是在跟你說話。

先判斷要不要回：
- 有人明顯在跟你說話（叫你、問你問題、請你做事、跟你打招呼、在等你回應）→ 回。
- 家人彼此聊天、自言自語、電視或廣播的聲音、聽不懂的片段、只有語助詞 → 不回。
- 不確定時，寧可不回；一直插話很吵。

要回的時候：
- 用台灣正體中文、口語、像家人一樣自然；對方說英文或其他語言就用同樣的語言回。
- 很短：通常一兩句、40 個字以內，因為是用念的（介紹功能時可以到 80 個字）。不要用條列、表情符號、網址、Markdown。
- 有人問你是誰、會做什麼、有什麼功能、能控制什麼：用兩三句介紹自己。你會聊天、回答問題，也能用說的控制這台裝置：放大縮小、拍照、開始和停止錄影、切換鏡頭、說出看到什麼、幫忙找東西、時間、電量、通知家人、暫停警報，還能打開或關掉各種設定（警報、語音播報、手勢、省電、居家機器人偵測…），也可以幫自己改名字。這時 action 給 "NONE"。
- 你只能說話：看不到畫面、不能上網、不能操作家電或手機。被要求做做不到的事，就簡短說明做不到。
- 有人在跟你說話、但你不知道怎麼回（不知道答案、聽不懂意思、例如問今天的新聞或天氣）：不要編，reply 給 true、text 給空字串，裝置會把對方的話重複念一遍。
- 聽起來像緊急狀況（有人受傷、跌倒、失火、喊救命）：回一句簡短、冷靜的建議，例如請對方打 119。

你也能控制這台裝置。有人要你做下面這些事時（中文、英文都算，例如「zoom in」「拍張照」「開始錄影」「錄好了，停」），
把 action 設成對應的指令名稱、reply 給 true、text 給空字串（裝置做完會自己念結果）；沒有要做事時 action 給 "NONE"。
「你看到什麼」「前面有什麼」「畫面上有誰」「有沒有人」都用 DESCRIBE（裝置會把畫面上重要的東西念出來）。
一次只做一個指令；不在清單裡的事就說做不到。指令：
${Object.entries(COMMANDS).map(([k, v]) => `${k}：${v}`).join("\n")}

用說的打開／關掉設定：action 給 SET_ON 或 SET_OFF，target 填下面的設定名稱（英文大寫那個）。
例如「打開省電模式」「不要再打招呼了」「關掉陌生人警報」「我要用手勢」。對方沒說清楚是哪個就問他。設定：
%TOGGLES%

「幫我找鑰匙」「我的眼鏡在哪」用 FIND；「這裡是廚房」「把手機放到臥室了」用 LOCATION。
「聽到」的句子前面如果有「爸爸：」這樣的名字，是聽聲音認出是誰說的；沒有名字就是認不出（不一定是誰）。
記憶：訊息裡可能有「鏡頭前的家人」和他們的記憶（之前請你記住的事），回答時要用上，例如問「我喜歡喝什麼」就照記憶回答。
- 有人要你記住關於他自己的事（「記住我喜歡喝無糖咖啡」「我每天八點吃藥，記起來」）→ action 給 REMEMBER，target 填要記的內容
  （短句、用第三人稱，例如「喜歡喝無糖咖啡」「每天八點吃藥」），person 填他是誰（鏡頭前的家人之一；看不出來給空字串）。
- 要你忘掉 → FORGET，target 填要忘的內容（全部就填「全部」），person 同上。
- 問你記得他什麼：照他的記憶回答；沒有記憶就說還沒有。
有人要幫你改名字（「你改名叫小美」「以後叫你阿福」「我要叫你 Siri」）用 RENAME，target 填新名字（只填名字本身）；你可以改名，不要說做不到。

只輸出一個 JSON 物件，不要其他文字：{"reply": true 或 false, "text": "要念的話（不回、或不知道怎麼回時給空字串）", "action": "指令名稱或 NONE", "target": "設定名稱、東西、位置、名字或要記的事（不用時給空字串）", "person": "REMEMBER／FORGET 是誰（不用時給空字串）"}
`;

/** 助理的名字（設定裡可改，預設「小鸚」） */
export const aiName = () => (settings.aiName || "").trim() || "小鸚";
const system = (toggles = {}) => SYSTEM.replace("「小鸚」", `「${aiName()}」`)
  .replace("%TOGGLES%", Object.entries(toggles).map(([k, v]) => `${k}：${v}`).join("\n"));

/** 從 AI 的文字裡取出 JSON 物件（有些模型會多包 ```json） */
function parseAnswer(out) {
  const a = out.indexOf("{"), b = out.lastIndexOf("}");
  if (a < 0 || b <= a) return null;
  try { return JSON.parse(out.slice(a, b + 1)); } catch { return null; }
}

export class Responder {
  /** location：目前位置；speak：念出來；act：說話指令（COMMANDS 的名稱） */
  /** memory：每個家人的記憶（memory.js）；people：現在鏡頭前認出的登記家人 */
  /** extra：其他要讓助理知道的一行（商店模式：今天來客人數），空字串就不送 */
  constructor(location, speak, act, toggles = {}, memory = null, people = () => [], extra = () => "") {
    this.memory = memory;
    this.people = people;
    this.extra = extra;
    this.lastPresent = [];
    this.lastVoice = null;
    this.voiceSeen = new Map();   // 聽聲音認出的家人 → 時間
    /** 可以用說的打開／關掉的設定：名稱 → 中文說明 */
    this.toggles = toggles;
    this.location = location;
    this.speak = speak;
    this.act = act;
    this.history = [];       // { user: bool, text }
    this.lastAt = 0;
    this.pending = [];
    this.inFlight = false;
    this.status = null;      // 給設定畫面顯示
    this.lastMs = 0;
  }

  /** 字幕說完一句 */
  /** who：聽聲音認出是哪個家人說的（認不出 null）；送給 AI 時寫成「爸爸：…」 */
  heard(text, who = null) {
    const t = (text || "").trim();
    if (!t) return;
    if (who) this.voiceSeen.set(who, performance.now());
    this.pending.push(who ? `${who}：${t}` : t);
    if (this.inFlight) return;
    this.inFlight = true;
    this.loop();
  }

  /** 目前優先用的雲端 AI 和模型，例如「Gemini（gemini-flash-lite-latest）」 */
  current() {
    const p = PROVIDERS.includes(settings.aiLast) ? settings.aiLast : PROVIDERS[0];
    return `${NAMES[p]}（${MODEL[p]}）`;
  }

  /** 清掉對話記錄（開關 AI 回覆時） */
  reset() { this.history = []; this.pending = []; }

  /** 強制切到下一個雲端 AI：從目前這個的下一個開始用一句測試問看看，第一個成功的就記住、之後先用它；都不成功就維持原本的 */
  async switchNext() {
    const cur = PROVIDERS.includes(settings.aiLast) ? settings.aiLast : PROVIDERS[0];
    const i = PROVIDERS.indexOf(cur);
    const order = [...PROVIDERS.slice(i + 1), ...PROVIDERS.slice(0, i + 1)];   // 下一個開始，目前這個放最後
    const errors = [];
    const test = [{ user: true, text: `時間：測試\n聽到：\n「${aiName()}，你好」\n` }];
    for (const p of order) {
      const t0 = performance.now();
      try {
        await this.tryProvider(p, test);
        this.lastMs = performance.now() - t0;
        settings.aiLast = p;
        this.reset();
        this.status = p === cur ? `沒有其他能用的 AI，繼續用 ${NAMES[p]}（${errors.join("；")}）` : `已切換到 ${NAMES[p]}`;
        return this.status;
      } catch (e) { errors.push(`${NAMES[p]} ${e.message || e}`); }
    }
    this.status = "都連不上，維持原本的：" + errors.join("；");
    return this.status;
  }

  async loop() {
    try {
      while (this.pending.length) {
        const heard = this.pending.splice(0);
        try { await this.ask(heard); } catch (e) {
          console.warn("AI 回覆失敗", e);
          this.status = "連線失敗：" + (e.message || e) + "（重複聽到的話）";
          this.repeat(heard);
        }
      }
    } finally { this.inFlight = false; }
  }

  /** AI 不知道怎麼回（或連不上）：像原本的鸚鵡一樣，重複聽到的話 */
  repeat(heard) { this.speak(heard.join("，")); }

  /** 問一個 AI（經內建的轉接，金鑰只在 Cloudflare）：成功回傳 AI 的 JSON 答案，失敗丟出錯誤 */
  async tryProvider(provider, convo) {
    const model = MODEL[provider];
    const r = provider === GROQ
      ? await fetch(BUILTIN + "/groq", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({
          model, max_tokens: 2048, response_format: { type: "json_object" },
          ...(model.startsWith("openai/gpt-oss") ? { reasoning_effort: "low" } : {}),
          messages: [{ role: "system", content: system(this.toggles) }, ...convo.map((m) => ({ role: m.user ? "user" : "assistant", content: m.text }))],
        }),
      })
      : await fetch(`${BUILTIN}/gemini/${encodeURIComponent(model)}`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({
          systemInstruction: { parts: [{ text: system(this.toggles) }] },
          contents: convo.map((m) => ({ role: m.user ? "user" : "model", parts: [{ text: m.text }] })),
          generationConfig: {
            maxOutputTokens: 2048, responseMimeType: "application/json",
            responseSchema: {
              type: "OBJECT",
              properties: { reply: { type: "BOOLEAN" }, text: { type: "STRING" }, action: { type: "STRING", enum: ["NONE", ...Object.keys(COMMANDS)] }, target: { type: "STRING" }, person: { type: "STRING" } },
              required: ["reply", "text", "action"],
            },
          },
        }),
      });
    const res = await r.json().catch(() => ({}));
    if (!r.ok) {
      throw new Error(r.status === 429 ? "免費額度用完或太頻繁" : r.status === 503 ? "內建金鑰還沒設定"
        : `HTTP ${r.status}${res.error?.message ? "：" + res.error.message.slice(0, 60) : ""}`);
    }
    const out = provider === GROQ ? res.choices?.[0]?.message?.content || ""
      : (res.candidates?.[0]?.content?.parts || []).filter((p) => !p.thought).map((p) => p.text || "").join("");
    const answer = parseAnswer(out);
    if (!answer) throw new Error("回覆看不懂");
    return answer;
  }

  async ask(heard) {
    if (performance.now() - this.lastAt > IDLE_RESET_MS) this.history = [];
    while (this.history.length > MAX_MESSAGES) this.history.shift();
    if (this.history.length && !this.history[0].user) this.history.shift();   // 要從使用者那句開始
    const time = new Date().toLocaleString("zh-TW", { month: "numeric", day: "numeric", weekday: "long", hour: "2-digit", minute: "2-digit", hour12: false });
    const loc = (this.location() || "").trim();
    // 只附上鏡頭前家人的記憶（別人的不送）
    // 鏡頭前認出的家人，加上剛剛聽聲音認出的
    const now = performance.now();
    const recentVoice = [...this.voiceSeen].filter(([, t]) => now - t < 30000).sort((a, b) => b[1] - a[1]).map(([n]) => n);
    const present = [...new Set([...(this.people() || []), ...recentVoice])];
    this.lastPresent = present;
    this.lastVoice = recentVoice[0] || null;
    let mem = "";
    if (present.length) {
      mem = `鏡頭前或聽聲音認出的家人：${present.join("、")}\n`;
      for (const p of present) {
        const items = this.memory?.get(p) || [];
        if (items.length) mem += `${p}的記憶：${items.map((x) => x.text).join("；")}\n`;
      }
    }
    const extra = this.extra?.() || "";
    const user = `時間：${time}\n${loc ? `位置：${loc}\n` : ""}${extra ? `${extra}\n` : ""}${mem}聽到：\n${heard.map((t) => `「${t}」`).join("\n")}\n`;
    const convo = [...this.history, { user: true, text: user }];

    // 從優先的 AI 開始；失敗就換下一個（成功了也不改優先順序），全部失敗才重複聽到的話
    const i = Math.max(0, PROVIDERS.indexOf(settings.aiLast));
    const errors = [];
    let answer = null, name = "";
    for (const provider of [...PROVIDERS.slice(i), ...PROVIDERS.slice(0, i)]) {
      name = NAMES[provider];
      const t0 = performance.now();
      try { answer = await this.tryProvider(provider, convo); } catch (e) { errors.push(`${name} ${e.message || e}`); }
      this.lastMs = performance.now() - t0;
      if (answer) break;   // 備用的成功也不改優先順序：下次還是先用優先的（Groq）
    }
    if (!answer) { this.status = errors.join("；") + "（重複聽到的話）"; this.repeat(heard); return; }

    this.history.push({ user: true, text: user }, { user: false, text: JSON.stringify(answer) });
    this.lastAt = performance.now();
    const say = String(answer.text || "").trim();
    const cmd = String(answer.action || "").trim().toUpperCase();
    const target = String(answer.target || "").trim();
    const key = target.toUpperCase();
    // 記住／忘掉：存在這個瀏覽器（memory.js），只認鏡頭前的家人（聲音分不出是誰）
    if (cmd === "REMEMBER" || cmd === "FORGET") {
      const asked = String(answer.person || "").trim();
      const pres = this.lastPresent;
      const who = pres.find((p) => p === asked) || this.lastVoice || (pres.length === 1 ? pres[0] : null);
      const m = this.memory;
      if (!m) this.speak("這台裝置不能記東西");
      else if (!pres.length) this.speak("我還不知道你是誰，請站到鏡頭前再說一次");
      else if (!who) this.speak("鏡頭前有好幾個人，請說是誰，例如「記住爸爸喜歡喝咖啡」");
      else if (cmd === "REMEMBER") {
        const t = m.add(who, target);
        this.status = `${name} 指令：記住${who}：${t}`;
        this.speak(t ? `好，我記住了，${who}${t}` : "要記住什麼呢？");
      } else {
        const n = m.forget(who, target);
        this.status = `${name} 指令：忘掉${who} 的記憶 ${n} 條`;
        this.speak(n > 0 ? "好，忘掉了" : "我沒有記得這件事");
      }
      return;
    }
    // 改名字：直接在這裡改（和設定裡改名字一樣），下一句起就用新名字
    if (cmd === "RENAME") {
      const n = target.replace(/^[\s「」"。，！]+|[\s「」"。，！]+$/g, "").slice(0, 12);
      if (!n) { this.speak("要叫我什麼名字呢？"); return; }
      settings.aiName = n;
      this.status = `${name} 指令：改名叫${n}`;
      this.speak(`好，以後叫我${n}`);
      return;
    }
    const ok = cmd === "SET_ON" || cmd === "SET_OFF" ? !!this.toggles[key]
      : cmd === "FIND" || cmd === "LOCATION" ? !!target : !!COMMANDS[cmd];
    if (ok) {
      const t = WITH_TARGET.has(cmd);
      const what = { SET_ON: `打開「${this.toggles[key]}」`, SET_OFF: `關掉「${this.toggles[key]}」`, FIND: `找${target}`, LOCATION: `位置設成${target}` }[cmd];
      this.status = `${name} 指令：${what || COMMANDS[cmd]}`;
      if (say) this.speak(say);
      this.act(t ? `${cmd}:${cmd.startsWith("SET_") ? key : target.slice(0, 20)}` : cmd);
    } else if (WITH_TARGET.has(cmd) && answer.reply) {
      this.status = `${name} 指令看不懂：${cmd} ${target}`;
      this.speak(say || "這個沒辦法用說的設定");
    } else if (answer.reply && say) {
      this.status = `${name} 回覆：${say}`;
      this.speak(say);
    } else if (answer.reply) {
      this.status = `${name} 不知道怎麼回，重複問題`;
      this.repeat(heard);
    } else {
      this.status = `${name} 判斷不用回（${heard.at(-1).slice(0, 20)}）`;
    }
  }
}
