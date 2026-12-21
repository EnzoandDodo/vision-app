// 警報、語音播報、推播（ntfy）、找東西的記錄
import { settings, caps } from "./settings.js";
import { KNIFE, SCISSORS, NAMES, Vocab, labelName } from "./labels.js";
import { idb } from "./storage.js";
import { breeze } from "./breeze.js";
import { hasLatin } from "./speechtext.js";
import { timeWord } from "./shop.js";
import { cloudVoice } from "./cloudvoice.js";

/** 這句是什麼語言：有韓文字母 → ko，有假名 → ja，沒有漢字但有英文字母 → en，其他 → zh（和 Android 版 Speaker.langOf 相同） */
export function langOf(text) {
  if (/[\uAC00-\uD7AF\u1100-\u11FF]/.test(text)) return "ko";
  if (/[\u3040-\u30FF]/.test(text)) return "ja";
  if (!/[\u4E00-\u9FFF]/.test(text) && (text.match(/[A-Za-z]/g) || []).length >= 3) return "en";
  return "zh";
}
const LOCALE = { en: "en-US", ja: "ja-JP", ko: "ko-KR" };

// ---- 語音 ----
const EMOJI = /[\p{Extended_Pictographic}\uFE0F\u200D]/gu;
// 常見的台灣中文女聲（瀏覽器的語音 API 沒有標男女，只能看名字）
//   Edge：HsiaoChen、HsiaoYu（線上自然語音）；Windows：Hanhan、Yating；Apple：Mei-Jia；Chrome：Google 國語（臺灣）
const FEMALE = /HsiaoChen|HsiaoYu|Hanhan|Yating|Mei-?Jia|美佳|Google\s*國語|曉臻|曉雨/i;
const MALE = /YunJhe|Zhiwei|雲哲|志偉/i;
export const voiceGender = (v) => FEMALE.test(v.name) ? "女聲" : MALE.test(v.name) ? "男聲" : "";

export const speaker = {
  voice: null,
  status: "不支援",
  lastGreet: new Map(),
  lastActive: 0,
  /** 中文聲音：台灣優先，再來不用網路的，再來女聲 */
  voices() {
    if (!("speechSynthesis" in window)) return [];
    const rank = (v) => (/zh[-_]TW/i.test(v.lang) ? 0 : /zh[-_](HK|Hant)/i.test(v.lang) ? 2 : 1) * 10 +
      (v.localService ? 0 : 3) + (FEMALE.test(v.name) ? 0 : MALE.test(v.name) ? 2 : 1);   // 不用網路的優先（念的內容不送雲端）
    return speechSynthesis.getVoices().filter((v) => /^(zh|cmn)/i.test(v.lang)).sort((a, b) => rank(a) - rank(b));
  },
  applyVoice() {
    if (settings.voiceBreeze) {
      this.status = breeze.error ? `台灣腔女聲無法使用：${breeze.error}（改用瀏覽器的聲音）`
        : breeze.ready ? "可用（台灣腔女聲 Breeze2；有英文的句子用瀏覽器的聲音）" : "台灣腔女聲載入中…";
    }
    if (!("speechSynthesis" in window)) return;
    const vs = this.voices();
    this.voice = vs.find((v) => v.name === settings.voiceName) || vs[0] || null;
    const all = speechSynthesis.getVoices().length;
    if (!settings.voiceBreeze) this.status = this.voice ? `可用（${this.voice.name}${voiceGender(this.voice) ? "，" + voiceGender(this.voice) : ""}）`
      : (all ? "沒有中文語音，請到系統設定下載" : "載入中…");
  },
  init() {
    // 台灣腔女聲：開 App 3 秒後才載入，不和畫面辨識的模型搶下載；載好之前先用瀏覽器的聲音
    if (settings.voiceBreeze) setTimeout(() => this.loadBreeze().catch(() => {}), 3000);
    if (!("speechSynthesis" in window)) { if (!settings.voiceBreeze) this.status = "這個瀏覽器沒有語音功能"; return; }
    this.applyVoice();
    speechSynthesis.onvoiceschanged = () => this.applyVoice();
  },
  /** 載入台灣腔女聲（選了才載入；之後從瀏覽器快取） */
  loadBreeze() {
    const p = breeze.load();
    p.then(() => this.applyVoice(), () => this.applyVoice());
    this.applyVoice();
    return p;
  },
  /** iOS 要在使用者點擊時先講一次，之後才能自動播報 */
  unlock() {
    if (settings.voiceBreeze) breeze.unlock();
    if (settings.voiceCloud) cloudVoice.unlock();
    if (this.unlocked || !("speechSynthesis" in window)) return;
    this.unlocked = true;
    const u = new SpeechSynthesisUtterance(" ");
    u.volume = 0;
    speechSynthesis.speak(u);
  },
  /** force：試聽、鸚鵡模式（語音播報關著也念） */
  /** lang：zh、en、ja、ko（沒給就看文字判斷）；警報（urgent）一律用瀏覽器的聲音，比較快 */
  say(text, urgent = false, force = false, lang = null) {
    if (!settings.voice && !force) return;
    const clean = text.replace(EMOJI, "").trim();
    if (!clean) return;
    lang ||= langOf(clean);
    if (urgent) cloudVoice.stop();
    if (!urgent && settings.voiceCloud && cloudVoice.available) {
      this.lastActive = performance.now();
      cloudVoice.speak(clean, lang, settings.voiceCloudName || "Kore", (t) => this.local(t, false, lang));
      return;
    }
    this.local(clean, urgent, lang);
  },
  /** 瀏覽器（或 Breeze）的聲音：中文用選的聲音，英日韓用瀏覽器那個語言的聲音 */
  local(clean, urgent, lang) {
    if (lang !== "zh") {
      if (!("speechSynthesis" in window)) return;
      if (urgent) speechSynthesis.cancel();
      const u = new SpeechSynthesisUtterance(clean);
      u.lang = LOCALE[lang];
      const v = speechSynthesis.getVoices().find((x) => x.lang.replace("_", "-").startsWith(LOCALE[lang].slice(0, 2)));
      if (v) u.voice = v;
      u.onend = u.onerror = () => { this.lastActive = performance.now(); };
      this.lastActive = performance.now();
      speechSynthesis.speak(u);
      return;
    }
    // 台灣腔女聲：選了、載入好、句子裡沒有英文才用
    if (settings.voiceBreeze && breeze.ready && !hasLatin(clean)) {
      if (urgent && "speechSynthesis" in window) speechSynthesis.cancel();
      this.lastActive = performance.now();
      breeze.speak(clean, urgent);
      return;
    }
    if (!("speechSynthesis" in window)) return;
    if (urgent) { speechSynthesis.cancel(); breeze.ready && breeze.stop(); }
    const u = new SpeechSynthesisUtterance(clean);
    u.lang = this.voice?.lang || "zh-TW";
    if (this.voice) u.voice = this.voice;
    u.pitch = settings.voicePitch || 1;
    u.onend = u.onerror = () => { this.lastActive = performance.now(); };
    this.lastActive = performance.now();
    speechSynthesis.speak(u);
  },
  /** 鸚鵡模式：念出聽到的話 */
  parrot(text, lang = null) { this.say(text, false, true, lang); },
  /** 正在念或剛念完 0.8 秒內：麥克風聽到的是自己，字幕不辨識 */
  busy() {
    const now = performance.now();
    if (breeze.busy() || cloudVoice.busy()) this.lastActive = now;
    if ("speechSynthesis" in window && (speechSynthesis.speaking || speechSynthesis.pending)) this.lastActive = now;
    return now - this.lastActive < 800;
  },
  stop() { cloudVoice.stop(); if (breeze.ready) breeze.stop(); if ("speechSynthesis" in window) speechSynthesis.cancel(); },
  greet(faces, petNames) {
    if (!settings.voice) return;
    const now = performance.now();
    const cooled = (k) => {
      const last = this.lastGreet.get(k);
      if (last !== undefined && now - last < 10 * 60000) return false;
      this.lastGreet.set(k, now);
      return true;
    };
    if (settings.voiceFamily) {
      for (const n of new Set(faces.filter((f) => f.state === "KNOWN").map((f) => f.name))) if (cooled("p:" + n)) this.say(`${n}，${timeWord()}`);
    }
    if (settings.voicePets) {
      for (const n of new Set(petNames)) if (cooled("a:" + n)) this.say(`看到${n}`);
    }
  },
};

// ---- 推播（只送文字，預設關閉）----
export async function push(title, message, tags = "warning") {
  // 標題放在網址參數（HTTP 標頭不能放中文）；純文字 POST 不需要 CORS 預檢
  const url = `${settings.pushServer.replace(/\/+$/, "")}/${encodeURIComponent(settings.pushTopic)}` +
    `?title=${encodeURIComponent(title)}&priority=high&tags=${tags}`;
  const r = await fetch(url, { method: "POST", body: message });
  return `HTTP ${r.status}`;
}

// ---- 聲音 ----
let audio = null;
function beep() {
  try {
    audio ??= new AudioContext();
    const o = audio.createOscillator(), g = audio.createGain();
    o.frequency.value = 880;
    g.gain.value = 0.3;
    o.connect(g).connect(audio.destination);
    o.start();
    o.stop(audio.currentTime + 0.4);
  } catch (e) { console.warn("無法播放提示音", e); }
}

// ---- 警報 ----
const COOLDOWN_MS = 10000;
const DANGER = new Set([KNIFE, SCISSORS]);

export class AlertManager {
  constructor() { this.lastAlert = new Map(); this.alertedFaces = new Set(); this.pausedUntil = 0; this.onAlert = null; this.onPhoto = null; }
  get paused() { return performance.now() < this.pausedUntil; }

  check(objects, faces) {
    const now = performance.now();
    const visible = new Set(faces.map((f) => f.trackId));
    if (now < this.pausedUntil) { this.retain(visible); return; }
    if (settings.dangerAlert) {
      const danger = objects.filter((o) => o.isNew && DANGER.has(o.cls));
      if (danger.length) this.fire("danger", `⚠️ 偵測到${[...new Set(danger.map((o) => NAMES[o.cls]))].join("、")}`, now);
    }
    if (settings.strangerAlert) {
      const s = faces.filter((f) => f.state === "STRANGER" && f.confirmedStranger && !this.alertedFaces.has(f.trackId));
      if (s.length) {
        s.forEach((f) => this.alertedFaces.add(f.trackId));
        if (this.fire("stranger", `⚠️ 陌生人出現（${s.length} 位）`, now) && settings.strangerPhoto) this.onPhoto?.("stranger");
      }
    }
    this.retain(visible);
  }

  retain(visible) { for (const id of [...this.alertedFaces]) if (!visible.has(id)) this.alertedFaces.delete(id); }

  found(message) { this.lastAlert.delete("found"); this.fire("found", message, performance.now()); }

  /** 聲音警報：同一種聲音 30 秒內只警報一次；手勢暫停警報時不發 */
  sound(key, message) {
    const now = performance.now();
    if (now < this.pausedUntil) return false;
    return this.fire("sound_" + key, message, now, 30000);
  }

  /** 居家事件（跌倒、火焰、檢查點…）：各自的冷卻時間；手勢暫停警報時也照發（安全相關） */
  event(key, message, cooldown) { return this.fire("event_" + key, message, performance.now(), cooldown); }

  fire(kind, message, now, cooldown = COOLDOWN_MS) {
    const last = this.lastAlert.get(kind);
    if (last !== undefined && now - last < cooldown) return false;
    this.lastAlert.set(kind, now);
    if (settings.vibrate && caps.vibrate) navigator.vibrate([250, 120, 250]);
    if (settings.sound) beep();
    this.onAlert?.(message);
    return true;
  }
}

// ---- 找東西：每種東西記住最後看到的時間、位置和縮圖（只存在這台裝置）----
export const FINDABLE = new Set([67, 65, 63, 73, 24, 26, 28, 25, 39, 41, 40, 45, 76, 43, 42, 44,
  64, 66, 74, 75, 77, 78, 79, 32, 29, 27, 34, 35, 38, 36, 31, 30, 33, 37, 46, 47, 49]);

export class ObjectMemory {
  constructor() { this.lastSaved = new Map(); this.index = {}; }

  async load() { this.index = (await idb.get("kv", "sightings")) || {}; return this; }

  key(cls) { return Vocab.isCustom(cls) ? "c:" + Vocab.nameOf(cls) : String(cls); }
  clsOf(key) {
    if (key.startsWith("c:")) { const i = Vocab.names.indexOf(key.slice(2)); return i >= 0 ? Vocab.BASE + i : null; }
    const c = parseInt(key, 10);
    return FINDABLE.has(c) ? c : null;
  }

  update(objects, frame, location = settings.location) {
    const now = Date.now();
    for (const o of objects) {
      const custom = Vocab.isCustom(o.cls);
      if ((!FINDABLE.has(o.cls) && !custom) || o.score < (custom ? 0.35 : 0.5)) continue;
      if (now - (this.lastSaved.get(o.cls) ?? 0) < 20000) continue;
      this.lastSaved.set(o.cls, now);
      const k = this.key(o.cls);
      this.index[k] = { time: now, location };
      this.saveThumb(k, o, frame);
      idb.set("kv", "sightings", this.index);
    }
  }

  saveThumb(k, o, frame) {
    const W = 480, H = Math.round(frame.height * W / frame.width);
    const c = Object.assign(document.createElement("canvas"), { width: W, height: H });
    const x = c.getContext("2d");
    x.drawImage(frame, 0, 0, W, H);
    x.strokeStyle = "rgb(255,214,10)";
    x.lineWidth = 5;
    x.strokeRect(o.left * W, o.top * H, (o.right - o.left) * W, (o.bottom - o.top) * H);
    c.toBlob((b) => b && idb.set("blobs", "thumb:" + k, b), "image/jpeg", 0.8);
  }

  all() {
    return Object.entries(this.index).map(([k, v]) => ({ key: k, cls: this.clsOf(k), ...v }))
      .filter((s) => s.cls !== null).sort((a, b) => b.time - a.time);
  }

  thumb(key) { return idb.get("blobs", "thumb:" + key); }

  async clear() {
    for (const k of Object.keys(this.index)) await idb.del("blobs", "thumb:" + k);
    this.index = {}; this.lastSaved.clear();
    await idb.set("kv", "sightings", this.index);
  }
}

export function ago(time) {
  const min = Math.floor((Date.now() - time) / 60000);
  return min < 1 ? "剛剛" : min < 60 ? `${min}分鐘前` : `${Math.floor(min / 60)}小時前`;
}

export { labelName };
