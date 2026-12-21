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

/** 「9:00」「21:30」「9」→ 一天的第幾分鐘（看不懂回傳 null） */
export function parseHm(s) {
  const m = /^\s*(\d{1,2})\s*(?:[:：.]\s*(\d{2}))?\s*$/.exec(s || "");
  if (!m) return null;
  const h = +m[1], mi = +(m[2] || 0);
  return h <= 24 && mi <= 59 ? (h * 60 + mi) % 1440 : null;
}

/** 營業中嗎（打烊比開店早＝營業到隔天，例如 18:00～02:00）；時間看不懂回傳 null */
export function isOpen(open, close, minute) {
  const o = parseHm(open), c = parseHm(close);
  if (o === null || c === null) return null;
  if (o === c) return true;
  return o < c ? minute >= o && minute < c : minute >= o || minute < c;
}

/** 客人要找店員的說法（沒開 AI 回覆時用） */
// 拿號碼、叫下一號、再叫一次、問排到哪裡（沒開 AI 回覆時用；和 Android 版相同）
export const QUEUE_TAKE_WORDS = /候位|排隊|抽號|取號|拿號碼|號碼牌|要號碼|\b(take a number|waiting list|join the (queue|line)|get a number)\b|整理券|番号札|順番待ち|번호표|대기/i;
export const QUEUE_NEXT_WORDS = /叫下一[號位個]|下一號|下一位|\bnext (number|customer|please)\b/i;
export const QUEUE_AGAIN_WORDS = /再叫一次|重叫|再叫一遍/;
export const QUEUE_STATUS_WORDS = /叫到幾號|現在幾號|排到幾號|還要等多久|前面還有幾|還有幾[個位]人?在等|\b(how long|what number)\b|何番|몇 번/i;

/** 排隊叫號：每天從 1 號開始，存在瀏覽器（和 Android 版 ShopQueue.kt 相同） */
export class ShopQueue {
  constructor(store = globalThis.localStorage) {
    this.store = store;
    let o = {};
    try { o = JSON.parse(store?.getItem("shop_queue") || "{}"); } catch { /* 壞掉就重來 */ }
    this.day = o.day || ""; this.last = o.last || 0; this.called = o.called || 0; this.langs = o.langs || {};
    this.rollover();
  }
  get waiting() { this.rollover(); return Math.max(0, this.last - this.called); }
  /** 拿號碼：{ n, ahead } */
  take(lang) {
    this.rollover();
    const ahead = Math.max(0, this.last - this.called);
    this.last++;
    if (lang !== "zh") this.langs[this.last] = lang;
    this.save();
    return { n: this.last, ahead };
  }
  /** 叫下一號（沒人在等回傳 null） */
  next() {
    this.rollover();
    if (this.called >= this.last) return null;
    this.called++;
    for (const k of Object.keys(this.langs)) if (+k < this.called) delete this.langs[k];
    this.save();
    return this.called;
  }
  langOf(n) { return this.langs[n] || "zh"; }
  reset() { this.last = 0; this.called = 0; this.langs = {}; this.save(); }
  rollover() {
    const today = new Date().toDateString();
    if (this.day !== today) { this.day = today; this.last = 0; this.called = 0; this.langs = {}; this.save(); }
  }
  save() { try { this.store?.setItem("shop_queue", JSON.stringify({ day: this.day, last: this.last, called: this.called, langs: this.langs })); } catch { /* 存不了就算了 */ } }
}

/** 徘徊提醒：同一個位置（距離 < 0.12）一直有人超過設定的時間；中間沒看到 10 秒就重新算；人還在每 10 分鐘再提醒（和 Android 版 Loiter.kt 相同） */
export class Loiter {
  constructor() { this.spots = []; }
  reset() { this.spots = []; }
  /** points = [{x, y}]（不是店員的人，框中心）；回傳這一幀要提醒的「待了幾毫秒」或 null */
  frame(now, points, limitMs) {
    for (const { x, y } of points) {
      let best = null, bd = 0.12;
      for (const s of this.spots) { const d = Math.hypot(s.x - x, s.y - y); if (d < bd) { bd = d; best = s; } }
      if (best) { best.x = best.x * 0.9 + x * 0.1; best.y = best.y * 0.9 + y * 0.1; best.last = now; }
      else this.spots.push({ x, y, since: now, last: now, alertedAt: 0 });
    }
    this.spots = this.spots.filter((s) => now - s.last <= 10000).slice(-30);
    for (const s of this.spots) {
      if (now - s.last > 1000 || now - s.since < limitMs) continue;
      if (!s.alertedAt || now - s.alertedAt >= 600000) { s.alertedAt = now; return now - s.since; }
    }
    return null;
  }
}

export const STAFF_WORDS = /店員|服務生|服務人員|有人在嗎|結帳|買單|老闆在|\b(staff|excuse me|check,? please|the bill|anyone here)\b|すみません|店員さん|お会計|저기요|직원|계산/i;

// ---- 接待用語：中文（台灣）、英語、日語、韓語（和 Android 版 ShopPhrases.kt 相同） ----
/** 客人說有訂位 */
export const RESERVE_WORDS = /訂位|有訂|預約|訂了位|\b(reservation|reserved|booking|booked)\b|予約|예약/i;

/** 「19:00」→「7 點」、「19:30」→「7 點半」（念的） */
export function spokenTime(time) {
  const [h, m = 0] = time.split(":").map(Number);
  if (isNaN(h)) return time;
  const hh = h > 12 ? h - 12 : h === 0 ? 12 : h;
  return `${hh} 點` + (m === 0 ? "" : m === 30 ? "半" : ` ${m} 分`);
}

export const LANGS = { zh: "中文", en: "英語", ja: "日語", ko: "韓語" };
export function hiOf(lang, hour = new Date().getHours()) {
  if (lang === "en") return hour >= 5 && hour <= 11 ? "Good morning" : hour >= 12 && hour <= 17 ? "Good afternoon" : "Good evening";
  if (lang === "ja") return hour >= 5 && hour <= 10 ? "おはようございます" : hour >= 11 && hour <= 17 ? "こんにちは" : "こんばんは";
  if (lang === "ko") return "안녕하세요";
  return timeWord(hour);
}
// ---- 客人忘了東西（和 Android 版 LeftBehind.kt 相同規則） ----
// 沒有客人時看到的隨身物品記成「本來就在」（店裡的商品、店員的東西）；客人都離開的那一刻，
// 最近 2 秒看到、不在「本來就在」的位置、沒拿在人身上的隨身物品 → 忘了的東西
export const BELONGINGS = new Set(["背包", "雨傘", "手提包", "行李箱", "筆電", "手機", "書",
  "鑰匙", "眼鏡", "太陽眼鏡", "錢包", "手錶", "耳機", "無線耳機", "行動電源", "帽子", "外套", "平板", "相機", "保溫瓶"]);
const LB_RECENT = 2000, LB_BASE_KEEP = 30 * 60000, LB_NEAR = 0.08;
export class LeftBehind {
  constructor() { this.reset(); }
  reset() { this.base = []; this.recent = []; }
  static add(list, name, x, y, now) {
    const s = list.find((it) => it.name === name && Math.hypot(it.x - x, it.y - y) < LB_NEAR);
    if (s) Object.assign(s, { x, y, at: now }); else list.push({ name, x, y, at: now });
  }
  /** 每一幀：customers = 穩定的客人數；items = [{ name, x, y }]（已排除拿在人身上的） */
  frame(now, customers, items) {
    for (const { name, x, y } of items) {
      LeftBehind.add(this.recent, name, x, y, now);
      if (customers === 0) LeftBehind.add(this.base, name, x, y, now);
    }
    this.recent = this.recent.filter((it) => now - it.at <= LB_RECENT);
    this.base = this.base.filter((it) => now - it.at <= LB_BASE_KEEP).slice(-200);
  }
  /** 客人都離開了：忘了的東西（名稱，不重複）；之後就當作「本來就在」 */
  left(now) {
    const out = this.recent.filter((r) => now - r.at <= LB_RECENT && !this.base.some((b) => b.name === r.name && Math.hypot(b.x - r.x, b.y - r.y) < LB_NEAR));
    for (const r of out) LeftBehind.add(this.base, r.name, r.x, r.y, now);
    return [...new Set(out.map((r) => r.name))];
  }
}

const ITEMS = {
  背包: ["backpack", "リュック", "배낭"], 雨傘: ["umbrella", "傘", "우산"], 手提包: ["bag", "バッグ", "가방"], 行李箱: ["suitcase", "スーツケース", "여행가방"],
  筆電: ["laptop", "ノートパソコン", "노트북"], 手機: ["phone", "スマホ", "휴대폰"], 書: ["book", "本", "책"], 鑰匙: ["keys", "鍵", "열쇠"],
  眼鏡: ["glasses", "メガネ", "안경"], 太陽眼鏡: ["sunglasses", "サングラス", "선글라스"], 錢包: ["wallet", "財布", "지갑"], 手錶: ["watch", "時計", "시계"],
  耳機: ["headphones", "ヘッドホン", "헤드폰"], 無線耳機: ["earbuds", "イヤホン", "이어폰"], 行動電源: ["power bank", "モバイルバッテリー", "보조배터리"],
  帽子: ["hat", "帽子", "모자"], 外套: ["jacket", "上着", "외투"], 平板: ["tablet", "タブレット", "태블릿"], 相機: ["camera", "カメラ", "카메라"], 保溫瓶: ["bottle", "水筒", "보온병"],
};
const itemName = (lang, n) => ({ en: 0, ja: 1, ko: 2 }[lang] !== undefined && ITEMS[n] ? ITEMS[n][{ en: 0, ja: 1, ko: 2 }[lang]] : n);

export const PHRASES = {
  /** 客人離開時：「謝謝光臨，您的手機好像忘了拿喔」 */
  leftBehind(lang, items) {
    const l = items.slice(0, 3).map((n) => itemName(lang, n));
    return { en: `Excuse me, you may have left your ${l.join(" and ")} behind!`, ja: `お客様、${l.join("と")}のお忘れ物はございませんか？`, ko: `손님, ${l.join(", ")} 두고 가신 것 같아요!` }[lang]
      || `謝謝光臨，您的${l.join("、")}好像忘了拿喔`;
  },
  /** 客人等了一段時間、櫃台沒有店員 */
  staffComing: (lang) => ({ en: "Welcome! A staff member will be with you shortly.", ja: "ただいまスタッフが参りますので、少々お待ちください。", ko: "직원이 곧 올 거예요. 잠시만 기다려 주세요." })[lang] || "請稍等一下，店員馬上就來",
  queueTake: (lang, n, a) => ({
    en: `Your number is ${n}. ` + (a === 0 ? "You're next!" : `There ${a === 1 ? "is 1 person" : `are ${a} people`} ahead of you. Please wait.`),
    ja: `${n}番です。` + (a === 0 ? "次にお呼びします。" : `前に${a}名様お待ちです。少々お待ちください。`),
    ko: `${n}번입니다. ` + (a === 0 ? "다음 순서입니다." : `앞에 ${a}분이 기다리고 계십니다. 잠시만 기다려 주세요.`),
  })[lang] || `好的，您是 ${n} 號，` + (a === 0 ? "下一位就是您" : `前面還有 ${a} 位，請稍候`),
  queueCall: (lang, n) => ({ en: `Number ${n}, please come to the counter.`, ja: `${n}番のお客様、カウンターまでお越しください。`, ko: `${n}번 손님, 카운터로 와 주세요.` })[lang] || `請 ${n} 號客人到櫃台`,
  queueStatus: (lang, c, w) => ({
    en: (c ? `We're now serving number ${c}. ` : "") + `${w} waiting.`,
    ja: (c ? `ただいま${c}番をお呼びしています。` : "") + `${w}名様お待ちです。`,
    ko: (c ? `지금 ${c}번 손님 차례입니다. ` : "") + `${w}분이 기다리고 계십니다.`,
  })[lang] || (c ? `現在叫到 ${c} 號，` : "") + (w ? `還有 ${w} 位在等` : "目前沒有人在等"),
  loiter: (lang) => ({ en: "Hello! Feel free to come in and take a look.", ja: "こんにちは。どうぞお気軽にお入りください。", ko: "안녕하세요. 편하게 들어와서 구경하세요." })[lang] || "您好，需要幫忙嗎？歡迎進來看看",
  /** 打烊前提醒 */
  lastCall: (lang, m) => ({ en: `We will be closing in ${m} minutes. Thank you for visiting!`, ja: "まもなく閉店のお時間です。本日はご来店ありがとうございました。", ko: "곧 영업을 마칠 예정입니다. 방문해 주셔서 감사합니다." })[lang] || `各位貴賓您好，本店將在 ${m} 分鐘後打烊，謝謝您的光臨`,
  /** back：來過（熟客），long：很久沒來，name：取的名字 */
  welcome(lang, gender, back, long, name) {
    const hi = hiOf(lang);
    if (lang === "en") return back && name ? `Welcome back, ${name}! ${hi}.`
      : `${hi}${gender === "先生" ? ", sir" : gender === "小姐" ? ", ma'am" : ""}. ${back ? (long ? "Long time no see, welcome back!" : "Welcome back!") : "Welcome!"}`;
    if (lang === "ja") return back && name ? `${name}様、いらっしゃいませ。いつもありがとうございます。`
      : back ? `いらっしゃいませ。${long ? "お久しぶりです。" : ""}いつもありがとうございます。` : `いらっしゃいませ。${hi}。`;
    if (lang === "ko") return back && name ? `${name}님, 어서 오세요. 다시 찾아주셔서 감사합니다.`
      : back ? `어서 오세요. ${long ? "오랜만이에요. " : ""}다시 찾아주셔서 감사합니다.` : `어서 오세요. ${hi}.`;
    return back && name ? `${name}，${hi}，歡迎再次光臨` : `${hi}，${gender || ""}您好，${long ? "好久不見，" : ""}${back ? "歡迎再次光臨" : "歡迎光臨"}`;
  },
  welcomeMany: (lang) => ({ en: `${hiOf("en")}, everyone. Welcome!`, ja: `いらっしゃいませ。皆様、${hiOf("ja")}。`, ko: "어서 오세요. 여러분 안녕하세요." })[lang] || `${hiOf("zh")}，各位好，歡迎光臨`,
  thanks: (lang) => ({ en: "Thank you for coming. See you again!", ja: "ありがとうございました。またお越しくださいませ。", ko: "감사합니다. 또 오세요." })[lang] || "謝謝光臨，歡迎再來",
  care: (lang) => ({ en: "Is there anything I can help you with? Just let me know.", ja: "何かお探しですか？お気軽にお声がけください。", ko: "도와드릴까요? 필요하시면 말씀해 주세요." })[lang] || "請問需要幫忙嗎？有需要可以跟我說",
  /** 客滿（queue：有開排隊叫號） */
  full: (lang, queue) => ({
    en: "Welcome! Sorry, we're full right now." + (queue ? " Say \"take a number\" to join the waiting list." : " Please wait a moment."),
    ja: "いらっしゃいませ。申し訳ございません、ただいま満席です。" + (queue ? "「順番待ち」とおっしゃっていただければ番号をお取りします。" : "少々お待ちください。"),
    ko: "어서 오세요. 죄송합니다, 지금 자리가 다 찼습니다." + (queue ? " '번호표'라고 말씀하시면 대기 번호를 드립니다." : " 잠시만 기다려 주세요."),
  })[lang] || "歡迎光臨，不好意思，目前客滿，" + (queue ? "可以說「我要候位」幫您取號" : "請稍候一下"),
  /** 寵物進店：提醒規定（custom：自己寫的中文） */
  petRule: (lang, custom) => ({
    en: "Hello! Please keep your pet in a carrier or stroller. Thank you.",
    ja: "こんにちは。ペットはキャリーやカートに入れていただけますよう、お願いいたします。",
    ko: "안녕하세요. 반려동물은 이동장이나 유모차에 넣어 주세요. 감사합니다.",
  })[lang] || (custom?.trim() || "您好，本店寵物請放在推車或籠子裡，謝謝配合"),
  /** 寵物進店：歡迎毛小孩 */
  petWelcome: (lang, dog, custom) => ({
    en: dog ? "What a cute dog! Welcome!" : "What a cute cat! Welcome!",
    ja: dog ? "かわいいワンちゃん、いらっしゃいませ！" : "かわいいネコちゃん、いらっしゃいませ！",
    ko: dog ? "귀여운 강아지, 어서 오세요!" : "귀여운 고양이, 어서 오세요!",
  })[lang] || (custom?.trim() || (dog ? "哇，可愛的狗狗，歡迎光臨！" : "哇，可愛的貓咪，歡迎光臨！")),
  /** 滿意度調查：謝謝光臨＋問滿意嗎 */
  surveyAsk: (lang) => ({ en: "Thank you for coming! Were you happy with everything today?", ja: "ありがとうございました。本日はご満足いただけましたか？", ko: "감사합니다. 오늘 만족하셨나요?" })[lang] || "謝謝光臨，今天還滿意嗎？",
  /** 客人回答之後（score：2 滿意、1 普通、0 不滿意） */
  surveyReply: (lang, score) => (({
    en: ["We're very sorry. We'll do better, and our staff will come to help.", "Thank you for your feedback. We'll keep improving.", "Thank you so much! See you again!"],
    ja: ["申し訳ございません。改善いたします。ただいま店員がまいります。", "ご意見ありがとうございます。もっと頑張ります。", "ありがとうございます！またのお越しをお待ちしております。"],
    ko: ["죄송합니다. 개선하겠습니다. 직원이 곧 오겠습니다.", "의견 감사합니다. 더 노력하겠습니다.", "감사합니다! 또 오세요!"],
  })[lang] || ["很抱歉，我們會改進，已經請店員過來了解", "謝謝您的意見，我們會更努力", "謝謝您的鼓勵，歡迎再來！"])[score],
  /** 訂位的客人到了 */
  reserveWelcome: (lang, name, time, size) => ({
    en: `Welcome! Your table for ${size} at ${time} is ready. Our staff will be right with you.`,
    ja: `いらっしゃいませ。${time}、${size}名様でご予約の${name}様ですね。ただいまご案内いたします。`,
    ko: `어서 오세요. ${time}에 ${size}분 예약하신 ${name}님이시죠. 곧 안내해 드리겠습니다.`,
  })[lang] || `${name}您好，歡迎光臨，您 ${spokenTime(time)} ${size} 位的訂位已經準備好了，馬上幫您帶位`,
  /** 客人說有訂位、但對不上名字 */
  reserveUnknown: (lang) => ({ en: "Thank you. Our staff will check your reservation right away.", ja: "かしこまりました。ただいま店員がご予約を確認いたします。", ko: "알겠습니다. 직원이 바로 예약을 확인해 드리겠습니다." })[lang]
    || "好的，請稍等，店員馬上幫您確認訂位",
  /** 不是店員的人進了員工區 */
  zoneWarn: (lang) => ({ en: "Excuse me, this area is for staff only. Please ask our staff if you need help.", ja: "恐れ入りますが、こちらはスタッフ専用です。ご用の際は店員にお声がけください。", ko: "죄송합니다. 이곳은 직원 전용 구역입니다. 도움이 필요하시면 직원에게 말씀해 주세요." })[lang]
    || "不好意思，這裡是員工區喔，需要幫忙請找店員",
  /** 邀請留評論（qr：畫面上有 QR Code） */
  reviewAsk: (lang, qr) => ({
    en: qr ? "If you enjoyed your visit, please scan the QR code to leave us a review!" : "If you enjoyed your visit, we'd love a review on Google!",
    ja: qr ? "よろしければ、QRコードからレビューをお願いします！" : "よろしければ、Googleでレビューをお願いします！",
    ko: qr ? "괜찮으시면 QR 코드로 리뷰를 남겨 주세요!" : "괜찮으시면 구글에 리뷰를 남겨 주세요!",
  })[lang] || (qr ? "喜歡的話，歡迎掃畫面上的 QR Code 幫我們留個評論喔" : "喜歡的話，歡迎在 Google 幫我們留個評論喔"),
  /** 熟客生日（name 可以是空的） */
  birthday: (lang, name) => ({ en: "Happy birthday! Wishing you a wonderful year!", ja: "お誕生日おめでとうございます！素敵な一年になりますように。", ko: "생일 축하드립니다! 행복한 한 해 되세요!" })[lang]
    || (name ? name + "，" : "") + "祝您生日快樂，天天開心！",
  /** 集滿點數（reward：自己寫的中文獎品，空白就不說是什麼） */
  stampFull: (lang, goal, reward) => ({
    en: `Congratulations! You've collected ${goal} stamps and earned a reward. Please let our staff know.`,
    ja: `おめでとうございます！ポイントが${goal}個たまりました。特典がございますので、店員にお声がけください。`,
    ko: `축하합니다! 도장 ${goal}개를 모으셨어요. 직원에게 말씀해 주세요.`,
  })[lang] || `恭喜您集滿 ${goal} 點，` + (reward?.trim() ? `可以兌換${reward.trim()}，` : "可以兌換好禮，") + "請跟店員說喔",
  /** 差一點就集滿 */
  stampAlmost: (lang) => ({ en: "Just one more visit to complete your stamp card!", ja: "あと一回でポイントカードがいっぱいになります！", ko: "한 번만 더 오시면 도장을 다 모으세요!" })[lang] || "再來一次就集滿點數囉",
  staffCalled: (lang, already) => (already
    ? { en: "A staff member is on the way. Please wait a moment.", ja: "ただいまスタッフが参りますので、少々お待ちください。", ko: "직원이 곧 갈 거예요. 잠시만 기다려 주세요." }[lang] || "已經通知店員了，請稍等一下"
    : { en: "Sure, I've called a staff member. Please wait a moment.", ja: "かしこまりました。スタッフをお呼びしましたので、少々お待ちください。", ko: "네, 직원을 불렀습니다. 잠시만 기다려 주세요." }[lang] || "好的，已經幫您通知店員，請稍等一下"),
};

export class ShopGreeter {
  constructor() { this.lastWelcome = -REPEAT_MS; this.lastThanks = -REPEAT_MS; this.onArrive = null; this.left = new LeftBehind(); this.loiter = new Loiter(); this.reset(); }
  get count() { return this.stable; }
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

// 滿意度調查：客人的回答（先看不滿意（「不好」裡有「好」），再看普通，最後看滿意；和 Android 版 ShopPhrases 相同）
export const SURVEY_BAD = /不好|不滿意|不太滿意|很差|太差|太慢|難吃|不喜歡|很爛|糟|\b((?<!not )bad|terrible|poor|awful|not good|not great|unhappy)\b|良くない|不満|まずい|悪い|별로|불만|나빠|맛없/i;
export const SURVEY_OK = /普通|還好|還可以|還行|一般|馬馬虎虎|\b(so-so|okay|ok|not bad|average|fine)\b|まあまあ|ふつう|그저 그래|보통|괜찮/i;
export const SURVEY_GOOD = /很好|不錯|滿意|很棒|很讚|讚|好吃|喜歡|開心|太好了|\b(good|great|excellent|awesome|amazing|love|perfect|happy|yes)\b|良かった|満足|最高|おいしい|美味しい|よかった|좋아|만족|최고|맛있/i;
/** 聽到的話是哪一種回答（2 滿意、1 普通、0 不滿意；聽不出來是 null） */
export function surveyScore(t) { return SURVEY_BAD.test(t) ? 0 : SURVEY_OK.test(t) ? 1 : SURVEY_GOOD.test(t) ? 2 : null; }
