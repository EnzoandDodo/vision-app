// 設定（存在 localStorage，只在這台裝置）。預設值和 Android 版相同。
const DEFAULTS = {
  // 警報
  strangerAlert: true, dangerAlert: true, vibrate: true, sound: false, strangerPhoto: false,
  // 效能
  powerSave: false, idleSlowdown: true, showStats: false,
  // 推播（預設關閉，只傳文字）
  pushEnabled: false, pushServer: "https://ntfy.sh", pushTopic: "", location: "", shareOn: false, shareCode: "",
  // 語音
  voice: true, voiceFamily: true, voiceShop: false, voiceShopGender: true, voiceShopCare: true, voiceShopRegulars: true, voiceShopNotify: true, voiceShopNotifyVisits: 3, voiceShopNotifyName: true, voiceShopChime: true, voiceShopForeign: true, voiceShopWelcomeEn: false, voiceShopLeftBehind: true, voiceShopNoStaff: true, voiceShopNoStaffSec: 60, voiceShopAnnounce: false, voiceShopAnnounceText: "", voiceShopAnnounceMin: 30, voiceShopLastCall: true, voiceShopQueue: false, voiceShopHeat: true, signName: "", signText: "", signWifi: "", signWifiPass: "", signUrl: "", signUrlLabel: "", signDim: true, voiceShopLoiter: false, voiceShopClock: true, voiceShopSurvey: false, voiceShopSurveyPush: true, voiceShopBirthday: true, voiceShopStamp: false, voiceShopStampGoal: 10, voiceShopStampReward: "", voiceShopWeekly: true, voiceShopWeeklyLast: "", voiceShopReserve: true, voiceShopHoliday: true, voiceShopHolidayDate: "", voiceShopHolidayText: "", voiceShopZone: false, voiceShopZoneCells: "", voiceShopZoneSay: true, voiceShopReview: false, voiceShopReviewUrl: "", voiceShopClockPush: false, voiceShopCapacity: 0, voiceShopPet: false, voiceShopPetMode: "rule", voiceShopPetText: "", voiceShopPetPush: false, shareAudio: false, voiceShopLoiterMin: 5, voiceShopLoiterSay: true, voiceCloud: false, voiceCloudName: "Kore", voiceShopInfo: "", voiceShopCallStaff: true, voiceShopHours: false, voiceShopOpen: "09:00", voiceShopClose: "21:00", voiceShopReport: true, voiceShopGuard: true, voiceShopHoursState: "", voicePets: true, voiceAlerts: true,
  // 功能開關（跑不動可以關掉）
  objects: true, faces: true, pets: true, customItems: true, gestures: false, memory: true,
  // 手勢
  gestureFamilyOnly: true, gesturePinchZoom: true, gestureSwapHands: false,
  // 聲音辨識（麥克風預設關閉；不錄音、不存檔、不上傳）
  soundEnabled: false, soundShow: true, soundPetVoice: true, soundAlertKeys: null,
  clapEnabled: null, clapCustom: [], clapAlerts: [],
  parrot: false,          // 鸚鵡模式：念出字幕說完的句子
  parrotAi: true,         // 鸚鵡改成 AI 回覆（免費 AI；文字會送到 Google 或 Groq）；預設打開
  aiName: "小鸚",         // AI 助理的名字
  aiLast: "groq",         // 優先用的雲端 AI（預設 Groq；按「切換到下一個雲端 AI」才會改），失敗時自動換另一個
  voiceName: "",          // 語音播報的聲音（空白＝自動，優先台灣女聲）
  voiceBreeze: true,      // 用台灣腔女聲 Breeze2（聯發科，在裝置上合成）；預設打開（iPhone 也是），第一次自動下載模型
  voicePitch: 1,
  voicePrint: true,       // 聲紋：聽聲音認出是哪個家人在說話（家人單獨在鏡頭前說話時學；全部在裝置上）
  captions: false,        // 說話字幕（語音轉文字，只顯示在畫面上）   // clapEnabled null：電腦預設開、手機預設關
  // 居家機器人（跌倒、房間、危險、檢查點預設開；障礙物、距離預設關）
  robotFall: true, robotLyingSeconds: 60, robotScene: true, robotFireAlert: true, robotWaterAlert: true,
  robotNightHour: 22, robotUnattendedMinutes: 10, robotObstacles: false, robotDepth: false,
  // 網頁版專用
  maxWidth: 640,          // 辨識用的畫面寬度（越小越快）
  autoTuned: false,       // 第一次測速後已自動調整過
};

let cache = null;

function load() {
  if (!cache) {
    try { cache = { ...DEFAULTS, ...JSON.parse(localStorage.getItem("settings") || "{}") }; } catch { cache = { ...DEFAULTS }; }
    // 0.9.33：速度統計改成預設關閉（已存的舊設定也關一次；之後使用者自己打開就照使用者的）
    // AI 回覆只用內建金鑰：刪掉舊版存的金鑰、模型、選擇
    if (["aiKey", "aiKeys", "aiModels", "aiProvider"].some((k) => k in cache)) {
      for (const k of ["aiKey", "aiKeys", "aiModels", "aiProvider"]) delete cache[k];
      save();
    }
    // 網頁版會把整份設定（含預設值）存起來：AI 回覆改成預設打開時，舊的「關」也改成開一次；之後照使用者的
    // 台灣腔女聲改成預設打開（V2：iPhone／iPad 也打開一次）
    if (!cache.breezeOnV2) { cache.voiceBreeze = true; cache.breezeOnV1 = cache.breezeOnV2 = true; save(); }
    if (!cache.aiGroqV1) { cache.aiLast = "groq"; cache.aiGroqV1 = true; save(); }   // Groq 改成優先
    if (!cache.aiOnV1) { cache.parrotAi = true; cache.aiOnV1 = true; save(); }
    if (!cache.gesturesOffV1) { cache.gestures = false; cache.gesturesOffV1 = true; save(); }   // 手勢控制改成預設關閉（關一次）
    if (!cache.statsOffV1) { cache.showStats = false; cache.statsOffV1 = true; save(); }
    if (!cache.pushTopic) {
      const chars = "abcdefghijkmnpqrstuvwxyz23456789";
      const r = crypto.getRandomValues(new Uint8Array(16));
      cache.pushTopic = "vision-" + Array.from(r, (b) => chars[b % chars.length]).join("");
      save();
    }
  }
  return cache;
}

function save() { localStorage.setItem("settings", JSON.stringify(cache)); }

/** 回到預設值時保留的：推播頻道（等於密碼，家人已訂閱）、位置、自訂聲音描述、上次成功的 AI、自動測速的結果、一次性的升級記號 */
const KEEP_ON_RESET = ["shareCode", "voiceShopInfo", "voiceShopAnnounceText", "voiceShopStampReward", "voiceShopWeeklyLast", "voiceShopHolidayDate", "voiceShopHolidayText", "voiceShopZoneCells", "voiceShopReviewUrl", "signName", "signText", "signWifi", "signWifiPass", "signUrl", "signUrlLabel", "pushServer", "pushTopic", "location", "clapCustom", "aiLast", "maxWidth", "autoTuned"];

/** 所有設定回到預設值（保留 KEEP_ON_RESET 和 …V1 記號） */
export function resetSettings() {
  const old = load();
  const keep = Object.fromEntries(Object.entries(old).filter(([k]) => KEEP_ON_RESET.includes(k) || /V1$/.test(k)));
  cache = { ...DEFAULTS, ...keep };
  save();
}

export const settings = new Proxy({}, {
  get: (_, k) => load()[k],
  set: (_, k, v) => { load()[k] = v; save(); return true; },
});

/** 這個瀏覽器能做什麼（做不到的功能在設定裡顯示原因並停用） */
export const caps = {
  // CLAP 開放描述聲音辨識：模型約 150 MB，執行時要 1 GB 以上記憶體 → iPhone／iPad 的 Safari 會被系統關掉，所以停用
  vibrate: "vibrate" in navigator,
  mic: !!(navigator.mediaDevices?.getUserMedia && (window.AudioContext || window.webkitAudioContext)),
  battery: "getBattery" in navigator,
  wakeLock: "wakeLock" in navigator,
  share: !!navigator.canShare,
  mediaRecorder: "MediaRecorder" in window,
  notifications: "Notification" in window,
  isIOS: /iP(hone|ad|od)/.test(navigator.userAgent) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1),
  isMobile: /Android|Mobi|iP(hone|ad|od)/.test(navigator.userAgent),
  standalone: matchMedia("(display-mode: standalone)").matches || navigator.standalone === true,
};

caps.clap = caps.mic && !caps.isIOS && typeof Worker !== "undefined";
// 說話字幕：模型約 240 MB，iPhone／iPad 的 Safari 記憶體不夠（和 CLAP 一樣停用）
caps.captions = caps.mic && !caps.isIOS && typeof Worker !== "undefined";
/** 聲紋（只需要 VAD 和約 28 MB 的聲紋模型）：iPhone／iPad 也可以 */
caps.voiceprint = caps.mic && typeof Worker !== "undefined";
/** CLAP 是否開啟：沒設定過時，電腦預設開、Android 手機預設關 */
export const clapOn = () => caps.clap && (settings.clapEnabled ?? !caps.isMobile);
