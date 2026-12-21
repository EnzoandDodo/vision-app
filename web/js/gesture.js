// 手勢：MediaPipe Gesture Recognizer（內建 7 種）＋ 用 21 個關節點自己判斷的手勢
// （規則和 Android 版 GestureControl.kt 相同）
import { mediapipeFileset, GestureRecognizer } from "./pet.js";
import { fetchModel } from "./runtime.js";

const MIN_SCORE = 0.6, HOLD_MS = 400, COOLDOWN_MS = 1500, PINCH_ENTER_MS = 400, PINCH_EXIT_MS = 400;
const SWIPE_WINDOW_MS = 600, SWIPE_DIST = 0.28, SWIPE_COOLDOWN_MS = 1000, STILL = 0.04, WIDTH = 320;
const BUILT_IN = new Set(["Thumb_Up", "Open_Palm", "Victory", "Closed_Fist", "Pointing_Up", "Thumb_Down", "ILoveYou"]);

export const GESTURE_LABELS = {
  Thumb_Up: "👍 讚", Open_Palm: "✋ 手掌", Victory: "✌️ 勝利", Closed_Fist: "✊ 握拳",
  Pointing_Up: "☝️ 食指朝上", Thumb_Down: "👎 倒讚", ILoveYou: "🤟 我愛你", OK: "👌 OK",
  Call: "🤙 打電話", Rock: "🤘 搖滾", Three: "3️⃣ 三根手指", Four: "4️⃣ 四根手指",
  SwipeLeft: "👈 往左揮", SwipeRight: "👉 往右揮", SwipeUp: "👆 往上揮", SwipeDown: "👇 往下揮",
};
export const PINCH_LABEL = "🤏 捏合縮放";
export const handLabel = (h) => (h === "L" ? "左手" : "右手");

export const ACTIONS = {
  NONE: "不做事",
  DESCRIBE: "唸出畫面上看到什麼",
  PAUSE_ALERTS: "暫停警報 10 分鐘／恢復",
  PHOTO: "拍照",
  STOP: "停止語音、取消找東西",
  RECENT: "唸出最近看到的 3 樣東西",
  RECORD: "開始／停止錄影",
  ZOOM_STEP: "縮放 1×→2×→4×→1×",
  ZOOM_IN: "放大一段",
  ZOOM_OUT: "縮小一段",
  ZOOM_RESET: "縮放回到 1×",
  BRIGHTER: "調亮一點（曝光 +1）",
  DARKER: "調暗一點（曝光 −1）",
  EXPOSURE_RESET: "亮度回到自動（曝光 0）",
  FLIP: "切換前後鏡頭",
  TIME: "唸出現在時間",
  BATTERY: "唸出電量",
  CALL_FAMILY: "通知家人過來（推播只送文字）",
  VOICE_TOGGLE: "開／關語音播報",
  QUEUE_NEXT: "叫下一號（商店排隊叫號）",
};

export function defaultAction(gesture, hand) {
  if (hand === "L") {
    if (gesture === "Thumb_Up") return "TIME";
    if (gesture === "Victory") return "RECORD";
  }
  return {
    Thumb_Up: "DESCRIBE", Open_Palm: "PAUSE_ALERTS", Victory: "PHOTO", Closed_Fist: "STOP",
    Pointing_Up: "RECENT", Thumb_Down: "ZOOM_STEP", ILoveYou: "RECORD", OK: "ZOOM_RESET",
    Call: "CALL_FAMILY", Rock: "VOICE_TOGGLE", Three: "TIME", Four: "BATTERY",
    SwipeLeft: "FLIP", SwipeRight: "FLIP", SwipeUp: "ZOOM_IN", SwipeDown: "ZOOM_OUT",
  }[gesture] ?? "NONE";
}

export const GestureMap = {
  load() { try { return JSON.parse(localStorage.getItem("gesture_map")) || {}; } catch { return {}; } },
  get(gesture, hand) {
    const a = this.load()[`${hand}:${gesture}`];
    return a && ACTIONS[a] ? a : defaultAction(gesture, hand);
  },
  set(gesture, hand, action) {
    const m = this.load();
    m[`${hand}:${gesture}`] = action;
    localStorage.setItem("gesture_map", JSON.stringify(m));
  },
  reset() { localStorage.removeItem("gesture_map"); },
};

// ---- 關節點判斷 ----
// 0 手腕；拇指 1-4；食指 5-8；中指 9-12；無名指 13-16；小指 17-20
const dist = (px, py, a, b) => Math.hypot(px[a] - px[b], py[a] - py[b]);
const handSize = (px, py) => Math.max(dist(px, py, 0, 9), 1e-4);

/** 1 伸直、0 彎起、-1 看不清楚 */
function finger(px, py, tip, pip) {
  const t = dist(px, py, tip, 0), p = dist(px, py, pip, 0);
  return t > p * 1.15 ? 1 : t < p ? 0 : -1;
}

function thumb(px, py, hs) {
  const away = dist(px, py, 4, 5) / hs;
  const outward = dist(px, py, 4, 17) > dist(px, py, 3, 17) * 1.05;
  if (outward && away > 0.5) return 1;
  if (!outward || away < 0.35) return 0;
  return -1;
}

export function classify(px, py) {
  const hs = handSize(px, py);
  const th = thumb(px, py, hs);
  const ix = finger(px, py, 8, 6), md = finger(px, py, 12, 10), rg = finger(px, py, 16, 14), pk = finger(px, py, 20, 18);
  const touch = dist(px, py, 4, 8) / hs < 0.3;
  const threeFolded = md === 0 && rg === 0 && pk === 0;
  if (touch && md === 1 && rg === 1 && pk === 1) return "OK";
  if (threeFolded && ix !== 0 && ((ix === 1 && th === 1) || touch)) return "Pinch";
  if (th === 1 && pk === 1 && ix === 0 && md === 0 && rg === 0) return "Call";
  if (th === 0 && ix === 1 && pk === 1 && md === 0 && rg === 0) return "Rock";
  if (th !== -1 && ix !== -1 && md !== -1 && rg !== -1 && pk !== -1) {
    const n = th + ix + md + rg + pk;
    if (n === 4 && th === 0) return "Four";
    if (n === 3 && pk === 0 && ix === 1 && md === 1) return "Three";
  }
  return null;
}

export class GestureControl {
  constructor(recognizer) {
    this.recognizer = recognizer;
    this.swapHands = false;
    this.canvas = document.createElement("canvas");
    this.ctx = this.canvas.getContext("2d");
    this.lastTs = 0;
    this.candidate = null; this.candidateSince = 0; this.lastFired = null; this.lastFiredAt = 0;
    this.trail = []; this.lastSwipeAt = 0; this.prevX = NaN; this.prevY = NaN;
    this.pinchSince = 0; this.pinchActive = false; this.pinchD0 = 0; this.pinchLostSince = 0;
  }

  static async open(useGpu) {
    const fs = await mediapipeFileset();
    const buf = await fetchModel("gesture_recognizer.task");
    const mk = (delegate) => GestureRecognizer.createFromOptions(fs, {
      baseOptions: { modelAssetBuffer: buf, delegate },
      runningMode: "VIDEO", numHands: 2,
      minHandDetectionConfidence: 0.5, minHandPresenceConfidence: 0.5, minTrackingConfidence: 0.5,
    });
    let r;
    try { r = await mk(useGpu ? "GPU" : "CPU"); } catch (e) {
      if (!useGpu) throw e;
      console.warn("手勢 GPU 無法使用，改用 CPU", e);
      r = await mk("CPU");
    }
    return new GestureControl(r);
  }

  /** 回傳 {triggered, hand, current, pinchScale, pinchStarted, handVisible, ms} */
  process(frame) {
    const t0 = performance.now();
    const h = Math.round(frame.height * WIDTH / frame.width);
    if (this.canvas.width !== WIDTH || this.canvas.height !== h) { this.canvas.width = WIDTH; this.canvas.height = h; }
    this.ctx.drawImage(frame, 0, 0, WIDTH, h);
    let ts = performance.now();
    if (ts <= this.lastTs) ts = this.lastTs + 1;
    this.lastTs = ts;
    const r = this.recognizer.recognizeForVideo(this.canvas, ts);
    const now = performance.now();
    const ms = () => performance.now() - t0;
    const aspect = h / WIDTH;

    let best = -1, bestArea = 0;
    r.landmarks.forEach((lm, i) => {
      const xs = lm.map((p) => p.x), ys = lm.map((p) => p.y * aspect);
      const area = (Math.max(...xs) - Math.min(...xs)) * (Math.max(...ys) - Math.min(...ys));
      if (area > bestArea) { bestArea = area; best = i; }
    });
    if (best < 0) { this.resetHand(); return { triggered: null, hand: "R", current: null, pinchScale: null, pinchStarted: false, handVisible: false, ms: ms() }; }

    const lm = r.landmarks[best];
    const mpHand = (r.handedness ?? r.handednesses)?.[best]?.[0]?.categoryName;
    const hand = ((mpHand === "Left") !== this.swapHands) ? "R" : "L";
    const px = lm.map((p) => p.x), py = lm.map((p) => p.y * aspect);
    const g = r.gestures?.[best]?.[0];
    const builtIn = g && BUILT_IN.has(g.categoryName) && g.score >= MIN_SCORE ? g.categoryName : null;
    const shape = classify(px, py) ?? builtIn;

    const cx = (px[0] + px[5] + px[9] + px[13] + px[17]) / 5, cy = (py[0] + py[5] + py[9] + py[13] + py[17]) / 5;
    const still = Number.isNaN(this.prevX) || Math.hypot(cx - this.prevX, cy - this.prevY) < STILL;
    this.prevX = cx; this.prevY = cy;

    // 🤏 縮放模式
    const hs = handSize(px, py);
    let pinchStarted = false;
    if (shape === "Pinch") {
      this.pinchLostSince = 0;
      if (!this.pinchActive) {
        if (this.pinchSince === 0 || !still) this.pinchSince = now;
        if (now - this.pinchSince >= PINCH_ENTER_MS) {
          this.pinchActive = true; pinchStarted = true;
          this.pinchD0 = Math.max(dist(px, py, 4, 8) / hs, 0.15);
        }
      }
    } else {
      this.pinchSince = 0;
      if (this.pinchActive) {
        if (this.pinchLostSince === 0) this.pinchLostSince = now;
        if (now - this.pinchLostSince >= PINCH_EXIT_MS) this.pinchActive = false;
      }
    }
    if (this.pinchActive) {
      this.trail = []; this.candidate = null;
      const ratio = shape === "Pinch" ? Math.max(dist(px, py, 4, 8) / hs, 0.15) / this.pinchD0 : NaN;
      return { triggered: null, hand, current: PINCH_LABEL, pinchScale: ratio, pinchStarted, handVisible: true, ms: ms() };
    }

    // 揮手
    this.trail.push([now, cx, cy]);
    while (this.trail.length && now - this.trail[0][0] > SWIPE_WINDOW_MS) this.trail.shift();
    if (now - this.lastSwipeAt >= SWIPE_COOLDOWN_MS && this.trail.length >= 3) {
      const dx = cx - this.trail[0][1], dy = cy - this.trail[0][2];
      let swipe = null;
      // 面對鏡頭的人往「自己的右邊」揮，在原始畫面上是往左
      if (Math.abs(dx) > SWIPE_DIST && Math.abs(dx) > 2 * Math.abs(dy)) swipe = dx < 0 ? "SwipeRight" : "SwipeLeft";
      else if (Math.abs(dy) > SWIPE_DIST && Math.abs(dy) > 2 * Math.abs(dx)) swipe = dy < 0 ? "SwipeUp" : "SwipeDown";
      if (swipe) {
        this.lastSwipeAt = now; this.trail = []; this.candidate = null; this.lastFired = null;
        return { triggered: swipe, hand, current: `${handLabel(hand)} ${GESTURE_LABELS[swipe]}`, pinchScale: null, pinchStarted: false, handVisible: true, ms: ms() };
      }
    }

    // 靜態手勢
    const shown = shape && shape !== "Pinch" ? shape : null;
    if (!shown) {
      this.candidate = null;
      if (!shape) this.lastFired = null;
    } else if (shown !== this.candidate || !still) {
      this.candidate = shown; this.candidateSince = now;
    }
    let fired = null;
    if (shown && shown === this.candidate && now - this.candidateSince >= HOLD_MS &&
        shown !== this.lastFired && now - this.lastFiredAt >= COOLDOWN_MS) {
      fired = shown; this.lastFired = shown; this.lastFiredAt = now;
    }
    const current = shape ? (shape === "Pinch" ? `${handLabel(hand)} ${PINCH_LABEL}（比住進入）` : `${handLabel(hand)} ${GESTURE_LABELS[shape]}`) : null;
    return { triggered: fired, hand, current, pinchScale: null, pinchStarted: false, handVisible: true, ms: ms() };
  }

  resetHand() {
    this.candidate = null; this.lastFired = null;
    this.trail = []; this.prevX = NaN; this.prevY = NaN;
    this.pinchSince = 0; this.pinchActive = false;
  }

  release() { this.recognizer?.close(); }
}
