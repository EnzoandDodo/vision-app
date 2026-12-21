// 每一幀的辨識流程：物體 → 自訂物品 → 追蹤 → 人臉 → 寵物 → 手勢 → 找東西 → 警報 → 語音
// （和 Android 版 VisionEngine.kt 相同的順序與規則）
import { settings, caps, clapOn } from "./settings.js";
import { PERSON, CAT, DOG, KNIFE, SCISSORS, Vocab, labelName } from "./labels.js";
import { ObjectTracker } from "./tracker.js";
import { Detector, CustomDetector, benchmark, preprocess } from "./detector.js";
import { FacePipeline, MATCH_THRESHOLD } from "./face.js";
import { PetPipeline, PET_THRESHOLD } from "./pet.js";
import { GestureControl, GestureMap, GESTURE_LABELS, PINCH_LABEL, handLabel } from "./gesture.js";
import { EmbeddingDB } from "./storage.js";
import { AlertManager, ObjectMemory, speaker, push, ago, FINDABLE, langOf } from "./alerts.js";

/** 可以用說的打開／關掉的設定：名稱 → [設定 key, 中文說明, 關掉會少了保護] */
const VOICE_TOGGLES = {
  STRANGER_ALERT: ["strangerAlert", "陌生人出現時警報", true],
  DANGER_ALERT: ["dangerAlert", "偵測到刀、剪刀時警報", true],
  ALERT_VIBRATE: ["vibrate", "警報時震動", false],
  ALERT_SOUND: ["sound", "警報時發出聲音", false],
  STRANGER_PHOTO: ["strangerPhoto", "陌生人出現時拍照存證", true],
  PUSH: ["pushEnabled", "推播通知到家人手機", true],
  POWER_SAVE: ["powerSave", "省電模式", false],
  IDLE_SLOWDOWN: ["idleSlowdown", "閒置降速", false],
  VOICE: ["voice", "語音播報", false],
  GREET_FAMILY: ["voiceFamily", "家人出現時打招呼", false],
  SHOP_GREET: ["voiceShop", "商店模式（客人來說歡迎光臨、離開說謝謝光臨）", false],
  GREET_PETS: ["voicePets", "寵物出現時唸名字", false],
  VOICE_ALERTS: ["voiceAlerts", "警報、找到東西時唸出來", false],
  OBJECTS: ["objects", "物體偵測（顯示物品的框）", false],
  FACES: ["faces", "人臉辨識（家人／陌生人）", true],
  PETS: ["pets", "寵物個體辨識", false],
  CUSTOM_ITEMS: ["customItems", "自訂物品偵測（鑰匙、眼鏡…）", false],
  MEMORY: ["memory", "找東西記錄", false],
  GESTURES: ["gestures", "手勢控制", false],
  GESTURE_FAMILY_ONLY: ["gestureFamilyOnly", "只接受登記的家人比手勢", true],
  PINCH_ZOOM: ["gesturePinchZoom", "捏合連續縮放手勢", false],
  SWAP_HANDS: ["gestureSwapHands", "手勢左右手對調", false],
  SOUND_LABEL: ["soundShow", "畫面上顯示聽到的聲音", false],
  PET_VOICE: ["soundPetVoice", "寵物叫時唸名字", false],
  FALL: ["robotFall", "跌倒、躺在地上偵測", true],
  SCENE: ["robotScene", "場景辨識（房間、火煙、地上有水）", true],
  FIRE_ALERT: ["robotFireAlert", "火焰、濃煙警報", true],
  WATER_ALERT: ["robotWaterAlert", "地上有水提醒", false],
  OBSTACLES: ["robotObstacles", "地上障礙物偵測", false],
  DEPTH: ["robotDepth", "估距離", false],
  VOICEPRINT: ["voicePrint", "聽聲音認出是誰在說話（聲紋）", false],
};
import { fetchModelText, fetchModelBuffer, BACKENDS, gpuBroken } from "./runtime.js";
import { SoundMonitor } from "./sound.js";
import { ClapMonitor, SHOW_PROB, SHOW_SIM } from "./clap.js";
import { CaptionMonitor, captionsOn } from "./caption.js";
import { Responder } from "./responder.js";
import { personMemory } from "./memory.js";
import { ShopGreeter, timeWord, parseHm, isOpen, STAFF_WORDS, PHRASES, LANGS, BELONGINGS, ShopQueue, QUEUE_TAKE_WORDS, QUEUE_NEXT_WORDS, QUEUE_AGAIN_WORDS, QUEUE_STATUS_WORDS, surveyScore, RESERVE_WORDS } from "./shop.js";
import { Customers, browserStore, labelOf, REGULAR_VISITS, dayKey as dayKeyOf, stampsOf } from "./customers.js";
import { Reservations, resLabel } from "./reservations.js";
import { holidayOf, helloOf } from "./holidays.js";

/** 櫃台禁區的格子（橫 8 × 直 6，和 Android 版相同） */
export const ZONE_COLS = 8, ZONE_ROWS = 6;
import { playChime } from "./chime.js";
import { Heatmap } from "./heatmap.js";
import { StaffClock, hm } from "./staffclock.js";
import { voicePrints } from "./voiceprint.js";
import { SceneMonitor, DepthEstimator, FallDetector, places, releaseRobotModels, robotModels, SceneVocab, toNCHW, canvas2d } from "./robot.js";

const PAUSE_MS = 10 * 60000;
const IDLE_AFTER_MS = 5000;
// 居家障礙物：自訂物品詞彙裡的這些（和使用者自選的自訂物品輪流偵測），加上主模型的 COCO 類別
export const HOME_SET = ["襪子", "鞋子", "拖鞋", "電線", "延長線", "玩具", "積木", "寵物大便", "紙箱", "塑膠袋",
  "衣服", "毛巾", "購物袋", "積水", "寵物碗", "包裹"];
const OBSTACLE_COCO = new Set([24, 26, 28, 32, 39, 41, 45, 73, 77, 15, 16, 56]);
const BED = 59, COUCH = 57;

export class Engine {
  constructor() {
    this.ui = {};                 // onMessage, onToast, onEnrollStatus, onAlert, onGesture, onSlow
    this.camera = null;           // 相機動作（拍照、錄影、縮放、翻轉），由 app.js 提供
    this.recorder = null;
    this.tracker = new ObjectTracker();
    this.customTracker = new ObjectTracker(1_000_000);
    this.homeTracker = new ObjectTracker(2_000_000);
    this.homeObjects = []; this.userItems = []; this.homeItems = []; this.customRun = 0;
    // 居家機器人
    this.scene = null; this.depth = null; this.obstacles = []; this.lastRobotText = null; this.personSeenAt = 0;
    this.alerts = new AlertManager();
    this.memory = new ObjectMemory();
    this.faceDb = new EmbeddingDB("faces", MATCH_THRESHOLD);
    this.petDb = new EmbeddingDB("pets", PET_THRESHOLD);
    this.detector = null;
    this.parts = {};              // face、pet、custom、gesture：{obj, loading, error}
    this.customObjects = [];
    this.customItemsChanged = true;
    this.frameNo = 0;
    this.searchCls = null;
    this.pendingFaceEnroll = null;
    this.pendingPetEnroll = null;
    this.requestBenchmark = false;
    this.handSeenAt = 0;
    this.pinch = { allowed: false, zoom0: 1, shown: 0 };
    this.lastGestureShown = null;
    this.lastProcessed = 0;
    this.lastActivity = 0;
    this.mode = "全速";
    this.resetStats();
    this.statsText = "";
    this.slowWindows = 0;
    // 聲音辨識
    this.sound = new SoundMonitor((r) => this.onSound(r));
    this.soundSeen = new Map(); this.soundHitAt = new Map(); this.soundLog = []; this.lastPetCall = 0;
    this.visiblePets = [];
    this.clap = new ClapMonitor(this.sound, (r) => this.onClap(r));
    this.clap.onStatus = (t) => { this.clapStatus = t; this.showSoundLabel(); };
    this.yamText = null; this.clapText = null; this.clapStatus = null; this.clapHitAt = new Map();
    // 說話字幕（文字只顯示，不存）
    this.caption = new CaptionMonitor(this.sound, (t) => this.ui.onCaption?.(t));
    this.caption.onStatus = (t) => this.ui.onCaption?.(t);
    this.caption.muted = () => speaker.busy();
    // 鸚鵡模式：照念，或交給 AI 判斷要不要回、回什麼
    // 說話指令（AI 回覆給的）：下一幀做，和手勢一樣
    this.voiceAction = null;
    this.responder = new Responder(() => this.location(), (t) => speaker.parrot(t), (a) => { this.voiceAction = a; },
      Object.fromEntries(Object.entries(VOICE_TOGGLES).map(([k, v]) => [k, v[1]])),
      personMemory, () => this.familyOnCamera(),
      () => this.shopContext());
    /** 商店模式：客人來說歡迎光臨、離開說謝謝光臨（語音播報關著也念） */
    this.shop = new ShopGreeter();
    /** 熟客和來客統計（加密存在這個瀏覽器） */
    this.customers = new Customers({ load: async () => (await browserStore()).load(), save: async (o) => (await browserStore()).save(o) });
    this.shop.onArrive = (n) => this.customers.arrived(n);
    this.custSeenAt = new Map(); this.custOf = new Map(); this.custSweepAt = 0;
    addEventListener("pagehide", () => this.customers.save());
    /** 最近看到的登記家人（名字 → 時間），助理只送鏡頭前那個人的記憶 */
    this.familySeen = new Map();
    this.caption.onStarted = () => this.syncVoiceprint();
    this.caption.onVoice = (voice, emb) => this.voiceOf(voice, emb);
    this.caption.onFinal = (t, voice, emb) => {
      const who = this.voiceOf(voice, emb);
      const ai = settings.parrot && settings.parrotAi;
      const lang = this.heardLang(t, who);
      // 沒開 AI 回覆時，商店模式自己聽排隊叫號、「店員」「結帳」這些詞（開了交給 AI 判斷）
      const q = !ai && settings.voiceShop && settings.voiceShopQueue;
      const sayQ = (r) => { speaker.say(r, false, true, lang); this.ui.onGesture?.("🎫 " + r); };
      // 滿意度調查開著：客人（不是店員）說「很好」「普通」「不滿意」
      // 客人說「我有訂位」：對得上名字就帶位，對不上請店員確認
      if (settings.voiceShop && settings.voiceShopReserve !== false && !who && !this.reservations.isEmpty() && RESERVE_WORDS.test(t)) { this.reserveHeard(t, lang); return; }
      const sc = settings.voiceShop && settings.voiceShopSurvey && !who && this.surveyOpen() ? surveyScore(t) : null;
      if (sc !== null) { this.surveyAnswer(sc, "說的"); return; }
      if (q && QUEUE_NEXT_WORDS.test(t) && this.staffHere(who)) { this.ui.onGesture?.("🎫 " + this.queueNext()); return; }
      if (q && QUEUE_AGAIN_WORDS.test(t) && this.staffHere(who)) { this.ui.onGesture?.("🎫 " + this.queueAgain()); return; }
      if (q && !who && QUEUE_STATUS_WORDS.test(t)) { sayQ(this.queueStatus(lang)); return; }
      if (q && !who && QUEUE_TAKE_WORDS.test(t)) { sayQ(this.queueTake(lang)); return; }
      if (!ai && settings.voiceShop && settings.voiceShopCallStaff !== false && !who && STAFF_WORDS.test(t)) {
        const r = this.callStaff(lang); speaker.say(r, false, true, lang); this.ui.onGesture?.("🗣️ " + r); return;
      }
      if (!settings.parrot) return;
      if (settings.parrotAi) this.responder.heard(t, who); else speaker.parrot(t);
    };
  }

  async init() {
    speaker.init();
    await Promise.all([this.faceDb.load(), this.petDb.load(), this.memory.load()]);
    try { await Vocab.load(fetchModelText, fetchModelBuffer); } catch (e) { console.warn("詞彙表載入失敗", e); }
    this.alerts.onAlert = (msg) => {
      this.ui.onAlert?.(msg);
      if (settings.voiceAlerts) speaker.say(msg, true);
      if (settings.pushEnabled) push("VisionApp 警報", msg).catch((e) => console.warn("推播失敗", e));
    };
    this.alerts.onPhoto = (prefix) => this.camera?.photo(prefix);
  }

  resetStats() {
    this.st = { start: 0, frames: 0, pre: 0, infer: 0, post: 0, face: 0, pet: 0, custom: 0, nCustom: 0, gesture: 0, nGesture: 0, pose: 0, nPose: 0 };
  }

  // ---- 載入模型（背景載入，載好之前那一段先跳過）----
  part(name, open) {
    const p = (this.parts[name] ??= { obj: null, loading: null, error: null });
    if (p.obj || p.error) return p.obj;
    if (!p.loading) {
      p.loading = open().then((o) => {
        if (this.parts[name] !== p) { o?.release?.(); return; }   // 載入期間換了硬體：丟掉
        p.obj = o; this.ui.onToast?.(`${PART_NAMES[name]}已載入`); })
        .catch((e) => { console.error(name, e); p.error = String(e.message || e); this.ui.onToast?.(`${PART_NAMES[name]}無法使用：${p.error}`); })
        .finally(() => { p.loading = null; this.ui.onMessage?.(null); });
      this.ui.onMessage?.(`載入${PART_NAMES[name]}中…`);
    }
    return null;
  }

  unload(name) {
    const p = this.parts[name];
    if (p?.obj) { p.obj.release(); p.obj = null; }
    if (p) p.error = null;
  }

  async ensureDetector(frame) {
    if (this.requestBenchmark) {
      this.requestBenchmark = false;
      gpuBroken.set(false);
      this.detector?.release();
      this.detector = null;
      localStorage.removeItem("backend");
    }
    if (this.detector) return this.detector;
    const saved = localStorage.getItem("backend");
    if (saved) {
      try {
        this.ui.onMessage?.("載入模型中…");
        this.detector = await Detector.open(saved);
        this.ui.onMessage?.(null);
        return this.detector;
      } catch (e) { console.warn("上次的硬體無法使用，重新測速", e); }
    }
    const { detector, results } = await benchmark(frame, (m) => this.ui.onMessage?.(m));
    this.detector = detector;
    localStorage.setItem("backend", detector.ep);
    localStorage.setItem("benchmark", JSON.stringify({ time: Date.now(), results }));
    this.ui.onMessage?.(null);
    this.ui.onBenchmark?.(results, detector);
    this.resetStats();
    // 換了硬體：其他模型也重新載入
    for (const n of Object.keys(this.parts)) this.unload(n);
    return detector;
  }

  shouldProcess(now) {
    const enrolling = this.pendingFaceEnroll || this.pendingPetEnroll || this.parts.face?.obj?.isEnrolling || this.parts.pet?.obj?.isEnrolling;
    if (enrolling) return true;
    let maxFps = Infinity;
    const reasons = [];
    if (settings.powerSave) { maxFps = 15; reasons.push("省電"); }
    if (settings.idleSlowdown && this.lastActivity && now - this.lastActivity > IDLE_AFTER_MS && maxFps > 5) { maxFps = 5; reasons.push("閒置"); }
    this.mode = reasons.length ? `${reasons.join("+")} ≤${maxFps} fps` : "全速";
    if (maxFps !== Infinity && now - this.lastProcessed < 1000 / maxFps) return false;
    this.lastProcessed = now;
    if (!this.lastActivity) this.lastActivity = now;
    return true;
  }

  /** frame：轉正後的畫面（canvas）。回傳要畫的結果，沒處理就回傳 null。
   *  用 GPU 時出錯（有些 iPhone 的 WebGPU 不穩），自動改用 CPU 重新載入，不讓畫面卡在錯誤訊息 */
  async analyze(frame) {
    try {
      return await this.analyzeOnce(frame);
    } catch (e) {
      if (this.detector && this.detector.ep !== "wasm") {
        console.error("GPU 執行失敗，改用 CPU", e);
        gpuBroken.set(true);
        this.detector.release();
        this.detector = null;
        localStorage.setItem("backend", "wasm");
        for (const n of Object.keys(this.parts)) { this.unload(n); delete this.parts[n]; }
        this.resetStats();
        this.ui.onToast?.("這台裝置的 GPU（WebGPU）執行出錯，已自動改用 CPU。設定 → 重新測速 可以再試 GPU。");
        return null;
      }
      throw e;
    }
  }

  async analyzeOnce(frame) {
    const det = await this.ensureDetector(frame);
    const now0 = performance.now();
    if (!this.shouldProcess(now0)) return null;
    this.frameNo++;

    let objects = [], r = null;
    if (settings.objects || settings.faces || settings.pets) {
      r = await det.detect(frame);
      objects = this.tracker.update(r.detections);
    }
    const custom = await this.runCustom(r, frame);
    const allObjects = custom.length ? [...objects, ...custom] : objects;
    const shownObjects = settings.objects ? allObjects : custom;

    // 人臉：有人（或正在登記）才跑
    let faces = { faces: [], ms: 0 };
    if (settings.faces || this.pendingFaceEnroll) {
      const fp = this.part("face", () => FacePipeline.open(det.ep, this.faceDb).then((f) => {
        f.onEnrollStatus = (m, d) => this.ui.onEnrollStatus?.(m, d); return f;
      }));
      if (fp) {
        if (this.pendingFaceEnroll) { fp.startEnroll(this.pendingFaceEnroll); this.pendingFaceEnroll = null; }
        faces = await fp.process(frame, objects.some((o) => o.cls === PERSON));
      }
    }

    // 寵物：有貓狗（或正在登記）才跑
    let petNames = new Map();
    if (settings.pets || this.pendingPetEnroll) {
      const pp = this.part("pet", () => PetPipeline.open(this.petDb).then((p) => {
        p.onEnrollStatus = (m, d) => this.ui.onEnrollStatus?.(m, d); return p;
      }));
      if (pp) {
        if (this.pendingPetEnroll) { pp.startEnroll(this.pendingPetEnroll.cls, this.pendingPetEnroll.name); this.pendingPetEnroll = null; }
        const t = performance.now();
        petNames = await pp.process(frame, objects);
        this.st.pet += performance.now() - t;
      }
    }

    this.runGesture(frame, objects, faces.faces, allObjects, petNames);
    if (this.voiceAction) {
      const cmd = this.voiceAction; this.voiceAction = null;
      Promise.resolve(this.runVoiceAction(cmd, faces.faces, allObjects, petNames)).then((r) => r && this.ui.onGesture?.("🗣️ " + r));
    }
    const distances = this.runRobot(frame, objects, allObjects, faces.faces);
    const loc = this.location();

    if (settings.memory) this.memory.update(allObjects, frame, loc);
    if (this.searchCls !== null && allObjects.some((o) => o.cls === this.searchCls)) {
      const c = this.searchCls;
      this.searchCls = null;
      this.ui.onSearch?.(null);
      this.alerts.found(`🔍 找到了：${labelName(c)}${loc ? `（${loc}）` : ""}`);
    }
    this.visiblePets = allObjects.filter((o) => petNames.has(o.id)).map((o) => [o.cls, petNames.get(o.id).replace(/ \d+%$/, "")]);
    this.alerts.check(objects, faces.faces);
    for (const f of faces.faces) if (f.state === "KNOWN" && f.name) { this.familySeen.set(f.name, performance.now()); if (settings.voiceShop) this.staffSeen(f.name); }
    speaker.greet(faces.faces, [...petNames.values()].map((s) => s.replace(/ \d+%$/, "")));
    if (settings.voiceShop) this.shopFrame(objects, faces.faces, frame, new Set(petNames.keys()));

    const now = performance.now();
    if (allObjects.length || faces.faces.length) this.lastActivity = now;
    this.updateStats(r, faces, now);
    this.recorder?.frame(shownObjects, faces.faces, petNames);
    return { objects: shownObjects, faces: faces.faces, petNames, distances, stats: this.statsText || det.label };
  }

  // ---- 聲音辨識 ----
  async startSound() {
    const ok = await this.sound.start();
    if (ok && clapOn()) this.startClap();
    if (ok && captionsOn()) this.startCaptions();
    else if (ok && this.voiceOnlyOn()) this.startVoiceOnly();
    return ok;
  }
  stopSound() { this.caption.stop(); this.clap.stop(); this.sound.stop(); this.yamText = this.clapText = null; this.ui.onSound?.(null); }

  /** CLAP 在背景下載、載入；失敗不影響 YAMNet */
  async startClap() {
    if (!this.sound.running) return false;
    const ok = await this.clap.start();
    if (!ok) { this.clapStatus = null; this.showSoundLabel(); this.ui.onToast?.("開放描述聲音辨識無法啟動：" + this.clap.error); }
    return ok;
  }
  stopClap() { this.clap.stop(); }

  async startCaptions() {
    if (!this.sound.running) return false;
    const ok = await this.caption.start(false);
    if (!ok) this.ui.onToast?.("說話字幕無法啟動：" + this.caption.error);
    return ok;
  }
  /** 關掉字幕；聲紋還開著就改成只認聲紋 */
  stopCaptions() { this.caption.stop(true); this.startVoiceOnly(); }

  showSoundLabel() {
    const t = [this.yamText, this.clapStatus || this.clapText].filter(Boolean).join("　");
    this.ui.onSound?.(settings.soundShow && t ? t : null);
  }

  /** CLAP 結果：{name, prob, sim, background, custom} 或 null */
  onClap(r) {
    const ok = r && !r.background && r.prob >= SHOW_PROB && r.sim >= SHOW_SIM;
    this.clapText = ok ? `🎧 ${r.name}` : null;
    this.showSoundLabel();
    if (!ok) return;
    const now = performance.now(), key = "clap:" + r.name;
    const prev = this.soundSeen.get(key);
    this.soundSeen.set(key, now);
    if (prev === undefined || now - prev > 10000) {
      this.soundLog.push([Date.now(), "🎧 " + r.name]);
      if (this.soundLog.length > 50) this.soundLog.shift();
      this.lastActivity = now;
    }
    // 自選警報：連續兩次（每 3 秒一次，所以 7 秒內）或一次就很確定
    if ((settings.clapAlerts || []).includes(r.name) && r.prob >= 0.6 && r.sim >= 0.3) {
      const last = this.clapHitAt.get(r.name);
      this.clapHitAt.set(r.name, now);
      if (r.prob >= 0.85 || (last !== undefined && now - last <= 7000)) this.alerts.sound(key, `🎧 聽到${r.name}`);
    }
  }
  recentSounds() { return [...this.soundLog].reverse(); }

  /** list: [{group, score}]（分數由高到低） */
  onSound(list) {
    const now = performance.now();
    this.yamText = list.length ? list.slice(0, 2).map((r) => `🔊 ${r.group.name} ${Math.round(r.score * 100)}%`).join("　") : null;
    this.showSoundLabel();
    const groups = this.sound.groups;
    if (!groups) return;
    const keys = new Set(settings.soundAlertKeys || groups.groups.filter((g) => g.alert).map((g) => g.key));
    const th = groups.alertThreshold;
    for (const { group: g, score } of list) {
      const prev = this.soundSeen.get(g.key);
      this.soundSeen.set(g.key, now);
      if (prev === undefined || now - prev > 10000) {
        this.soundLog.push([Date.now(), g.name]);
        if (this.soundLog.length > 50) this.soundLog.shift();
        this.lastActivity = now;
      }
      // 警報：連續兩次（1.5 秒內）超過門檻，或一次就很確定，避免誤報
      if (keys.has(g.key) && score >= th) {
        const last = this.soundHitAt.get(g.key);
        this.soundHitAt.set(g.key, now);
        if (score >= 0.7 || (last !== undefined && now - last <= 1500)) this.alerts.sound(g.key, `🔊 聽到${g.name}`);
      }
      if ((g.key === "dog" || g.key === "cat") && score >= th && settings.soundPetVoice && settings.voicePets) {
        const cls = g.key === "dog" ? DOG : CAT;
        const names = [...new Set(this.visiblePets.filter(([c]) => c === cls).map(([, n]) => n))];
        if (names.length && now - this.lastPetCall > 30000) { this.lastPetCall = now; speaker.say(`${names.join("和")}在叫`); }
      }
    }
  }

  updateStats(r, faces, now) {
    const s = this.st;
    if (!s.start) s.start = now;
    s.frames++;
    if (r) { s.pre += r.preMs; s.infer += r.inferMs; s.post += r.postMs; }
    s.face += faces.ms;
    if (now - s.start < 1000) return;
    const fps = s.frames * 1000 / (now - s.start);
    const f = (v, n = s.frames) => (v / Math.max(n, 1)).toFixed(1);
    const err = Object.entries(this.parts).filter(([, p]) => p.error).map(([k, p]) => `${PART_NAMES[k]}錯誤：${p.error}`);
    this.statsText = [
      this.detector.label,
      `處理 ${fps.toFixed(1)} fps（${this.mode}）`,
      `前處理 ${f(s.pre)} ms`, `推論   ${f(s.infer)} ms`, `後處理 ${f(s.post)} ms`,
      `人臉   ${f(s.face)} ms（已登記 ${this.faceDb.count()} 人、${this.petDb.count()} 隻寵物）`,
      s.pet ? `寵物   ${f(s.pet)} ms` : "",
      s.nCustom ? `自訂   ${f(s.custom, s.nCustom)} ms（${this.parts.custom.obj?.ep === "webgpu" ? "GPU" : "CPU"}，${this.parts.custom.obj?.slots.length} 種，每 ${this.customEvery()} 幀）` : "",
      s.nGesture ? `手勢   ${f(s.gesture, s.nGesture)} ms（${s.nGesture} 次）` : "",
      this.alerts.paused ? "警報暫停中" : "",
      this.sound.running ? `聲音   ${this.sound.lastMs.toFixed(1)} ms（每 0.5 秒）` : this.sound.error ? `聲音辨識錯誤：${this.sound.error}` : "",
      this.clap.running && this.clap.ready ? `CLAP   ${Math.round(this.clap.lastMs)} ms（${this.clap.ep === "webgpu" ? "GPU" : "CPU"}，每 3 秒）` : "",
      this.caption.running && this.caption.lastMs ? `字幕   ${Math.round(this.caption.lastMs)} ms（每句，CPU）` : this.caption.error ? `字幕錯誤：${this.caption.error}` : "",
      ...this.robotStats(s),
      this.location() ? `位置：${this.location()}` : "",
      ...err,
    ].filter(Boolean).join("\n");
    // 太慢（< 3 fps，而且不是省電／閒置造成的）連續 5 秒：建議關閉最耗時的功能
    if (fps < 3 && this.mode === "全速") {
      if (++this.slowWindows === 5) this.ui.onSlow?.(this.heaviest(s));
    } else this.slowWindows = 0;
    this.lastFps = fps;
    this.resetStats();
    this.st.start = now;
  }

  heaviest(s) {
    const cost = [
      ["customItems", s.nCustom ? s.custom / this.customEvery() / s.nCustom : 0],
      ["gestures", s.gesture / Math.max(s.frames, 1)],
      ["faces", s.face / Math.max(s.frames, 1)],
      ["pets", s.pet / Math.max(s.frames, 1)],
    ].filter(([k, v]) => settings[k] && v > 0).sort((a, b) => b[1] - a[1]);
    return cost.map(([k, v]) => ({ key: k, ms: v }));
  }

  // ---- 自訂物品：共用 320 輸入圖，每隔幾幀跑一次 ----
  customEvery() { return 4 * (settings.powerSave ? 2 : 1); }

  async runCustom(r, frame) {
    const wantUser = settings.customItems, wantHome = settings.robotObstacles;
    if (!wantUser && this.customObjects.length) { this.customObjects = []; this.customTracker.clear(); }
    if (!wantHome && this.homeObjects.length) { this.homeObjects = []; this.homeTracker.clear(); }
    if ((!wantUser && !wantHome) || !Vocab.names.length) return [];
    const cd = this.part("custom", () => CustomDetector.open(this.detector.ep).then((c) => { this.customItemsChanged = true; return c; }));
    if (!cd) return [];
    if (this.customItemsChanged) {
      this.customItemsChanged = false;
      this.userItems = Vocab.selected();
      // 居家詞彙裡已經是使用者自訂物品的就不重複
      this.homeItems = HOME_SET.map((n) => Vocab.names.indexOf(n)).filter((i) => i >= 0 && !this.userItems.includes(i));
      this.customTracker.clear(); this.homeTracker.clear();
      this.customObjects = []; this.homeObjects = [];
    }
    // 兩組詞彙（使用者的自訂物品、居家障礙物）輪流跑
    const sets = [];
    if (wantUser && this.userItems.length) sets.push(0);
    if (wantHome && this.homeItems.length) sets.push(1);
    if (!sets.length) return [];
    const unNew = (list) => list.map((o) => (o.isNew ? { ...o, isNew: false } : o));
    if (this.frameNo % this.customEvery() !== 0) {
      this.customObjects = unNew(this.customObjects); this.homeObjects = unNew(this.homeObjects);
      return [...this.customObjects, ...this.homeObjects];
    }
    const which = sets[this.customRun++ % sets.length];
    cd.setItems(which === 0 ? this.userItems : this.homeItems);
    const t = performance.now();
    const input = r?.input ?? preprocess(frame);
    const dets = await cd.detect(input);
    this.st.custom += performance.now() - t; this.st.nCustom++;
    if (which === 0) this.customObjects = this.customTracker.update(dets); else this.homeObjects = this.homeTracker.update(dets);
    return [...this.customObjects, ...this.homeObjects];
  }

  // ---- 居家機器人：房間、危險、檢查點、距離、障礙物、跌倒 ----
  /** 目前位置：開了認房間就用認出來的房間，否則用設定裡手動填的位置 */
  location() { return (settings.robotScene && this.scene?.room) || settings.location || ""; }

  sceneMonitor() {
    return (this.scene ??= new SceneMonitor(this.detector?.ep !== "wasm", {
      onAlert: (key, msg, cd) => this.alerts.event(key, msg, cd),
      onRoomChanged: () => {},
      onTeach: (t, done) => this.ui.onEnrollStatus?.(t, done),
    }));
  }

  /** 教房間 {room} 或檢查點狀態 {checkpoint, cpRoom, state} */
  teach(t) { this.sceneMonitor().startTeach(t); this.ui.onEnrollStatus?.("準備中…（第一次要下載場景模型約 23 MB）", false); }
  cancelTeach() { this.scene?.cancelTeach(); }
  get places() { return places; }

  runRobot(frame, objects, allObjects, faces) {
    const now = performance.now();
    const personSeen = objects.some((o) => o.cls === PERSON);
    if (personSeen) this.personSeenAt = now;

    if (settings.robotScene || this.scene?.isTeaching) {
      const sm = this.sceneMonitor();
      if (personSeen) sm.personSeenAt = now;
      sm.offer(frame);
    }

    const distances = new Map();
    if (settings.robotDepth || settings.robotObstacles) {
      this.depth ??= new DepthEstimator(this.detector?.ep !== "wasm");
      this.depth.offer(frame);
      for (const o of allObjects) { const d = this.depth.distance(o); if (d != null) distances.set(o.id, d); }
    }

    if (settings.robotFall && this.frameNo % (personSeen ? 3 : 10) === 0) this.runFall(frame, objects, faces);

    let obs = [];
    if (settings.robotObstacles) {
      obs = allObjects.filter((o) => (OBSTACLE_COCO.has(o.cls) || (Vocab.isCustom(o.cls) && HOME_SET.includes(Vocab.nameOf(o.cls)))) &&
        o.bottom >= 0.55 && (o.left + o.right) / 2 >= 0.15 && (o.left + o.right) / 2 <= 0.85 &&
        (!distances.has(o.id) || distances.get(o.id) <= 1.5))
        .sort((a, b) => (distances.get(a.id) ?? 2 - a.bottom) - (distances.get(b.id) ?? 2 - b.bottom))
        .map((o) => [labelName(o.cls), distances.get(o.id) ?? null]);
    }
    this.obstacles = obs;

    const parts = [];
    if (settings.robotScene && this.scene?.room) parts.push(`📍 ${this.scene.room}${this.scene.roomTaught ? "" : "？"}`);
    if (obs.length) parts.push("🚧 " + obs.slice(0, 3).map(([n, d]) => (d != null ? `${n} ${d.toFixed(1)} m` : n)).join("、"));
    const text = parts.join("　") || null;
    if (text !== this.lastRobotText) { this.lastRobotText = text; this.ui.onRobot?.(text); }
    return distances;
  }

  runFall(frame, objects, faces) {
    const fd = this.part("fall", () => FallDetector.open(this.detector.ep !== "wasm"));
    if (!fd) return;
    let r;
    try { r = fd.process(frame); } catch (e) {
      console.error("姿勢辨識失敗", e);
      this.parts.fall.error = String(e.message || e);
      return;
    }
    this.st.pose += r.ms; this.st.nPose++;
    const loc = this.location(), where = loc ? `（${loc}）` : "";
    const who = (p) => {
      const b = p.box;
      const f = faces.find((f) => f.state === "KNOWN" && (f.left + f.right) / 2 >= b.left - 0.05 && (f.left + f.right) / 2 <= b.right + 0.05 &&
        (f.top + f.bottom) / 2 >= b.top - 0.05 && (f.top + f.bottom) / 2 <= b.bottom + 0.05);
      return f?.name ?? "有人";
    };
    const onFurniture = (p) => objects.some((o) => (o.cls === BED || o.cls === COUCH) &&
      p.hipX >= o.left && p.hipX <= o.right && p.hipY >= o.top && p.hipY <= o.bottom);
    if (r.fall && !onFurniture(r.fall)) this.alerts.event("fall", `🆘 ${who(r.fall)}跌倒了${where}`, 120000);
    const sec = settings.robotLyingSeconds;
    if (r.lying && r.lyingMs >= sec * 1000 && !onFurniture(r.lying)) {
      this.alerts.event("lying", `🆘 ${who(r.lying)}躺在地上超過 ${sec} 秒沒有動${where}`, 300000);
    }
  }

  robotStats(s) {
    const out = [];
    const sm = this.scene, de = this.depth;
    if (sm?.error) out.push(`場景辨識錯誤：${sm.error}`);
    else if (sm && settings.robotScene) out.push(`場景   ${Math.round(sm.lastMs)} ms（每秒，${sm.models.ep.scene === "webgpu" ? "GPU" : "CPU"}，${sm.room ?? "房間不確定"}）`);
    if (de?.error) out.push(`距離估計錯誤：${de.error}`);
    else if (de && (settings.robotDepth || settings.robotObstacles)) out.push(`距離   ${Math.round(de.lastMs)} ms（每秒，${de.ep === "webgpu" ? "GPU" : "CPU"}）`);
    if (s.nPose) out.push(`姿勢   ${(s.pose / s.nPose).toFixed(1)} ms（${s.nPose} 次）`);
    return out;
  }

  /** 關掉場景／距離時釋放背景執行緒 */
  stopRobotModels() {
    if (settings.robotScene || settings.robotDepth || settings.robotObstacles || this.scene?.isTeaching || settings.voiceShop) return;
    releaseRobotModels(); this.scene = null; this.depth = null; this.ui.onRobot?.(null); this.lastRobotText = null;
  }

  // ---- 手勢 ----
  runGesture(frame, objects, faces, allObjects, petNames) {
    // 滿意度調查開著時，手勢控制關著也跑（看 👍 👎）
    const survey = settings.voiceShop && settings.voiceShopSurvey && this.surveyOpen();
    if (!settings.gestures && !survey) return;
    const now = performance.now();
    const every = now - this.handSeenAt < 1500 ? 1 : objects.some((o) => o.cls === PERSON) ? 2 : 6;
    if (this.frameNo % every !== 0) return;
    const g = this.part("gesture", () => GestureControl.open(this.detector.ep !== "wasm"));
    if (!g) return;
    g.swapHands = settings.gestureSwapHands;
    let res;
    try { res = g.process(frame); } catch (e) {
      console.error("手勢辨識失敗", e);
      this.parts.gesture.error = String(e.message || e);
      return;
    }
    this.st.gesture += res.ms; this.st.nGesture++;
    if (res.handVisible) this.handSeenAt = now;
    if (res.current !== this.lastGestureShown) {
      this.lastGestureShown = res.current;
      if (res.current) this.ui.onGesture?.(res.current);
    }
    const family = faces.filter((f) => f.state === "KNOWN").map((f) => f.name);
    const blocked = settings.gestureFamilyOnly && !family.length;
    if (survey && !family.length && (res.triggered === "Thumb_Up" || res.triggered === "Thumb_Down")) {
      this.surveyAnswer(res.triggered === "Thumb_Up" ? 2 : 0, "比手勢");
      return;
    }
    if (!settings.gestures) return;

    if (res.pinchScale !== null) {
      if (!settings.gesturePinchZoom) return;
      if (res.pinchStarted) {
        this.pinch.allowed = !blocked;
        if (blocked) { this.ui.onGesture?.("手勢只接受登記的家人（設定可改）"); return; }
        this.pinch.zoom0 = this.camera?.currentZoom() ?? 1;
        this.pinch.shown = 0;
      }
      if (!this.pinch.allowed || Number.isNaN(res.pinchScale)) return;
      const z = this.camera?.zoomTo(this.pinch.zoom0 * Math.pow(res.pinchScale, 1.5));
      if (z !== undefined && Math.abs(z - this.pinch.shown) >= 0.1) {
        this.pinch.shown = z;
        this.ui.onGesture?.(`${PINCH_LABEL} ${z.toFixed(1)}×`);
      }
      return;
    }
    const fired = res.triggered;
    if (!fired) return;
    const name = `${handLabel(res.hand)} ${GESTURE_LABELS[fired] ?? fired}`;
    if (blocked) { this.ui.onGesture?.("手勢只接受登記的家人（設定可改）"); return; }
    const action = GestureMap.get(fired, res.hand);
    Promise.resolve(this.gestureAction(action, faces, allObjects, petNames, family[0]))
      .then((reply) => reply && this.ui.onGesture?.(`${name}：${reply}`));
  }

  /** 說話指令：和手勢的動作相同；錄影分成開始／停止 */
  async runVoiceAction(cmd, faces, objects, petNames) {
    const family = faces.filter((f) => f.state === "KNOWN").map((f) => f.name);
    const recording = !!this.camera?.isRecording?.();
    const tell = (t) => { speaker.parrot(t); return t; };
    const target = cmd.includes(":") ? cmd.slice(cmd.indexOf(":") + 1) : "";
    if (cmd.startsWith("SET_ON:") || cmd.startsWith("SET_OFF:")) {
      const t = VOICE_TOGGLES[target];
      if (!t) return null;
      const [key, label, safety] = t;
      const on = cmd.startsWith("SET_ON:");
      // 關掉保護功能：聲音分不出是誰，設定「只接受家人」時要看得到家人才行（和暫停警報一樣）
      if (!on && safety && settings.gestureFamilyOnly && !family.length) return tell(`關掉「${label}」要家人在鏡頭前說`);
      if (!!settings[key] === on) return tell(`「${label}」本來就是${on ? "開" : "關"}的`);
      this.setToggle(key, on);
      return tell(`已${on ? "打開" : "關掉"}「${label}」`);
    }
    if (cmd.startsWith("FIND:")) return tell(this.findByVoice(target));
    if (cmd.startsWith("LOCATION:")) {
      settings.location = target;
      return tell(settings.robotScene && this.scene?.room ? `好，位置設成${target}（場景辨識認得出房間時會用認到的房間）` : `好，現在位置是${target}`);
    }
    // 暫停警報很重要：和手勢一樣，設定「只接受家人」時要看得到家人才行（聲音分不出是誰）
    if (cmd === "PAUSE_ALERTS" && settings.gestureFamilyOnly && !family.length) return tell("暫停警報要家人在鏡頭前說");
    if (cmd.startsWith("QUEUE_")) {
      if (!settings.voiceShopQueue) return tell("排隊叫號沒有打開（設定 → 語音播報 → 排隊叫號）");
      const lang = this.guestLang();
      if (cmd === "QUEUE_TAKE") { const r = this.queueTake(lang); speaker.say(r, false, true, lang); return r; }
      if (cmd === "QUEUE_STATUS") { const r = this.queueStatus(lang); speaker.say(r, false, true, lang); return r; }
      if (!this.staffHere()) return tell("叫號要店員在鏡頭前說");
      return cmd === "QUEUE_AGAIN" ? this.queueAgain() : this.queueNext();
    }
    if (cmd === "RECORD_START" && recording) return tell("已經在錄影了");
    if (cmd === "RECORD_STOP" && !recording) return tell("現在沒有在錄影");
    const action = cmd === "RECORD_START" || cmd === "RECORD_STOP" ? "RECORD" : cmd;
    return this.gestureAction(action, faces, objects, petNames, family[0]);
  }

  /** 用說的改設定（和設定畫面的開關一樣的效果） */
  setToggle(key, on) {
    settings[key] = on;
    if (key === "voiceShop") this.shop.reset();
    if (key === "voicePrint") {
      this.syncVoiceprint();
      if (on && !this.caption.running) this.startVoiceOnly();
      if (!on && this.caption.voiceOnly) this.caption.stop(true);
    }
    const part = { faces: "face", pets: "pet", customItems: "custom", gestures: "gesture" }[key];
    if (!on && part) this.unload(part);
    if (key === "customItems" || key === "robotObstacles") this.customItemsChanged = true;
    if (!on && key.startsWith("robot")) this.stopRobotModels();
  }

  /** 說「幫我找○○」：先說上次在哪裡看到，再開始找（看到時提醒） */
  /** 商店模式每一幀：記熟客、等看清楚臉再歡迎、來客統計（和 Android 版 VisionEngine.shopFrame 相同） */
  shopFrame(objects, faces, frame, pets = new Set()) {
    const now = performance.now(), sh = this.shop;
    this.shopHoursTick();
    this.zoneShotTick(frame);
    if (settings.voiceShopZone) this.zoneCheck(now, objects, faces);     // 打烊後也看（當保全）
    if (settings.voiceShopLoiter) this.loiterCheck(now, objects, faces); else sh.loiter.reset();
    if (this.shopClosed()) { sh.reset(); return; }     // 打烊了：不歡迎、不算來客
    if (settings.voiceShopHeat !== false) this.heatFrame(now, objects, faces, frame);
    if (settings.voiceShopPet) this.petCheck(now, objects, pets);
    this.extrasTick(now); this.weeklyTick(); this.reserveTick();
    const regulars = settings.voiceShopRegulars !== false;
    const faceIn = (o) => faces.find((f) => { const cx = (f.left + f.right) / 2, cy = (f.top + f.bottom) / 2; return cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom; });
    if (regulars) {
      // 記下看到的客人（陌生人的臉；家人＝店員不記），同一張臉 2 秒記一次
      for (const f of faces) {
        if (!f.embedding) continue;
        if (now - (this.custSeenAt.get(f.trackId) || 0) < 2000) continue;
        this.custSeenAt.set(f.trackId, now);
        const { c, newVisit } = this.customers.see(f.embedding);
        this.custOf.set(f.trackId, c);
        if (newVisit) this.regularArrived(c);
      }
      // 剛聽到外語、畫面上只有一位客人：記住他說這個語言（下次來直接用這個語言歡迎）
      if (this.heardLangAt && now - this.heardLangAt < 5000) {
        const seen = faces.filter((f) => f.embedding);
        const c = seen.length === 1 && this.custOf.get(seen[0].trackId);
        if (c) { c.lang = this.guestLangNow; this.heardLangAt = 0; }
      } else this.heardLangAt = 0;
      if (this.custSeenAt.size > 300) { this.custSeenAt.clear(); this.custOf.clear(); }
      // 鏡頭前（10 秒內）的熟客：給 AI 看（名字、備註）
      this.regularsHere = [...new Set([...this.custOf].filter(([id, c]) => now - (this.custSeenAt.get(id) || 0) < 10000 && c.visits >= REGULAR_VISITS).map(([, c]) => c))];
      if (now - this.custSweepAt > 60000) { this.custSweepAt = now; this.customers.sweep(); }
    }
    // 等著看清楚臉再歡迎：認出是店員就不說；看到臉就看是不是熟客；最多等 1.5 秒
    const p = sh.pending;
    if (p) {
      const o = objects.find((x) => x.id === p.targetId), f = o && faceIn(o);
      if (f?.state === "KNOWN") sh.pending = null;
      else if (f?.embedding) { sh.pending = null; this.welcome(o, faces, frame, this.custOf.get(f.trackId)); }
      else if (!o || now - p.at >= 1500) { sh.pending = null; this.welcome(o, faces, frame, null); }
    }
    const before = sh.stable;
    const ev = sh.frame(now, objects, faces);
    // 客人都走了：看有沒有忘了東西（有就說「您的手機好像忘了拿喔」代替謝謝光臨）
    const leftOn = settings.voiceShopLeftBehind !== false;
    const left = leftOn && before > 0 && sh.stable === 0 ? sh.left.left(now) : [];
    if (ev) {
      if (ev.event === "WELCOME" && regulars && ev.target) {
        const f = faceIn(ev.target);
        if (f?.embedding) this.welcome(ev.target, faces, frame, this.custOf.get(f.trackId));
        else if (f?.state !== "KNOWN") sh.pending = { at: now, targetId: ev.target.id };
      } else if (!(ev.event === "THANKS" && left.length)) this.shopSay(ev.event, ev.target, faces, frame);
    }
    if (left.length) this.leftBehindAlert(left);
    if (leftOn) {
      // 拿在人身上的不算（剩下的人是店員）
      const persons = objects.filter((o) => o.cls === PERSON);
      const items = [];
      for (const o of objects) {
        const name = o.cls === PERSON ? null : labelName(o.cls);
        if (!name || !BELONGINGS.has(name)) continue;
        const x = (o.left + o.right) / 2, y = (o.top + o.bottom) / 2;
        if (!persons.some((p) => x >= p.left && x <= p.right && y >= p.top && y <= p.bottom)) items.push({ name, x, y });
      }
      sh.left.frame(now, sh.stable, items);
    }
    if (before > 0 && sh.stable === 0) this.guestLangAt = 0;   // 客人都走了（謝謝光臨說完）：換回中文
    this.noStaffTick(now, sh.stable);
    this.announceTick(now, sh.stable);
  }

  // ---- 店員打卡 ----
  get staffClock() { return (this._staffClock ??= new StaffClock()); }

  /** 認出一位家人（店員）：記上班、下班時間；今天第一次看到可以推播 */
  staffSeen(name) {
    if (settings.voiceShopGreet === false || settings.voiceShopClock === false) return;
    const now = Date.now();
    if (!this.staffClock.see(name, now)) return;
    const text = `${name} ${hm(now)} 到店`;
    this.ui.onGesture?.(`🕘 ${text}（上班打卡）`);
    if (settings.voiceShopClockPush && settings.pushEnabled && settings.pushTopic) push("🕘 上班打卡", text, "clock").catch(() => {});
  }

  // ---- 客滿提醒 ----
  /** 客人超過設定的人數：跟新來的客人說客滿（代替歡迎光臨）；回傳 true＝客滿了 */
  shopFull() {
    const cap = +settings.voiceShopCapacity || 0;
    if (cap <= 0) return false;
    const n = this.shop.count;
    if (n <= cap) return false;
    const lang = this.guestLang();
    const text = PHRASES.full(lang, !!settings.voiceShopQueue);
    speaker.say(text, false, true, lang);
    this.ui.onGesture?.(`🈵 ${text}（現在 ${n} 位，上限 ${cap} 位）`);
    const now = performance.now();
    if (now - (this.fullAt || -1e9) > 600000 && settings.pushEnabled && settings.pushTopic) push("🈵 客滿", `店裡現在有 ${n} 位客人（上限 ${cap} 位）`, "no_entry").catch(() => {});
    this.fullAt = now;
    return true;
  }

  // ---- 寵物入店提醒 ----
  /** 看到沒登記的貓狗（店裡自己養的不算）待了 1 秒 → 提醒一次；2 分鐘沒看到才重新算 */
  petCheck(now, objects, registered) {
    const pets = objects.filter((o) => (o.cls === CAT || o.cls === DOG) && !registered.has(o.id));
    if (!pets.length) return;
    if (!this.petSince || now - this.petLast > 120000) { this.petSince = now; this.petDone = false; }
    this.petLast = now;
    if (this.petDone || now - this.petSince < 1000) return;
    this.petDone = true;
    const dog = pets.some((o) => o.cls === DOG), lang = this.guestLang();
    const text = settings.voiceShopPetMode === "welcome" ? PHRASES.petWelcome(lang, dog, settings.voiceShopPetText) : PHRASES.petRule(lang, settings.voiceShopPetText);
    speaker.say(text, false, true, lang);
    this.ui.onGesture?.("🐾 " + text);
    if (settings.voiceShopPetPush && settings.pushEnabled && settings.pushTopic) push("🐾 有寵物進店", `看到一隻${dog ? "狗" : "貓"}（${hm(Date.now())}）`, "dog").catch(() => {});
  }

  // ---- 人潮熱區圖 ----
  get heatmap() { return (this._heatmap ??= new Heatmap()); }
  heatFrame(now, objects, faces, frame) {
    const dt = this.heatAt ? Math.min(1000, now - this.heatAt) : 0;
    this.heatAt = now;
    const family = faces.filter((f) => f.state === "KNOWN");
    const persons = objects.filter((o) => o.cls === PERSON);
    const pts = persons.filter((o) => !family.some((f) => {
      const cx = (f.left + f.right) / 2, cy = (f.top + f.bottom) / 2;
      return cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom;
    })).map((o) => ({ x: (o.left + o.right) / 2, y: (o.top + o.bottom) / 2 }));
    this.heatmap.add(pts, dt);
    // 背景：沒有人的時候拍（不會拍到客人），10 分鐘更新一次
    if (!persons.length && frame?.width && Date.now() - this.heatmap.bgAt > 600000) this.heatmap.saveBackground(frame, frame.width, frame.height);
  }

  // ---- 徘徊提醒 ----
  loiterCheck(now, objects, faces) {
    const family = faces.filter((f) => f.state === "KNOWN");
    const points = objects.filter((o) => o.cls === PERSON && !family.some((f) => {
      const cx = (f.left + f.right) / 2, cy = (f.top + f.bottom) / 2;
      return cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom;
    })).map((o) => ({ x: (o.left + o.right) / 2, y: (o.top + o.bottom) / 2 }));
    const stayed = this.shop.loiter.frame(now, points, (settings.voiceShopLoiterMin || 5) * 60000);
    if (stayed === null) return;
    const min = Math.max(1, Math.floor(stayed / 60000)), closed = this.shopClosed();
    const t = new Date().toLocaleTimeString("zh-TW", { hour: "2-digit", minute: "2-digit", hour12: false });
    this.ui.onGesture?.(`👀 有人在同一個地方待了 ${min} 分鐘`);
    if (!closed && settings.voiceShopLoiterSay !== false) { const lang = this.guestLang(); speaker.say(PHRASES.loiter(lang), false, true, lang); }
    if (settings.pushEnabled && settings.pushTopic) push("👀 有人徘徊", `有人在同一個地方待了 ${min} 分鐘（${t}${closed ? "，已打烊" : ""}）`, "eyes").catch(() => {});
  }

  // ---- 排隊叫號 ----
  get queue() { return (this._queue ??= new ShopQueue()); }
  queueChanged() { this.ui.onQueue?.(this.queue.called, this.queue.waiting); }
  /** 客人拿號碼；回傳要對客人說的話 */
  queueTake(lang = this.guestLang()) {
    const { n, ahead } = this.queue.take(lang);
    this.queueChanged();
    return PHRASES.queueTake(lang, n, ahead);
  }
  /** 叫下一號（店員）：叮咚＋念號碼兩次（外國客人加念他的語言）；回傳給店員看的結果 */
  queueNext() {
    const n = this.queue.next();
    if (n === null) { speaker.say("目前沒有人在等", false, true); return "目前沒有人在等"; }
    this.queueCalled(n);
    return `叫 ${n} 號（還有 ${this.queue.waiting} 位在等）`;
  }
  queueAgain() {
    const n = this.queue.called;
    if (!n) { speaker.say("還沒有叫號", false, true); return "還沒有叫號"; }
    this.queueCalled(n);
    return `再叫一次 ${n} 號`;
  }
  queueCalled(n) {
    playChime();
    speaker.say(PHRASES.queueCall("zh", n), false, true, "zh");
    const l = this.queue.langOf(n);
    if (l !== "zh") speaker.say(PHRASES.queueCall(l, n), false, true, l);
    speaker.say(PHRASES.queueCall("zh", n), false, true, "zh");
    this.queueChanged();
  }
  queueStatus(lang = this.guestLang()) { return PHRASES.queueStatus(lang, this.queue.called, this.queue.waiting); }
  /** 叫號要店員：聲紋認得出、鏡頭前（15 秒內）有登記的家人，或沒登記任何家人 */
  staffHere(who = null) { return !!who || !this.faceDb.count() || this.familyOnCamera(15000).length > 0; }

  /** 客人忘了東西：跟客人說、門口叮咚、推播給店員 */
  leftBehindAlert(items) {
    const lang = this.guestLang(), text = PHRASES.leftBehind(lang, items);
    speaker.say(text, false, true, lang);
    playChime();
    this.ui.onGesture?.("🧳 " + text);
    if (settings.pushEnabled && settings.pushTopic) {
      const t = new Date().toLocaleTimeString("zh-TW", { hour: "2-digit", minute: "2-digit", hour12: false });
      push("🧳 客人可能忘了東西", `${items.join("、")}（${t}，客人剛離開）`, "luggage").catch(() => {});
    }
  }

  /** 櫃台沒人：有客人、但一段時間沒看到店員（登記的家人）→ 叮咚、跟客人說、推播 */
  noStaffTick(now, n) {
    if (settings.voiceShopNoStaff === false || !this.faceDb.count()) return;
    if (!n) { this.waitSince = 0; this.noStaffDone = false; return; }
    if (!this.waitSince) this.waitSince = now;
    const staffAt = Math.max(0, ...this.familySeen.values());
    if (now - staffAt < 3000) { this.noStaffDone = false; return; }   // 店員在：重新算
    const from = Math.max(this.waitSince, staffAt);
    if (this.noStaffDone || now - from < (settings.voiceShopNoStaffSec || 60) * 1000 || now - (this.noStaffAt ?? -1e9) < 180000) return;
    this.noStaffDone = true; this.noStaffAt = now;
    this.lastStaffCall = Date.now();   // 客人接著說「找店員」不用再叫一次
    const lang = this.guestLang(), sec = Math.round((now - from) / 1000);
    playChime();
    speaker.say(PHRASES.staffComing(lang), false, true, lang);
    this.ui.onGesture?.(`🙋 櫃台沒人：客人等了 ${sec} 秒`);
    if (settings.pushEnabled && settings.pushTopic) {
      const t = new Date().toLocaleTimeString("zh-TW", { hour: "2-digit", minute: "2-digit", hour12: false });
      push("🙋 櫃台沒人", `有 ${n} 位客人等了 ${sec} 秒，沒看到店員（${t}${lang !== "zh" ? "，說" + LANGS[lang] : ""}）`, "raising_hand").catch(() => {});
    }
  }

  /** 定時廣播、打烊前提醒（有客人才念） */
  announceTick(now, n) {
    if (!n) { this.presentSince = 0; return; }
    if (!this.presentSince) this.presentSince = now;
    if (this.shopClosed() || speaker.busy()) return;
    if (settings.voiceShopLastCall !== false && settings.voiceShopHours) {
      const d = new Date(), minute = d.getHours() * 60 + d.getMinutes(), close = parseHm(settings.voiceShopClose || "21:00");
      const today = d.toDateString();
      if (close !== null && parseHm(settings.voiceShopOpen || "09:00") !== close && this.lastCallDay !== today) {
        const diff = (close - minute + 1440) % 1440;
        if (diff >= 1 && diff <= 10) {
          this.lastCallDay = today;
          const lang = this.guestLang(), text = PHRASES.lastCall("zh", diff);
          speaker.say(text, false, true, "zh");
          if (lang !== "zh") speaker.say(PHRASES.lastCall(lang, diff), false, true, lang);
          this.ui.onGesture?.("📢 " + text);
          return;
        }
      }
    }
    if (!settings.voiceShopAnnounce || now - this.presentSince < 20000) return;
    if (this.announceAt && now - this.announceAt < (settings.voiceShopAnnounceMin || 30) * 60000) return;
    const lines = (settings.voiceShopAnnounceText || "").split("\n").map((s) => s.trim()).filter(Boolean);
    if (!lines.length) return;
    this.announceIdx = this.announceIdx || 0;
    const text = lines[this.announceIdx++ % lines.length];
    this.announceAt = now;
    speaker.say(text, false, true);
    this.ui.onGesture?.("📢 " + text);
  }

  // ---- 外語接待：聽到客人說英日韓就換那個語言（10 分鐘沒再聽到、或客人都走了就換回中文） ----
  guestLang() {
    return settings.voiceShopForeign !== false && performance.now() - (this.guestLangAt || -1e9) < 600000 ? this.guestLangNow : "zh";
  }
  /** 字幕聽到一句：認不出是家人說的外語 → 換成那個語言 */
  heardLang(text, who) {
    const l = langOf(text);
    if (!who && l !== "zh" && settings.voiceShop && settings.voiceShopForeign !== false) {
      this.guestLangNow = l; this.guestLangAt = performance.now(); this.heardLangAt = this.guestLangAt;
    }
    return l;
  }

  // ---- 營業時間：打烊報告、打烊後變保全（和 Android 版相同） ----
  shopClosed() { return !!settings.voiceShopHours && settings.voiceShopHoursState === "closed"; }

  /** 每 20 秒看一次：營業狀態變了就切換（開店 → 接待；打烊 → 報告、保全） */
  shopHoursTick() {
    if (!settings.voiceShopHours) return;
    const now = Date.now();
    if (now - (this.hoursCheckAt || 0) < 20000) return;
    this.hoursCheckAt = now;
    const d = new Date(now), minute = d.getHours() * 60 + d.getMinutes();
    const open = isOpen(settings.voiceShopOpen, settings.voiceShopClose, minute);
    if (open === null) return;
    const state = open ? "open" : "closed", last = settings.voiceShopHoursState || "";
    if (state === last) return;
    settings.voiceShopHoursState = state;
    const first = !last;   // 剛打開營業時間：只套用狀態，不報告
    const canPush = settings.pushEnabled && settings.pushTopic;
    if (open) {
      if (settings.voiceShopGuard !== false) settings.strangerAlert = false;   // 客人都是「陌生人」，營業時間不警報
      if (!first) this.ui.onGesture?.("🏪 開店了：切換成接待模式");
    } else {
      this.customers.sweep();
      if (!first && settings.voiceShopReport !== false && canPush) {
        const o = parseHm(settings.voiceShopOpen) ?? 0;   // 營業到隔天：報告的是開店那天
        const day = minute < o ? now - 86400000 : now;
        const clockOn = settings.voiceShopClock !== false;
        const staff = clockOn && this.staffClock.dayText(day);
        // 月底最後一天：加上這個月的出勤總計
        const dd = new Date(day), lastDay = new Date(dd.getFullYear(), dd.getMonth() + 1, 0).getDate() === dd.getDate();
        const month = clockOn && lastDay ? "\n" + this.staffClock.monthText(dayKeyOf(day).slice(0, 7)) : "";
        push("📊 今日來客報告", this.customers.report(day) + (staff ? "\n店員出勤：" + staff : "") + month, "bar_chart").catch(() => {});
      }
      if (settings.voiceShopGuard !== false) {
        settings.strangerAlert = true;
        if (!first) {
          this.ui.onGesture?.("🔒 已打烊：切換成保全模式（陌生人出現會警報）");
          if (canPush) push("🔒 已打烊", "已切換成保全模式：陌生人出現會通知", "lock").catch(() => {});
        }
      }
    }
  }

  /** 叫店員：門口叮咚＋推播；30 秒內只叫一次。回傳要對客人說的話 */
  callStaff(lang = this.guestLang()) {
    const now = Date.now();
    if (now - (this.lastStaffCall || 0) < 30000) return PHRASES.staffCalled(lang, true);
    this.lastStaffCall = now;
    playChime();
    if (settings.pushEnabled && settings.pushTopic) {
      const t = new Date().toLocaleTimeString("zh-TW", { hour: "2-digit", minute: "2-digit", hour12: false });
      push("🙋 客人找店員", `門口客人需要幫忙（${t}${lang !== "zh" ? "，說" + LANGS[lang] : ""}）`, "raising_hand").catch(() => {});
    }
    return PHRASES.staffCalled(lang, false);
  }

  /** 商店模式給助理的說明、店家資料、今天來客（沒開商店模式就空字串） */
  shopContext() {
    if (!settings.voiceShop) return "";
    let s = "【商店模式】這台裝置現在放在店門口當接待，" + (this.shopClosed() ? "現在已經打烊。" : "現在營業中。") +
      "客人可能直接問問題、不會叫你的名字：客人問店家的事（營業時間、價格、商品、怎麼走、廁所、Wi-Fi…）也要回，用「您」、有禮貌；" +
      "照下面的店家資料回答，資料裡沒有的就說不確定、請客人問店員，不要編。客人要找店員、要結帳、需要幫忙 → action 給 CALL_STAFF。" +
      "外國客人用英語、日語、韓語問，就用同樣的語言回答（店家資料是中文也要翻成客人的語言）。\n" +
      this.customers.summary() + "\n";
    const here = settings.voiceShopRegulars !== false ? (this.regularsHere || []).slice(0, 5) : [];
    if (here.length) s += "鏡頭前的熟客（可以親切地稱呼、參考備註，但不要把備註直接念出來）：" +
      here.map((c) => `${labelOf(c)}（第 ${c.visits} 次來${c.note ? "，備註：" + c.note : ""}）`).join("；") + "\n";
    if (settings.voiceShopQueue) s += "排隊叫號：客人要排隊、候位、取號 → action 給 QUEUE_TAKE；店員說叫下一號 → QUEUE_NEXT；再叫一次 → QUEUE_AGAIN；問排到哪裡 → QUEUE_STATUS。" +
      `現在叫到 ${this.queue.called} 號，還有 ${this.queue.waiting} 位在等。\n`;
    if (settings.voiceShopReserve !== false) { const r = this.reservations.contextText(); if (r) s += r + "\n"; }
    const hol = this.holiday();
    if (hol) s += `今天是節日：${hol.zh}，可以順便祝福客人。\n`;
    const info = (settings.voiceShopInfo || "").trim();
    if (info) s += "店家資料：\n" + info;
    return s.trim();
  }

  /** 熟客這次來店第一次看到：門口「叮咚」、推播給店員（每次來店一次） */
  regularArrived(c) {
    // 訂位、生日、集點：等歡迎光臨說完再說（最多等 3 秒）
    this.extraRes = settings.voiceShopReserve !== false && c.name ? this.reservations.match(c.name) : null;
    if (this.extraRes || (settings.voiceShopBirthday !== false && c.birthday) || settings.voiceShopStamp) { this.extraC = c; this.extraAt = performance.now(); }
    if (c.visits < (settings.voiceShopNotifyVisits || 3) && !c.name && !c.note) return;
    if (c.visits < REGULAR_VISITS) return;
    if (settings.voiceShopChime !== false) playChime();
    const named = settings.voiceShopNotifyName !== false;
    const text = regularText(c, named ? labelOf(c) : `客人 #${c.id}`) + (named && c.note ? "。備註：" + c.note : "");
    this.ui.onGesture?.("⭐ " + text);
    if (settings.voiceShopNotify !== false && settings.pushEnabled && settings.pushTopic)
      push("⭐ 熟客到店", text, "star").catch((e) => console.warn("推播失敗", e));
  }

  /** 歡迎一位客人：熟客說「歡迎再次光臨」（有取名字就叫名字），好久沒來加「好久不見」 */
  async welcome(target, faces, frame, c) {
    if (this.shopFull()) return;   // 客滿：說客滿代替歡迎光臨
    const back = !!c && c.visits >= 2;
    // 熟客上次說外語：這次直接用那個語言歡迎
    const lang = settings.voiceShopForeign !== false ? c?.lang || "zh" : "zh";
    let g = null;
    if (!(back && c.name) && settings.voiceShopGender !== false && target) {
      g = c?.gender || await this.genderOf(target, faces, frame);
      if (c && g) c.gender = g;
    }
    const long = back && c.prevSeen > 0 && Date.now() - c.prevSeen > 14 * 24 * 3600000;
    const text = this.withHoliday(lang, PHRASES.welcome(lang, g, back, long, c?.name || ""));
    speaker.say(text, false, true, lang);
    if (lang === "zh" && settings.voiceShopWelcomeEn) speaker.say("Welcome!", false, true, "en");
    this.ui.onGesture?.("🛎️ " + text + (back ? `（${labelOf(c)}，第 ${c.visits} 次來）` : ""));
    if (c && this.extraC === c) this.visitExtras(c);
  }

  // ---- 熟客生日問候、來店集點（和 Android 版相同） ----
  extrasTick(now) { if (this.extraC && now - this.extraAt > 3000) this.visitExtras(this.extraC); }

  /** 這位客人這次來店：生日祝福、集點（每次來店一次） */
  visitExtras(c) {
    this.extraC = null;
    const lang = settings.voiceShopForeign !== false ? c.lang || this.guestLang() : "zh";
    const canPush = settings.pushEnabled && settings.pushTopic;
    const who = settings.voiceShopNotifyName !== false ? labelOf(c) : `客人 #${c.id}`;
    if (this.extraRes) { const r = this.extraRes; this.extraRes = null; this.reserveArrived(r, lang, "認出熟客"); }
    if (settings.voiceShopBirthday !== false && this.customers.birthdayDue(c)) {
      const text = PHRASES.birthday(lang, c.name || "");
      speaker.say(text, false, true, lang);
      this.ui.onGesture?.("🎂 " + text);
      const md = c.birthday.split("-").map(Number).join("/");
      if (canPush) push("🎂 壽星到店", `${who} 生日（${md}）到店，可以準備小驚喜`, "birthday").catch(() => {});
    }
    if (settings.voiceShopStamp) {
      const goal = Math.max(2, +settings.voiceShopStampGoal || 10), st = stampsOf(c);
      if (st >= goal) {
        const text = PHRASES.stampFull(lang, goal, settings.voiceShopStampReward);
        speaker.say(text, false, true, lang);
        this.customers.redeem(c);
        this.ui.onGesture?.(`🎁 ${text}（${labelOf(c)}）`);
        if (settings.voiceShopChime !== false) playChime();
        if (canPush) push("🎁 集點兌換", `${who} 集滿 ${goal} 點，請送上${settings.voiceShopStampReward?.trim() || "集點好禮"}`, "gift").catch(() => {});
      } else {
        if (st === goal - 1) speaker.say(PHRASES.stampAlmost(lang), false, true, lang);
        this.ui.onGesture?.(`🎟️ ${labelOf(c)} 集點 ${st}／${goal}`);
      }
    }
  }

  // ---- 訂位接待（和 Android 版相同） ----
  get reservations() { return this._res || (this._res = new Reservations()); }

  /** 訂位的客人到了：歡迎、叮咚、推播帶位 */
  reserveArrived(r, lang, via) {
    this.reservations.setArrived(r.id, true);
    const text = PHRASES.reserveWelcome(lang, r.name, r.time, r.size);
    speaker.say(text, false, true, lang);
    playChime();
    this.ui.onGesture?.("📅 " + text);
    if (settings.pushEnabled && settings.pushTopic) push("📅 訂位客人到了", `${resLabel(r)}，請帶位（${via}）`, "calendar").catch(() => {});
  }

  /** 客人說「我有訂位」：名字對得上就帶位，對不上請店員確認 */
  reserveHeard(t, lang) {
    const r = this.reservations.matchText(t) || this.reservations.onlyOne();
    if (r) { this.reserveArrived(r, lang, "客人說的"); return; }
    const text = PHRASES.reserveUnknown(lang);
    speaker.say(text, false, true, lang);
    playChime();
    this.ui.onGesture?.("📅 " + text);
    if (settings.pushEnabled && settings.pushTopic) push("📅 客人說有訂位", `門口客人說：「${t.slice(0, 40)}」，請去確認`, "calendar").catch(() => {});
  }

  /** 每 30 秒：過了 15 分鐘還沒到的訂位，推播提醒一次 */
  reserveTick() {
    const now = Date.now();
    if (now - (this.reserveAt || 0) < 30000) return;
    this.reserveAt = now;
    if (settings.voiceShopReserve === false) return;
    for (const r of this.reservations.dueNoShows(now)) {
      this.ui.onGesture?.(`📅 ${resLabel(r)} 還沒到`);
      if (settings.pushEnabled && settings.pushTopic) push("📅 訂位還沒到", `${resLabel(r)}，已經過了 15 分鐘`, "hourglass").catch(() => {});
    }
  }

  // ---- 節日問候 ----
  holiday() { return settings.voiceShopHoliday !== false ? holidayOf(Date.now(), settings.voiceShopHolidayDate, settings.voiceShopHolidayText) : null; }

  /** 歡迎前面加節日問候（「新年快樂，恭喜發財，早安，歡迎光臨」） */
  withHoliday(lang, text) {
    const h = this.holiday();
    return !h ? text : lang === "zh" ? `${h.zh}，${text}` : `${helloOf(h, lang)} ${text}`;
  }

  // ---- 邀請留評論 ----
  /** 邀請留評論的話（沒開是 null）；有評論網址就在畫面上顯示 QR Code */
  reviewInvite(lang) {
    if (!settings.voiceShopReview) return null;
    this.reviewAt = performance.now();
    const qr = !!(settings.voiceShopReviewUrl || "").trim();
    if (qr) this.ui.onReview?.(true);
    this.ui.onGesture?.("⭐ 邀請留評論");
    return PHRASES.reviewAsk(lang, qr);
  }

  // ---- 櫃台禁區提醒 ----
  /** 設定禁區要用的畫面：下一幀縮小，交給畫面（zoneShotWanted 是 callback） */
  zoneShotTick(frame) {
    const cb = this.zoneShotWanted;
    if (!cb || !frame?.width) return;
    this.zoneShotWanted = null;
    try {
      const s = 640 / Math.max(frame.width, frame.height), c = document.createElement("canvas");
      c.width = Math.round(frame.width * s); c.height = Math.round(frame.height * s);
      c.getContext("2d").drawImage(frame, 0, 0, c.width, c.height);
      cb(c);
    } catch (e) { console.warn("禁區畫面失敗", e); }
  }

  /** 不是店員的人（身體中心）在禁區格子裡待了 2 秒 → 提醒；人還在的話每分鐘再提醒 */
  zoneCheck(now, objects, faces) {
    const cells = settings.voiceShopZoneCells || "";
    if (cells.length !== ZONE_COLS * ZONE_ROWS || !cells.includes("1")) return;
    const faceIn = (o) => faces.find((f) => { const cx = (f.left + f.right) / 2, cy = (f.top + f.bottom) / 2; return cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom; });
    const inside = objects.some((o) => {
      if (o.cls !== PERSON || faceIn(o)?.state === "KNOWN") return false;
      const cx = Math.min(0.999, Math.max(0, (o.left + o.right) / 2)), cy = Math.min(0.999, Math.max(0, (o.top + o.bottom) / 2));
      return cells[Math.floor(cy * ZONE_ROWS) * ZONE_COLS + Math.floor(cx * ZONE_COLS)] === "1";
    });
    if (!inside) return;
    const z = this.zone || (this.zone = { since: 0, last: 0, at: 0, done: false });
    if (!z.since || now - z.last > 5000) { z.since = now; z.done = false; }
    z.last = now;
    if (z.done && now - z.at > 60000) z.done = false;
    if (z.done || now - z.since < 2000) return;
    z.done = true; z.at = now;
    const closed = this.shopClosed(), t = hm(Date.now());
    if (!closed && settings.voiceShopZoneSay !== false) { const lang = this.guestLang(); speaker.say(PHRASES.zoneWarn(lang), false, true, lang); }
    playChime();
    this.ui.onGesture?.(closed ? "🚨 打烊後有人進入員工區" : "🚫 有人進入員工區");
    if (settings.pushEnabled && settings.pushTopic) {
      if (closed) push("🚨 打烊後有人進入員工區", `${t} 有人進入設定的員工區，請確認`, "rotating_light").catch(() => {});
      else push("🚫 有人進入員工區", `${t} 不是店員的人進入員工區`, "no_entry_sign").catch(() => {});
    }
  }

  // ---- 滿意度調查 ----
  surveyOpen() { return performance.now() < (this.surveyUntil || 0); }

  /** 客人回答了（score：2 滿意、1 普通、0 不滿意；via：說的、比手勢、點螢幕）。一次只收一個回答 */
  surveyAnswer(score, via) {
    if (!settings.voiceShopSurvey) return false;
    if (!this.surveyOpen() && via !== "點螢幕") return false;
    this.surveyUntil = 0;
    this.ui.onSurvey?.(false);
    this.customers.survey(score);
    const lang = this.guestLang();
    speaker.say(PHRASES.surveyReply(lang, score), false, true, lang);
    if (score === 2) { const r = this.reviewInvite(lang); if (r) speaker.say(r, false, true, lang); }
    this.ui.onGesture?.(`${["😞 不滿意", "😐 普通", "😊 滿意"][score]}（${via}）`);
    if (score === 0) {
      playChime();
      if (settings.voiceShopSurveyPush !== false && settings.pushEnabled && settings.pushTopic)
        push("😞 客人不滿意", `剛離開的客人說不滿意（${hm(Date.now())}，${via}），可以去了解一下`, "disappointed").catch(() => {});
    }
    return true;
  }

  // ---- 每週營業報告 ----
  /** 上週星期一（當天這個時間） */
  lastWeekStart(now = Date.now()) { const back = (new Date(now).getDay() + 6) % 7; return now - (back + 7) * 86400000; }

  /** 週報全文（來客＋店員出勤） */
  weekText(startMs) {
    const staff = settings.voiceShopClock !== false ? this.staffClock.rangeText(dayKeyOf(startMs), dayKeyOf(startMs + 6 * 86400000)) : null;
    return this.customers.weekReport(startMs) + (staff ? "\n" + staff : "");
  }

  /** 每分鐘看一次：星期一 8 點以後，推播上週報告（每週一次） */
  weeklyTick() {
    const now = Date.now();
    if (now - (this.weeklyAt || 0) < 60000) return;
    this.weeklyAt = now;
    if (settings.voiceShopWeekly === false || !settings.pushEnabled || !settings.pushTopic) return;
    const d = new Date(now), back = (d.getDay() + 6) % 7;
    const monday = dayKeyOf(now - back * 86400000);
    if (settings.voiceShopWeeklyLast === monday) return;
    if (back === 0 && d.getHours() < 8) return;
    settings.voiceShopWeeklyLast = monday;
    const last = this.lastWeekStart(now);
    if (!this.customers.week(last).some(([, x]) => x.hours.some((n) => n > 0))) return;   // 上週沒資料（剛開始用）
    push("📈 上週營業報告", this.weekText(last), "chart_with_upwards_trend").catch(() => {});
  }

  /** 商店模式要說的話：時段問候＋先生／小姐（先生／小姐在背景執行緒算，算完才說） */
  async shopSay(event, target, faces, frame) {
    const lang = this.guestLang();
    let text;
    if (event === "WELCOME") return this.welcome(target, faces, frame, null);
    else if (event === "WELCOME_MANY") { if (this.shopFull()) return; text = this.withHoliday(lang, PHRASES.welcomeMany(lang)); }
    else if (event === "THANKS") {
      if (settings.voiceShopSurvey) { this.surveyUntil = performance.now() + 30000; this.ui.onSurvey?.(true); text = PHRASES.surveyAsk(lang); }
      else {
        // 節日祝福；沒開滿意度調查時，30 分鐘最多邀請一次留評論
        const h = this.holiday();
        text = PHRASES.thanks(lang) + (h ? (lang === "zh" ? "，" + h.wish : " " + helloOf(h, lang)) : "");
        if (settings.voiceShopReview && performance.now() - (this.reviewAt ?? -1e9) > 30 * 60000) {
          const r = this.reviewInvite(lang); if (r) text += (lang === "zh" ? "。" : " ") + r;
        }
      }
    }
    else if (event === "CARE") { if (settings.voiceShopCare === false) return; text = PHRASES.care(lang); }
    if (!text) return;
    speaker.say(text, false, true, lang);
    if (lang === "zh" && event === "WELCOME_MANY" && settings.voiceShopWelcomeEn) speaker.say("Welcome, everyone!", false, true, "en");
    this.ui.onGesture?.("🛎️ " + text);
  }

  /** 用場景辨識的 MobileCLIP 看客人的臉（看不到臉就看上半身），不確定回傳 null（只說「您好」） */
  async genderOf(o, faces, frame) {
    try {
      const W = frame.videoWidth || frame.width, H = frame.videoHeight || frame.height;
      const f = faces.find((f) => { const cx = (f.left + f.right) / 2, cy = (f.top + f.bottom) / 2; return cx >= o.left && cx <= o.right && cy >= o.top && cy <= o.bottom; });
      let l, t, r, b;
      if (f) {
        const cx = (f.left + f.right) / 2, cy = (f.top + f.bottom) / 2, hw = (f.right - f.left) * 0.8, hh = (f.bottom - f.top) * 0.8;
        [l, t, r, b] = [cx - hw, cy - hh, cx + hw, cy + hh];
      } else [l, t, r, b] = [o.left, o.top, o.right, o.top + (o.bottom - o.top) * 0.45];
      const cx = (l + r) / 2 * W, cy = (t + b) / 2 * H, side = Math.max((r - l) * W, (b - t) * H, 8);
      const ctx = (this.genderCtx ??= canvas2d(256, 256));
      ctx.fillStyle = "#000"; ctx.fillRect(0, 0, 256, 256);
      ctx.drawImage(frame, cx - side / 2, cy - side / 2, side, side, 0, 0, 256, 256);
      const data = toNCHW(ctx, 256);
      await SceneVocab.load();
      const res = await robotModels(this.detector?.ep !== "wasm").call("embed", data);
      const e = res.out, n = Math.hypot(...e) || 1;
      return SceneVocab.gender(Array.from(e, (x) => x / n));
    } catch (e) { console.error("分辨先生小姐失敗", e); return null; }
  }

  /** 現在（最近 10 秒）鏡頭前認出的登記家人 */
  familyOnCamera(withinMs = 10000) {
    const now = performance.now();
    return [...this.familySeen].filter(([, t]) => now - t < withinMs).map(([n]) => n).sort();
  }

  /** 這句是誰說的：背景執行緒聽聲音認的；家人「單獨」在鏡頭前（2 秒內）就學他的聲音 */
  voiceOf(voice, emb) {
    if (!settings.voicePrint) return null;
    let who = voice || null;
    if (emb) {
      const cam = this.familyOnCamera(2000);
      if (cam.length === 1 && (!who || who === cam[0]) && voicePrints.learn(cam[0], emb)) { who = cam[0]; this.syncVoiceprint(); }
    }
    return who;
  }

  /** 沒開字幕（或 iPhone 不能開字幕）時：只認是誰在說話 */
  voiceOnlyOn() { return caps.voiceprint && !!settings.voicePrint && !captionsOn(); }
  async startVoiceOnly() {
    if (!this.sound.running || !this.voiceOnlyOn()) return false;
    const ok = await this.caption.start(true);
    if (!ok) this.ui.onToast?.("聲紋無法啟動：" + this.caption.error);
    return ok;
  }

  /** 把聲紋開關和家人的聲紋交給字幕的背景執行緒 */
  syncVoiceprint() { this.caption.setVoiceprint(!!settings.voicePrint, voicePrints.all()); }

  findByVoice(name) {
    const list = [...FINDABLE];
    if (settings.customItems) for (const i of Vocab.selected()) list.unshift(Vocab.BASE + i);
    const k = name.trim().replace(/^我的/, "").replace(/在哪裡?$/, "");
    const cls = list.find((c) => labelName(c) === k) ?? list.find((c) => labelName(c).includes(k) || k.includes(labelName(c)));
    if (cls === undefined) return `我還不會認「${k}」，可以在名單的自訂物品裡加`;
    this.searchCls = cls;
    this.ui.onSearch?.(cls);
    const seen = this.memory.all().find((s) => s.cls === cls);
    const last = seen ? `，上次是${ago(seen.time)}${seen.location ? "在" + seen.location : ""}看到的` : "";
    return `好，開始找${labelName(cls)}${last}。看到時會告訴你`;
  }

  async gestureAction(action, faces, objects, petNames, person) {
    const say = (t, spoken = t) => { speaker.say(spoken); return t; };
    switch (action) {
      case "NONE": return null;
      case "DESCRIBE": return say(this.describe(faces, objects, petNames));
      case "PAUSE_ALERTS":
        if (this.alerts.paused) { this.alerts.pausedUntil = 0; return say("警報恢復"); }
        this.alerts.pausedUntil = performance.now() + PAUSE_MS;
        return say("警報暫停十分鐘（再比一次恢復）", "警報暫停十分鐘");
      case "PHOTO": return say(await this.camera.photo("photo"), "拍照");
      case "STOP": speaker.stop(); this.searchCls = null; this.ui.onSearch?.(null); return "停止語音、取消找東西";
      case "RECENT": {
        const list = this.memory.all().slice(0, 3);
        return say(list.length ? list.map((s) => `${labelName(s.cls)}${ago(s.time)}${s.location ? "在" + s.location : ""}看到`).join("；") : "還沒有找東西的紀錄");
      }
      case "RECORD": return say(this.camera.toggleRecord());
      case "ZOOM_STEP": return say(this.camera.zoomStep());
      case "ZOOM_IN": return say(this.camera.zoomBy(1));
      case "ZOOM_OUT": return say(this.camera.zoomBy(-1));
      case "ZOOM_RESET": this.camera.zoomTo(1); return say("回到 1 倍");
      case "FLIP": return say(await this.camera.flip());
      case "BRIGHTER": return say(await this.camera.exposure(1));
      case "DARKER": return say(await this.camera.exposure(-1));
      case "EXPOSURE_RESET": return say(await this.camera.exposure(0));
      case "TIME": { const d = new Date(); return say(`現在 ${d.getHours()} 點 ${d.getMinutes()} 分`); }
      case "BATTERY": {
        if (!caps.battery) return say("這個瀏覽器無法讀取電量");
        const b = await navigator.getBattery();
        return say(`電量百分之 ${Math.round(b.level * 100)}${b.charging ? "，充電中" : ""}`);
      }
      case "CALL_STAFF": return say(this.callStaff());
      case "QUEUE_NEXT": return this.queueNext();
      case "CALL_FAMILY": {
        const msg = `🤙 ${person || "有人"}比了打電話的手勢，可能需要幫忙`;
        this.ui.onAlert?.(msg);
        if (settings.pushEnabled) { push("VisionApp 警報", msg).catch(() => {}); return say("已通知家人"); }
        return say("推播沒開，只有這支手機顯示", "已發出通知");
      }
      case "VOICE_TOGGLE":
        if (settings.voice) { speaker.say("語音播報關閉"); settings.voice = false; return "語音播報關閉"; }
        settings.voice = true;
        return say("語音播報開啟");
      default: return null;
    }
  }

  describe(faces, objects, petNames) {
    // 重要的先念：危險物品 → 人（家人名字、陌生人、其他人）→ 寵物 → 其他東西（大的先，最多 5 種）；再說在哪個房間
    const isDanger = (c) => c === KNIFE || c === SCISSORS;
    const danger = [...new Set(objects.filter((o) => isDanger(o.cls)).map((o) => labelName(o.cls)))];
    const family = [...new Set(faces.filter((f) => f.state === "KNOWN").map((f) => f.name))];
    const parts = [...family];
    const strangers = faces.filter((f) => f.state === "STRANGER").length;
    if (strangers) parts.push(`${strangers}位陌生人`);
    const others = objects.filter((o) => o.cls === PERSON).length - family.length - strangers;
    if (others > 0) parts.push(parts.length ? `還有${others}個人` : `${others}個人`);
    parts.push(...new Set([...petNames.values()].map((s) => s.replace(/ \d+%$/, ""))));
    const counts = new Map();
    const area = (o) => (o.right - o.left) * (o.bottom - o.top);
    for (const o of [...objects].sort((a, b) => area(b) - area(a))) {
      if (o.cls === PERSON || petNames.has(o.id) || isDanger(o.cls)) continue;
      const n = labelName(o.cls);
      counts.set(n, (counts.get(n) || 0) + 1);
    }
    for (const [n, c] of [...counts].slice(0, 5)) parts.push(c > 1 ? `${c}個${n}` : n);
    if (counts.size > 5) parts[parts.length - 1] += "等";
    const loc = this.location();
    const room = loc ? `在${loc}，` : "";
    const warn = danger.length ? `注意，畫面上有${danger.join("和")}。` : "";
    return warn + (parts.length ? room + "我看到：" + parts.join("、") : warn ? "" : room + "畫面上沒有看到東西");
  }
}

export const PART_NAMES = { face: "人臉模型", pet: "寵物模型", custom: "自訂物品模型", gesture: "手勢模型", fall: "姿勢模型（跌倒）" };
export const FEATURE_NAMES = { customItems: "自訂物品", gestures: "手勢控制", faces: "人臉辨識", pets: "寵物辨識" };
export { BACKENDS };

/** 「王先生 到店（第 5 次來，上次 12/3，平均待 15 分鐘）」（和 Android 版相同） */
export function regularText(c, who) {
  const parts = [`第 ${c.visits} 次來`];
  if (c.prevSeen > 0) { const d = new Date(c.prevSeen); parts.push(`上次 ${d.getMonth() + 1}/${d.getDate()}`); }
  const done = c.visits - 1;   // 這次還沒結束，平均用之前幾次
  if (done > 0 && c.totalMs > 0) parts.push(`平均待 ${Math.max(1, Math.floor(c.totalMs / done / 60000))} 分鐘`);
  return `${who} 到店（${parts.join("，")}）`;
}
