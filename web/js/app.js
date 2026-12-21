// 主畫面：相機、每幀辨識、畫框、按鈕與選單
import { Engine, FEATURE_NAMES, BACKENDS, ZONE_COLS, ZONE_ROWS } from "./engine.js";
import { holidayOf, parseHolidayDate } from "./holidays.js";
import { resLabel } from "./reservations.js";
import { settings, caps, clapOn, resetSettings } from "./settings.js";
import { labelName, labelColor, FACE_COLORS, faceText, NAMES, CAT, DOG, Vocab } from "./labels.js";
import { speaker, push, ago, FINDABLE, voiceGender } from "./alerts.js";
import { breeze } from "./breeze.js";
import { Recorder, RecordingStore, formatTime, entryAt, exportVideo } from "./recorder.js";
import { GESTURE_LABELS, ACTIONS, GestureMap } from "./gesture.js";
import { petSpecies, petName } from "./pet.js";
import { progress } from "./runtime.js";
import { idb } from "./storage.js";
import { personMemory } from "./memory.js";
import { labelOf, dayTotal, KEEP_DAYS, stampsOf, satText, dayKey as dayKeyOf } from "./customers.js";
import { playChime } from "./chime.js";
import { cloudVoice, VOICES as CLOUD_VOICES } from "./cloudvoice.js";
import { timeWord } from "./shop.js";
import { ShareSender, newCode, viewUrl } from "./share.js";
import { voicePrints, SPEAKER_MB, MIN_SAMPLES, MAX_SAMPLES } from "./voiceprint.js";
import { h, sheet, listSheet, confirmSheet, toggleRow, initSheet, closeSheet, toast } from "./ui.js";
import { mountInstallHint, showInstallGuide, isStandalone } from "./install.js";
import { initUpdateCheck, checkUpdateNow, showUpdateSheet, updateInfo } from "./update.js";
import { VERSION } from "./version.js";
import { REMIND_NIGHT, REMIND_UNATTENDED } from "./robot.js";
import { CAPTION_MB } from "./caption.js";
import { SignBoard, qrCanvas } from "./sign.js";
import { KEEP_DAYS as HEAT_KEEP_DAYS } from "./heatmap.js";
import { hm as hmOf } from "./staffclock.js";
import { loadSoundGroups } from "./sound.js";

const $ = (id) => document.getElementById(id);
const video = $("video"), overlay = $("overlay"), octx = overlay.getContext("2d");
const engine = new Engine();
const recorder = new Recorder();
engine.recorder = recorder;

const cam = {
  stream: null, track: null, facing: "environment", zoom: 1, hwZoom: null, // hwZoom = {min,max,step}
  lens: "main", ultraId: undefined,     // 超廣角鏡頭（undefined = 還沒找過）
  frameCanvas: document.createElement("canvas"),
};
cam.frameCtx = cam.frameCanvas.getContext("2d", { willReadFrequently: true });
let last = null;          // 最後一次的辨識結果
let running = false, busy = false, wakeLock = null;

// ---------------- 遠端觀看：把鏡頭畫面分享給另一台手機 ----------------
const remote = new ShareSender();
let remoteTalking = false;
remote.onChange = () => {
  const n = remote.viewers;
  let el = document.getElementById("remoteIndicator");
  if (!el) { el = h("div", { id: "remoteIndicator", style: "background:#c0392bcc;color:#fff;padding:2px 8px;border-radius:6px;font-size:13px;margin-top:4px" }); document.getElementById("topRight").append(el); }
  el.hidden = !n && !remoteTalking;
  el.textContent = remoteTalking ? "🎙️ 遠端說話中" : `👁️ 遠端觀看中（${n}）`;
};
remote.onTalk = (on) => { remoteTalking = on; remote.onChange(); };
// ---------------- 迎賓看板 ----------------
const sign = new SignBoard(engine);

// ---------------- 排隊叫號看板：「🎫 請 15 號　等候 3 位」 ----------------
function showQueue(called, waiting) {
  let el = document.getElementById("queueIndicator");
  if (!el) { el = h("div", { id: "queueIndicator", style: "background:#1a5276e6;color:#fff;padding:4px 12px;border-radius:8px;font-size:20px;font-weight:bold;margin-top:4px" }); document.getElementById("topRight").append(el); }
  el.hidden = !(settings.voiceShop && settings.voiceShopQueue && (called || waiting));
  el.textContent = (called ? `🎫 請 ${called} 號` : "🎫 排隊叫號") + `　等候 ${waiting} 位`;
}

function shareCode() { if (!settings.shareCode) settings.shareCode = newCode(); return settings.shareCode; }
async function syncShare() {
  if (settings.shareOn && settings.shareAudio && !(await remote.setMic(true))) { settings.shareAudio = false; toast("需要麥克風權限才能傳送店裡的聲音"); }
  if (!settings.shareOn || !settings.shareAudio) remote.setMic(false);
  if (settings.shareOn) { try { await remote.start(settings.pushServer, shareCode()); } catch (e) { toast("遠端觀看開不起來：" + (e.message || e)); } }
  else remote.stop();
}

// ---------------- 相機 ----------------
async function startCamera() {
  stopCamera();
  const ultra = cam.lens === "ultra" && cam.ultraId && cam.facing === "environment";
  const stream = await navigator.mediaDevices.getUserMedia({
    audio: false,
    video: ultra
      ? { deviceId: { exact: cam.ultraId }, width: { ideal: 1280 }, height: { ideal: 720 } }
      : { facingMode: { ideal: cam.facing }, width: { ideal: 1280 }, height: { ideal: 720 } },
  });
  cam.stream = stream;
  cam.track = stream.getVideoTracks()[0];
  remote.setTrack(cam.track, cam.facing === "user" ? "前鏡頭" : "後鏡頭");
  video.srcObject = stream;
  await video.play().catch(() => {});
  const c = cam.track.getCapabilities?.() || {};
  cam.hwZoom = !ultra && c.zoom && c.zoom.max > c.zoom.min ? c.zoom : null;
  cam.zoom = ultra ? ULTRA_ZOOM : 1;
  applyZoom(cam.zoom);
  // 曝光補償：相機支援才有（Android Chrome 通常可以；iPhone Safari、很多電腦鏡頭不行）
  cam.hwEv = c.exposureCompensation && c.exposureCompensation.max > c.exposureCompensation.min ? c.exposureCompensation : null;
  if (cam.hwEv && cam.ev) applyEv();
  video.style.transform = cam.facing === "user" ? "scaleX(-1)" : "";
  if (cam.ultraId === undefined) findUltraWide();
}

function applyEv() {
  const r = cam.hwEv;
  cam.ev = Math.min(Math.max(cam.ev || 0, r.min), r.max);
  return cam.track.applyConstraints({ advanced: [{ exposureMode: "continuous", exposureCompensation: cam.ev }] });
}

/** 曝光：+1 調亮、-1 調暗（約 1 EV）、0 回到自動 */
async function setExposure(dir) {
  if (!cam.track) return "相機還沒打開";
  if (!cam.hwEv) return "這個瀏覽器或鏡頭不能調整曝光";
  const r = cam.hwEv, step = r.step > 0 ? r.step : 1 / 3;
  const old = cam.ev || 0;
  const next = dir === 0 ? 0 : Math.min(Math.max(old + dir * Math.max(step, Math.round(1 / step) * step), r.min), r.max);
  if (dir !== 0 && Math.abs(next - old) < 1e-6) return dir > 0 ? "已經最亮了" : "已經最暗了";
  cam.ev = next;
  try { await applyEv(); } catch (e) { cam.ev = old; return "這個鏡頭不能調整曝光"; }
  const ev = (cam.ev >= 0 ? "+" : "") + cam.ev.toFixed(1);
  return cam.ev === 0 ? "亮度回到自動" : `${dir > 0 ? "調亮了" : "調暗了"}，曝光 ${ev}`;
}

function stopCamera() {
  cam.stream?.getTracks().forEach((t) => t.stop());
  cam.stream = null; cam.track = null;
}

// ---- 比 1× 更廣（超廣角）----
// 1. 相機本身的縮放範圍就小於 1（例如 0.5～10，很多 Android 手機的 Chrome）：直接縮放
// 2. 否則如果有獨立的超廣角鏡頭（iPhone 的 Safari 會列出「後置超廣角相機」）：縮小到 1× 以下時切換過去
const ULTRA_ZOOM = 0.5;
const ULTRA_RE = /ultra ?wide|超廣角|超广角|ultra-wide|0\.5x/i;
async function findUltraWide() {
  cam.ultraId = null;
  try {
    const devs = (await navigator.mediaDevices.enumerateDevices()).filter((d) => d.kind === "videoinput");
    const u = devs.find((d) => ULTRA_RE.test(d.label) && !/front|前|user/i.test(d.label));
    cam.ultraId = u ? u.deviceId : null;
  } catch { /* 不支援 */ }
}

/** 縮放的下限：硬體能小於 1 就用硬體的；有超廣角鏡頭就是 0.5；否則 1 */
const hwBelowOne = () => cam.hwZoom && cam.hwZoom.min < 0.95;
const ZOOM_MIN = () => (cam.facing !== "environment" ? 1 : hwBelowOne() ? cam.hwZoom.min : cam.ultraId ? ULTRA_ZOOM : 1);

let lensSwitching = false;
async function switchLens(lens, thenZoom) {
  if (lensSwitching || cam.lens === lens) return;
  if (recorder.active) { toast("錄影中不能切換鏡頭"); return; }
  lensSwitching = true;
  const prev = cam.lens;
  cam.lens = lens;
  try {
    await startCamera();
    engine.tracker.clear();
    if (thenZoom) applyZoom(thenZoom);
  } catch (e) {
    cam.lens = prev;
    if (lens === "ultra") cam.ultraId = null;      // 這個鏡頭開不起來：以後不再用
    toast("切換鏡頭失敗：" + (e.message || e));
    await startCamera().catch(() => {});
  } finally {
    lensSwitching = false;
  }
}

const ZOOM_MAX = () => (cam.lens === "ultra" ? ULTRA_ZOOM : cam.hwZoom ? Math.min(cam.hwZoom.max, 10) : 4);

/** 縮放：相機支援就用光學／感光元件縮放，不支援就裁切畫面（數位縮放） */
function applyZoom(z) {
  // 超廣角鏡頭：拉回 1× 以上就切回主鏡頭
  if (cam.lens === "ultra") {
    if (z >= 1) { switchLens("main", z); return Math.max(1, z); }
    showZoomLabel(ULTRA_ZOOM, "（超廣角）");
    return (cam.zoom = ULTRA_ZOOM);
  }
  // 主鏡頭：縮小到 0.8× 以下（相機本身不能小於 1 時）就切到超廣角
  if (z < 0.8 && !hwBelowOne() && cam.ultraId && cam.facing === "environment") {
    switchLens("ultra");
    return ULTRA_ZOOM;
  }
  z = Math.min(Math.max(z, hwBelowOne() ? cam.hwZoom.min : 1), ZOOM_MAX());
  cam.zoom = z;
  if (cam.hwZoom) {
    // 硬體範圍小於 1 時直接用倍數；否則硬體最小值當作 1×
    const base = hwBelowOne() ? 1 : cam.hwZoom.min;
    const v = Math.min(Math.max(base * z, cam.hwZoom.min), cam.hwZoom.max);
    cam.track.applyConstraints({ advanced: [{ zoom: v }] }).catch(() => {});
  }
  const digital = cam.hwZoom ? 1 : z;
  video.style.transform = `${cam.facing === "user" ? "scaleX(-1) " : ""}scale(${digital})`;
  showZoomLabel(z, cam.hwZoom ? (z < 0.95 ? "（廣角）" : "") : "（數位）");
  return z;
}

/** 數位縮放（裁切）的倍數：硬體縮放或超廣角時是 1 */
const digitalZoom = () => (cam.hwZoom || cam.lens === "ultra" ? 1 : cam.zoom);

function showZoomLabel(z, suffix) {
  $("zoomLabel").hidden = Math.abs(z - 1) < 0.05;
  $("zoomLabel").textContent = `${z.toFixed(1)}×${suffix}`;
}

/** 目前要辨識的區域（數位縮放時是畫面中央） */
function cropRect() {
  const vw = video.videoWidth, vh = video.videoHeight;
  const d = digitalZoom();
  const sw = vw / d, sh = vh / d;
  return { sx: (vw - sw) / 2, sy: (vh - sh) / 2, sw, sh, vw, vh };
}

function grabFrame() {
  const r = cropRect();
  const scale = Math.min(1, settings.maxWidth / Math.max(r.sw, r.sh));
  const w = Math.round(r.sw * scale), hh = Math.round(r.sh * scale);
  const c = cam.frameCanvas;
  if (c.width !== w || c.height !== hh) { c.width = w; c.height = hh; }
  cam.frameCtx.drawImage(video, r.sx, r.sy, r.sw, r.sh, 0, 0, w, hh);
  return c;
}

// ---------------- 每幀辨識 ----------------
function schedule() {
  if (!running) return;
  if (video.requestVideoFrameCallback) video.requestVideoFrameCallback(tick);
  else requestAnimationFrame(tick);
}

async function tick() {
  schedule();
  // 對話框打開時暫停辨識（省電，也避免在選單裡誤觸發手勢）
  if (busy || !video.videoWidth || document.hidden || !$("sheetBack").hidden) return;
  busy = true;
  try {
    const frame = grabFrame();
    const r = await engine.analyze(frame);
    if (r) {
      last = { ...r, crop: cropRect() };
      if (sign.showing) sign.onFrame(r.objects || []);
      draw();
      $("stats").textContent = settings.showStats ? r.stats : "";
    }
  } catch (e) {
    console.error(e);
    showMessage("辨識失敗：" + (e.message || e));
  } finally {
    busy = false;
  }
}

/** 畫框：座標 0..1（辨識區域）→ 螢幕；影片是 object-fit: cover */
function draw() {
  const dpr = devicePixelRatio || 1;
  const cw = overlay.clientWidth, ch = overlay.clientHeight;
  if (overlay.width !== Math.round(cw * dpr)) { overlay.width = Math.round(cw * dpr); overlay.height = Math.round(ch * dpr); }
  octx.setTransform(dpr, 0, 0, dpr, 0, 0);
  octx.clearRect(0, 0, cw, ch);
  if (!last) return;
  const { crop } = last;
  const d = digitalZoom();
  const scale = Math.max(cw / crop.vw, ch / crop.vh) * d;
  const offX = cw / 2 - (crop.vw / 2) * scale, offY = ch / 2 - (crop.vh / 2) * scale;
  const mirror = cam.facing === "user";
  const box = (l, t, r, b, color, text) => {
    let x1 = (crop.sx + l * crop.sw) * scale + offX, x2 = (crop.sx + r * crop.sw) * scale + offX;
    if (mirror) [x1, x2] = [cw - x2, cw - x1];
    const y1 = (crop.sy + t * crop.sh) * scale + offY, y2 = (crop.sy + b * crop.sh) * scale + offY;
    octx.lineWidth = 3;
    octx.strokeStyle = color;
    octx.strokeRect(x1, y1, x2 - x1, y2 - y1);
    octx.font = "bold 16px sans-serif";
    const tw = octx.measureText(text).width, th = 16, pad = 4;
    const top = y1 - th - 2 * pad >= 0 ? y1 - th - 2 * pad : y1;
    octx.fillStyle = color;
    octx.fillRect(x1, top, tw + 2 * pad, th + 2 * pad);
    octx.fillStyle = "#fff";
    octx.fillText(text, x1 + pad, top + pad + th * 0.85);
  };
  for (const o of last.objects) {
    const pet = last.petNames.get(o.id);
    const d = last.distances?.get(o.id);
    const text = pet ? `${labelName(o.cls)}：${pet}` : `${labelName(o.cls)} ${Math.round(o.score * 100)}%`;
    box(o.left, o.top, o.right, o.bottom, labelColor(o.cls), d != null ? `${text} · ${d.toFixed(1)} m` : text);
  }
  for (const f of last.faces) box(f.left, f.top, f.right, f.bottom, FACE_COLORS[f.state], faceText(f));
}

// ---------------- 訊息 ----------------
function showMessage(text) {
  $("message").hidden = !text;
  $("message").textContent = text || "";
}
let gestureTimer = 0;
function showGesture(text) {
  $("gesture").textContent = text;
  $("gesture").hidden = false;
  clearTimeout(gestureTimer);
  gestureTimer = setTimeout(() => { $("gesture").hidden = true; }, 2500);
}
let alertTimer = 0;
function showAlert(text) {
  $("alertBanner").textContent = text;
  $("alertBanner").hidden = false;
  clearTimeout(alertTimer);
  alertTimer = setTimeout(() => { $("alertBanner").hidden = true; }, 6000);
}
let enrolling = false;
function enrollStatus(text, done) {
  enrolling = !done;
  showMessage(done ? null : text + "\n（點這裡取消）");
  if (done) toast(text, 3500);
}
$("message").addEventListener("click", () => {
  if (!enrolling) return;
  engine.parts.face?.obj?.cancelEnroll();
  engine.parts.pet?.obj?.cancelEnroll();
  engine.pendingFaceEnroll = null; engine.pendingPetEnroll = null;
  engine.cancelTeach();
  enrolling = false;
  showMessage(null);
});
function showSearch(cls) {
  $("search").hidden = cls === null;
  if (cls !== null) $("search").textContent = `🔍 正在找：${labelName(cls)}（點這裡取消）`;
}
$("search").addEventListener("click", () => { engine.searchCls = null; showSearch(null); });
$("alertBanner").addEventListener("click", () => { $("alertBanner").hidden = true; });

engine.ui = {
  onMessage: (m) => { if (!enrolling) showMessage(m); },
  onToast: (m) => toast(m),
  onEnrollStatus: enrollStatus,
  onAlert: showAlert,
  onGesture: showGesture,
  onQueue: showQueue,
  onSurvey: showSurveyBar,
  onReview: showReviewQr,
  onSound: (t) => { $("soundLabel").textContent = t || ""; $("soundLabel").hidden = !t; },
  onCaption: (t) => { $("captionLabel").textContent = t || ""; $("captionLabel").hidden = !t; },
  onRobot: (t) => { $("robotLabel").textContent = t || ""; $("robotLabel").hidden = !t; },
  onSearch: showSearch,
  onBenchmark: (results, det) => {
    toast(`測速完成，使用 ${det.label}`, 3500);
    autoTune(results, det);
  },
  onSlow: (list) => {
    if (!list.length) return;
    const b = $("slowBanner");
    const top = list[0];
    b.textContent = `畫面太慢：「${FEATURE_NAMES[top.key]}」每幀約 ${top.ms.toFixed(0)} ms。點這裡關閉它（之後可在設定打開）`;
    b.hidden = false;
    b.onclick = () => { b.hidden = true; setFeature(top.key, false); toast(`已關閉${FEATURE_NAMES[top.key]}`); };
    setTimeout(() => { b.hidden = true; }, 15000);
  },
};

/** 第一次測速後：裝置太慢就建議關閉比較重的功能 */
function autoTune(results, det) {
  if (settings.autoTuned) return;
  settings.autoTuned = true;
  const ms = results.find((r) => r.ep === det.ep)?.ms ?? 0;
  if (ms < 60) return;
  const heavy = ms >= 150 ? ["customItems", "gestures", "pets"] : ["customItems"];
  sheet("這台裝置的速度", [
    h("p", {}, `物體偵測一次約 ${ms.toFixed(0)} ms（${det.label}）。`),
    h("p", {}, `建議關閉比較耗資源的功能：${heavy.map((k) => FEATURE_NAMES[k]).join("、")}。之後隨時可以在「設定 → 功能開關」打開。`),
  ], [{ label: "保留全部" }, { label: "照建議關閉", kind: "primary", onClick: () => heavy.forEach((k) => setFeature(k, false)) }]);
}

function setFeature(key, on) {
  settings[key] = on;
  const part = { faces: "face", pets: "pet", customItems: "custom", gestures: "gesture" }[key];
  if (!on && part) engine.unload(part);
  if (key === "customItems") engine.customItemsChanged = true;
}

// ---------------- 相機動作（手勢、按鈕共用）----------------
const ZOOM_STEPS = [0.5, 1, 1.5, 2, 3, 4, 6, 8, 10];
const zoomSteps = () => {
  const min = ZOOM_MIN();
  const list = ZOOM_STEPS.filter((s) => s >= 1 && s <= ZOOM_MAX());
  return min < 0.95 ? [min, ...list] : list;
};
const zoomText = (z) => (z < 0.95 ? `縮小到 ${z.toFixed(1)} 倍（廣角）` : `縮放 ${z.toFixed(1)} 倍`);
engine.camera = {
  currentZoom: () => cam.zoom,
  zoomTo: (z) => applyZoom(z),
  zoomStep: () => {
    const next = cam.zoom < 1.5 && cam.zoom > 0.95 ? 2 : cam.zoom >= 1.5 && cam.zoom < 3 ? Math.min(4, ZOOM_MAX()) : 1;
    return `縮放 ${applyZoom(next).toFixed(0)} 倍`;
  },
  zoomBy: (dir) => {
    const steps = zoomSteps();
    // 超廣角時主鏡頭的範圍還不知道：放大就先回到 1×
    if (cam.lens === "ultra") return dir > 0 ? zoomText(applyZoom(1)) : "已經是最廣";
    let i = steps.findIndex((s) => s >= cam.zoom - 0.05);
    if (i < 0) i = steps.length - 1;
    const z = steps[Math.min(Math.max(i + dir, 0), steps.length - 1)];
    return zoomText(applyZoom(z));
  },
  flip: async () => {
    if (recorder.active) return "錄影中不能翻轉鏡頭";
    cam.facing = cam.facing === "user" ? "environment" : "user";
    cam.lens = "main";
    await startCamera();
    engine.tracker.clear();
    return cam.facing === "user" ? "前鏡頭" : "後鏡頭";
  },
  toggleRecord: () => toggleRecord(),
  isRecording: () => !!recorder.active,
  exposure: (dir) => setExposure(dir),
  photo: (prefix) => takePhoto(prefix),
};

/** 拍照：存在 App 裡（錄影 → 查看錄影與照片），要存到相簿再按匯出 */
async function takePhoto(prefix = "photo") {
  try {
    let blob = null;
    if (prefix === "photo" && "ImageCapture" in window && digitalZoom() < 1.05) {   // 數位縮放時改用裁切的畫面
      try { blob = await new ImageCapture(cam.track).takePhoto(); } catch { blob = null; }
    }
    if (!blob) {
      const r = cropRect();
      const c = Object.assign(document.createElement("canvas"), { width: Math.round(r.sw), height: Math.round(r.sh) });
      c.getContext("2d").drawImage(video, r.sx, r.sy, r.sw, r.sh, 0, 0, c.width, c.height);
      blob = await new Promise((res) => c.toBlob(res, "image/jpeg", 0.92));
    }
    const id = `${prefix}_${new Date().toISOString().replace(/[-:T]/g, "").slice(0, 15)}`;
    await idb.set("blobs", id, blob);
    const list = (await idb.get("kv", "photos")) || [];
    list.unshift({ id, time: Date.now(), size: blob.size });
    await idb.set("kv", "photos", list);
    return "已拍照（在「錄影 → 查看錄影與照片」）";
  } catch (e) {
    console.error(e);
    return "拍照失敗";
  }
}

// ---------------- 錄影 ----------------
let recTimer = 0;
function toggleRecord() {
  if (!caps.mediaRecorder) return "這個瀏覽器不能錄影";
  if (recorder.active) { recorder.stop(); return "停止錄影"; }
  const r = cropRect();
  recorder.start(cam.stream, r.vw, r.vh);
  return "開始錄影";
}
recorder.onChange = (on, savedId) => {
  $("recIndicator").hidden = !on;
  $("btnRecord").classList.toggle("on", on);
  $("btnRecord").textContent = on ? "■ 停止" : "錄影";
  clearInterval(recTimer);
  if (on) {
    const t0 = performance.now();
    recTimer = setInterval(() => { $("recTime").textContent = formatTime(performance.now() - t0); }, 500);
  } else if (savedId) toast("錄影已儲存（錄影 → 查看錄影與照片）", 3500);
};
// 錄影記錄的座標要換成「整個相機畫面」（數位縮放時辨識的是中間一塊）
const origFrame = recorder.frame.bind(recorder);
recorder.frame = (objects, faces, petNames) => {
  const r = cropRect();
  const map = (o) => ({ ...o,
    left: (r.sx + o.left * r.sw) / r.vw, right: (r.sx + o.right * r.sw) / r.vw,
    top: (r.sy + o.top * r.sh) / r.vh, bottom: (r.sy + o.bottom * r.sh) / r.vh });
  origFrame(objects.map(map), faces.map(map), petNames);
};

$("btnRecord").addEventListener("click", async () => {
  if (recorder.active) { recorder.stop(); return; }
  const [recs, photos] = await Promise.all([RecordingStore.list(), idb.get("kv", "photos").then((p) => p || [])]);
  listSheet("錄影", [
    { label: "● 開始錄影", sub: "不錄聲音；最長 10 分鐘；離開畫面會自動停止並存檔", onClick: () => toast(toggleRecord()) },
    { label: "拍照", onClick: async () => toast(await takePhoto("photo")) },
    { label: `查看錄影與照片（${recs.length} 段錄影、${photos.length} 張照片）`, onClick: showRecordings },
  ]);
});

async function showRecordings() {
  const recs = await RecordingStore.list();
  const photos = (await idb.get("kv", "photos")) || [];
  const items = [
    ...recs.map((r) => ({ label: `🎬 ${new Date(r.time).toLocaleString()}　${formatTime(r.durationMs)}　${(r.size / 1e6).toFixed(1)} MB`, onClick: () => recordingMenu(r) })),
    ...photos.map((p) => ({ label: `${p.id.startsWith("stranger") ? "⚠️ 陌生人" : "📷 照片"} ${new Date(p.time).toLocaleString()}`, onClick: () => photoMenu(p) })),
  ];
  if (!items.length) { sheet("錄影與照片", h("p", {}, "還沒有錄影或照片。")); return; }
  listSheet("錄影與照片", items, [{ label: "全部刪除", kind: "danger", onClick: () => confirmSheet("刪除全部？", "所有錄影和照片都會刪除，無法復原。", "刪除", async () => {
    for (const r of recs) await RecordingStore.remove(r.id);
    for (const p of photos) await idb.del("blobs", p.id);
    await idb.set("kv", "photos", []);
    toast("已刪除");
  }) }, { label: "關閉" }], h("p", { class: "note" }, "存在這個瀏覽器的 App 空間裡；要存到相簿請按「匯出」。"));
}

async function photoMenu(p) {
  const blob = await idb.get("blobs", p.id);
  const url = blob ? URL.createObjectURL(blob) : null;
  sheet(new Date(p.time).toLocaleString(), url ? h("img", { class: "thumb", src: url }) : h("p", {}, "檔案不見了"), [
    { label: "刪除", kind: "danger", onClick: async () => {
      await idb.del("blobs", p.id);
      await idb.set("kv", "photos", ((await idb.get("kv", "photos")) || []).filter((x) => x.id !== p.id));
      toast("已刪除");
    } },
    { label: "匯出", kind: "primary", keepOpen: true, onClick: async () => {
      const file = new File([blob], p.id + ".jpg", { type: "image/jpeg" });
      try {
        if (navigator.canShare?.({ files: [file] })) await navigator.share({ files: [file] });
        else { const a = h("a", { href: url, download: file.name }); a.click(); }
      } catch { /* 使用者取消 */ }
    } },
    { label: "關閉" },
  ], () => url && URL.revokeObjectURL(url));
}

async function recordingMenu(r) {
  listSheet(new Date(r.time).toLocaleString() + " 的錄影", [
    { label: "播放（顯示辨識框）", onClick: () => play(r) },
    { label: "匯出影片（只有影片，沒有框）", onClick: async () => {
      try { toast(await exportVideo(r.id, await RecordingStore.video(r.id)), 4000); } catch (e) { if (e.name !== "AbortError") toast("匯出失敗：" + e.message); }
    } },
    { label: "刪除", onClick: () => confirmSheet("刪除這段錄影？", "刪除後無法復原。", "刪除", async () => { await RecordingStore.remove(r.id); toast("已刪除"); }) },
  ]);
}

async function play(r) {
  const blob = await RecordingStore.video(r.id);
  const meta = await RecordingStore.log(r.id);
  if (!blob) { toast("檔案不見了"); return; }
  const url = URL.createObjectURL(blob);
  const v = h("video", { src: url, controls: true, playsinline: true });
  const c = h("canvas");
  let showBoxes = true, raf = 0;
  const drawFrame = () => {
    raf = requestAnimationFrame(drawFrame);
    const w = c.clientWidth, hh = c.clientHeight, dpr = devicePixelRatio || 1;
    if (c.width !== Math.round(w * dpr)) { c.width = Math.round(w * dpr); c.height = Math.round(hh * dpr); }
    const x = c.getContext("2d");
    x.setTransform(dpr, 0, 0, dpr, 0, 0);
    x.clearRect(0, 0, w, hh);
    const e = showBoxes && meta ? entryAt(meta.log, v.currentTime * 1000) : null;
    if (!e) return;
    const b = (l, t, rr, bb, color, text) => {
      x.lineWidth = 2; x.strokeStyle = color; x.strokeRect(l * w, t * hh, (rr - l) * w, (bb - t) * hh);
      x.font = "bold 13px sans-serif";
      const tw = x.measureText(text).width;
      x.fillStyle = color; x.fillRect(l * w, Math.max(t * hh - 18, 0), tw + 6, 18);
      x.fillStyle = "#fff"; x.fillText(text, l * w + 3, Math.max(t * hh - 18, 0) + 14);
    };
    for (const o of e.o) b(o[3], o[4], o[5], o[6], labelColor(o[0]), o[7] ? `${labelName(o[0])}：${o[7]}` : `${labelName(o[0])} ${Math.round(o[2] * 100)}%`);
    for (const f of e.f) b(f[2], f[3], f[4], f[5], FACE_COLORS[f[0]], faceText({ state: f[0], name: f[6], similarity: f[1] }));
  };
  const tl = meta ? RecordingStore.timeline(meta.log) : [];
  sheet("播放錄影", [
    h("div", { id: "player" }, v, c),
    h("h3", {}, "辨識記錄（點一下跳到那裡）"),
    h("div", { class: "timeline" }, tl.length ? tl.map((t) => h("button", { class: "item", onclick: () => { v.currentTime = t.spans[0][0] / 1000; v.play(); } },
      `${t.name}：${t.spans.map((s) => `${formatTime(s[0])}–${formatTime(s[1])}`).join("、")}`)) : h("p", { class: "note" }, "沒有辨識到東西")),
  ], [
    { label: "隱藏框", keepOpen: true, onClick: () => { showBoxes = !showBoxes; } },
    { label: "關閉" },
  ], () => { cancelAnimationFrame(raf); v.pause(); URL.revokeObjectURL(url); });
  drawFrame();
}

// ---------------- 名單 ----------------
$("btnList").addEventListener("click", () => listSheet("名單", [
  { label: "人臉名單", sub: `已登記 ${engine.faceDb.count()} 人`, onClick: faceList },
  { label: "寵物名單", sub: `已登記 ${engine.petDb.count()} 隻`, onClick: petList },
  { label: "自訂物品（要偵測的東西）", sub: `已選 ${Vocab.selected().length} 種`, onClick: customItems },
  { label: "房間", sub: "認得自己在哪個房間", onClick: showRooms },
  { label: "居家檢查", sub: "門、窗、燈、瓦斯爐有沒有關", onClick: showHomeCheck },
]));

// ---------------- 居家機器人：房間、居家檢查 ----------------
async function loadPlaces() { await engine.places.load(); return engine.places; }
const sceneOffNote = () => (settings.robotScene ? null : h("p", { class: "note" }, "⚠️ 場景辨識沒有開（設定 → 居家機器人）"));
const pick = (options, value, onChange) => h("select", { style: "width:auto;max-width:60%", onchange: (e) => onChange(options[e.target.selectedIndex][0]) },
  options.map(([v, label]) => h("option", { selected: v === value }, label)));

async function showRooms() {
  const places = await loadPlaces();
  const sm = engine.scene;
  listSheet("房間", places.rooms.map((r) => ({ label: r.name, sub: `${r.vecs.length} 個畫面；點一下可以多教或刪除`, onClick: () => roomActions(r.name) })), [
    { label: "關閉" }, { label: "新增", kind: "primary", onClick: addRoom },
  ], h("div", {},
    h("p", {}, "現在：" + (sm?.room ? sm.room + (sm.roomTaught ? "（教過的）" : "（推測）") : "不確定")),
    h("p", { class: "note" }, "沒教過也會猜常見的房間（客廳、廚房、臥室、浴室…），但教過的最準，也能取自己的名字（例如「小明的房間」）。教的方法：站在房間中間按「新增」，然後慢慢轉一圈（約 10 秒）。只存影像特徵，不存照片。"),
    sceneOffNote()));
}

function addRoom() {
  const sm = engine.scene;
  const name = h("input", { type: "text", placeholder: "例如：客廳、主臥室、小明的房間", maxlength: 20, value: sm?.room && !sm.roomTaught ? sm.room : "" });
  sheet("這裡是哪個房間？", [name, h("p", { class: "note" }, "按「開始」後慢慢轉一圈，讓鏡頭看到房間各個方向。")],
    [{ label: "取消" }, { label: "開始", kind: "primary", keepOpen: true, onClick: () => {
      const n = name.value.trim();
      if (!n) { toast("請輸入房間名稱"); return; }
      closeSheet();
      startTeach({ room: n });
    } }]);
}

function startTeach(t) {
  if (!running) toast("按「開始」之後就會開始收集畫面", 3500);
  enrolling = true;
  engine.teach(t);
}

function roomActions(n) {
  listSheet(n, [
    { label: "再多教一些角度", sub: "在這個房間裡換個位置，再轉一圈", onClick: () => startTeach({ room: n }) },
    { label: "刪除", onClick: () => confirmSheet(`刪除房間「${n}」？`, "刪除後無法復原。", "刪除", async () => { await engine.places.removeRoom(n); toast("已刪除"); }) },
  ], [{ label: "返回", onClick: showRooms }]);
}

const CHECK_TEMPLATES = [
  ["大門", "關著", "開著", "開著", REMIND_NIGHT],
  ["窗戶", "關著", "開著", "開著", REMIND_NIGHT],
  ["燈", "關著", "開著", "開著", REMIND_NIGHT],
  ["瓦斯爐", "關著", "開著", "開著", REMIND_UNATTENDED],
];

async function showHomeCheck() {
  const places = await loadPlaces();
  listSheet("居家檢查", places.checkpoints.map((c) => ({
    label: c.name + (c.room ? ` · ${c.room}` : ""),
    sub: c.lastState ? `${c.lastState}（${ago(c.lastSeen)}）` : c.states.length < 2 ? "還要教至少兩種狀態" : "還沒看到",
    onClick: () => checkpointActions(c.name),
  })), [{ label: "關閉" }, { label: "新增", kind: "primary", onClick: addCheckpoint }], h("div", {},
    h("p", { class: "note" }, `教它看門、窗、燈、瓦斯爐等的不同狀態（例如「關著」「開著」）。鏡頭看到時會記下狀態；可以設定晚上 ${settings.robotNightHour} 點後還開著就提醒，或「爐火開著但一段時間沒看到人」就提醒。`),
    sceneOffNote(),
    places.checkpoints.length ? null : h("p", { class: "note" }, "還沒有檢查點。"),
    h("div", { class: "row" }, h("div", { class: "label" }, "晚上提醒從幾點開始"),
      pick([[21, "21 點"], [22, "22 點"], [23, "23 點"], [0, "0 點"]], settings.robotNightHour, (v) => { settings.robotNightHour = v; })),
    h("div", { class: "row" }, h("div", { class: "label" }, "沒人在旁邊多久要提醒"),
      pick([[5, "5 分"], [10, "10 分"], [20, "20 分"], [30, "30 分"]], settings.robotUnattendedMinutes, (v) => { settings.robotUnattendedMinutes = v; }))));
}

async function addCheckpoint() {
  const places = await loadPlaces();
  const name = h("input", { type: "text", placeholder: "名稱，例如：大門、客廳窗戶", maxlength: 20 });
  const tpl = h("select", { onchange: () => { if (!name.value.trim()) name.value = CHECK_TEMPLATES[tpl.selectedIndex][0]; } },
    CHECK_TEMPLATES.map((t) => h("option", {}, t[0])));
  sheet("新增檢查點", [
    h("p", { class: "note" }, "選一個範本，或自己取名字（同一種東西有好幾個時，例如「客廳窗戶」「臥室窗戶」，要分開教）。"),
    h("p", {}, "範本"), tpl, h("p", {}, "名稱"), name,
  ], [{ label: "取消" }, { label: "下一步", kind: "primary", keepOpen: true, onClick: () => {
    const t = CHECK_TEMPLATES[tpl.selectedIndex];
    const n = name.value.trim() || t[0];
    if (places.checkpoint(n)) { toast(`已經有「${n}」了`); return; }
    const cp = places.checkpointFor(n, engine.scene?.room || "");
    places.stateFor(cp, t[1]); places.stateFor(cp, t[2]);
    cp.remindState = t[3]; cp.remindMode = t[4];
    places.save();
    closeSheet();
    checkpointActions(n);
  } }]);
}

function checkpointActions(n) {
  const places = engine.places, cp = places.checkpoint(n);
  if (!cp) return;
  const names = ["不提醒", ...cp.states.map((s) => s.name)];
  let remind = cp.remindState ?? "不提醒", mode = cp.remindMode;
  sheet(n + (cp.room ? `（${cp.room}）` : ""), [
    h("p", { class: "note" }, "把鏡頭對著它，在它是那個狀態時按「教」，約 5 秒、稍微移動一點角度。每種狀態都要教。"),
    ...cp.states.map((st) => h("button", { class: "item", onclick: () => { closeSheet(); startTeach({ checkpoint: n, cpRoom: cp.room || engine.scene?.room || "", state: st.name }); } },
      `教「${st.name}」`, h("span", { style: "display:block;color:#9a9aa0;font-size:12px" }, `${st.vecs.length} 個畫面`))),
    h("h3", {}, "提醒"),
    h("div", { class: "row" }, h("div", { class: "label" }, "什麼狀態要提醒"), pick(names.map((x) => [x, x]), remind, (v) => { remind = v; })),
    h("div", { class: "row" }, h("div", { class: "label" }, "什麼時候提醒"), pick([[REMIND_NIGHT, `晚上 ${settings.robotNightHour} 點後`], [REMIND_UNATTENDED, `沒人在旁邊 ${settings.robotUnattendedMinutes} 分鐘`]], mode, (v) => { mode = v; })),
  ], [
    { label: "刪除", kind: "danger", onClick: () => confirmSheet(`刪除檢查點「${n}」？`, "刪除後無法復原。", "刪除", async () => { await places.removeCheckpoint(n); toast("已刪除"); }) },
    { label: "返回", onClick: showHomeCheck },
    { label: "儲存", kind: "primary", onClick: () => {
      cp.remindState = remind === "不提醒" ? null : remind;
      cp.remindMode = mode === REMIND_UNATTENDED ? REMIND_UNATTENDED : REMIND_NIGHT;
      places.save();
      toast("已儲存");
    } },
  ]);
}

/** 家人的聲紋：學了幾句；點一下刪除 */
function voicePrintSheet() {
  const people = voicePrints.people();
  listSheet("🎙️ 家人的聲紋", people.length ? people.map((p) => {
    const n = voicePrints.count(p);
    return {
      label: p, sub: n >= MIN_SAMPLES ? `已學 ${n} 句，認得出　點一下刪除` : `已學 ${n} 句，再 ${MIN_SAMPLES - n} 句就認得出　點一下刪除`,
      onClick: () => confirmSheet(`刪除${p}的聲紋？`, "刪除後要重新學。", "刪除", () => { voicePrints.clear(p); engine.syncVoiceprint(); toast("已刪除"); voicePrintSheet(); }),
    };
  }) : [{ label: "（還沒有學到任何人的聲音）" }], [{ label: "關閉" }],
  h("p", { class: "note" }, `登記的家人單獨站在鏡頭前、被認出時說話，就會學他的聲音（每人留最近 ${MAX_SAMPLES} 句）；學滿 ${MIN_SAMPLES} 句後，不在鏡頭前也認得出是誰說的。要先打開「聽聲音」。聲紋只存在這個瀏覽器。認錯人的話，刪掉重學。`));
}

// ---------------- 滿意度調查：客人離開時畫面下方出現 😊 😐 😞（30 秒） ----------------
let surveyTimer = 0;
function showSurveyBar(open) {
  let bar = document.getElementById("surveyBar");
  if (!bar) {
    bar = h("div", { id: "surveyBar", style: "position:fixed;left:0;right:0;bottom:0;z-index:1001;background:#101420e6;display:flex;gap:10px;align-items:center;justify-content:center;padding:12px 10px calc(12px + env(safe-area-inset-bottom));color:#fff;font-size:18px" },
      h("span", {}, "今天還滿意嗎？"),
      ...[[2, "😊<br>滿意", "#1f8a4c"], [1, "😐<br>普通", "#8a7a1f"], [0, "😞<br>不滿意", "#b03a2e"]].map(([score, label, bg]) => {
        const b = h("button", { style: `flex:1;max-width:160px;border:0;border-radius:10px;color:#fff;font-size:22px;padding:8px 0;background:${bg}`,
          onclick: () => { engine.surveyAnswer(score, "點螢幕"); showSurveyBar(false); } });
        b.innerHTML = label;
        return b;
      }));
    document.body.append(bar);
  }
  clearTimeout(surveyTimer);
  bar.hidden = !open;
  if (open) surveyTimer = setTimeout(() => { bar.hidden = true; }, 30000);
}

/** 滿意度調查設定 */
async function shopSurveySheet() {
  await engine.customers.ready;
  const d = engine.customers.today(), sat = satText(d.good, d.ok, d.bad);
  sheet("😊 滿意度調查", [
    h("p", { class: "note" }, "客人離開時（說謝謝光臨的時候）改說「謝謝光臨，今天還滿意嗎？」，接下來 30 秒：客人說「很好」「不錯」「普通」「不滿意」「太慢了」（要打開字幕；英日韓也聽得懂）；或比 👍／👎（手勢控制沒開也會看，只看這 30 秒，第一次要下載手勢模型）；或點畫面下方的 😊 😐 😞（平板放門口最方便）。一次只收一個回答。客人不滿意會說「很抱歉，已經請店員過來了解」，門口叮咚、推播給店員。每天的滿意度會寫在來客統計和打烊報告裡。"),
    toggleRow("滿意度調查", null, !!settings.voiceShopSurvey, (v) => { settings.voiceShopSurvey = v; }),
    toggleRow("客人不滿意時推播給店員", null, settings.voiceShopSurveyPush !== false, (v) => { settings.voiceShopSurveyPush = v; }),
    sat ? h("p", {}, "今天：" + sat) : null,
  ], [{ label: "關閉" }]);
}

/** 熟客生日問候、來店集點設定 */
function shopStampSheet() {
  const reward = h("input", { type: "text", maxlength: 30, placeholder: "例如：一杯美式咖啡", value: settings.voiceShopStampReward || "" });
  sheet("🎂 生日問候・🎁 來店集點", [
    h("h3", {}, "🎂 熟客生日問候"),
    toggleRow("熟客生日問候", "在「熟客名單」點客人填生日；生日當天或之後 7 天內來店，歡迎之後說「王先生，祝您生日快樂！」（一年一次），並推播給店員準備小驚喜",
      settings.voiceShopBirthday !== false, (v) => { settings.voiceShopBirthday = v; }),
    h("h3", {}, "🎁 來店集點"),
    toggleRow("來店集點", "認得臉的客人每來一次（隔 30 分鐘以上）自動集 1 點，不用帶卡。差一點時說「再來一次就集滿點數囉」；集滿時說「恭喜您集滿 10 點，可以兌換…，請跟店員說喔」，叮咚、推播給店員，點數重新算。要打開「認得熟客」",
      !!settings.voiceShopStamp, (v) => { settings.voiceShopStamp = v; }),
    h("div", { class: "row" }, h("div", { class: "label" }, "幾點換一次"),
      pick([[5, "5 點"], [8, "8 點"], [10, "10 點"], [15, "15 點"], [20, "20 點"]], +settings.voiceShopStampGoal || 10, (v) => { settings.voiceShopStampGoal = Number(v); })),
    h("p", {}, "集滿送什麼（中文）"), reward,
    h("p", { class: "note" }, "點數跟著臉走：看錯（長得像、戴口罩）可能集到別人身上，可以在熟客名單手動改點數。只存在這個瀏覽器；90 天沒來的客人連點數一起刪掉（有名字、備註、生日的會留著）。"),
  ], [{ label: "取消" }, { label: "儲存", kind: "primary", onClick: () => { settings.voiceShopStampReward = reward.value.trim(); toast("已儲存"); } }]);
}

// ---------------- 邀請留評論：畫面中間出現評論 QR Code（20 秒，點一下關掉） ----------------
let reviewTimer = 0;
async function showReviewQr(show) {
  document.getElementById("reviewQr")?.remove();
  clearTimeout(reviewTimer);
  const url = (settings.voiceShopReviewUrl || "").trim();
  if (!show || !url) return;
  let c;
  try { c = await qrCanvas(url, 320); } catch (e) { console.warn("評論 QR Code 失敗", e); return; }
  c.style.cssText = "width:min(60vw,40vh,260px);height:auto;border-radius:8px;display:block;margin:0 auto";
  const box = h("div", { id: "reviewQr", style: "position:fixed;left:50%;top:50%;transform:translate(-50%,-50%);z-index:1002;background:#101420f2;color:#fff;border-radius:16px;padding:20px 24px;text-align:center;font-size:18px;box-shadow:0 8px 40px #0008",
    onclick: () => box.remove() },
    h("div", { style: "font-size:24px;color:#ffd60a;margin-bottom:12px" }, "⭐ 掃描幫我們留評論"), c,
    h("div", { style: "margin-top:12px" }, "謝謝您！ Thank you!"));
  document.body.append(box);
  reviewTimer = setTimeout(() => box.remove(), 20000);
}

/** 邀請留評論設定 */
function shopReviewSheet() {
  const url = h("input", { type: "url", maxlength: 500, placeholder: "https://g.page/r/…/review", value: settings.voiceShopReviewUrl || "" });
  const save = () => { settings.voiceShopReviewUrl = url.value.trim(); };
  sheet("⭐ 邀請留評論", [
    h("p", { class: "note" }, "客人說滿意（😊）之後，或沒開滿意度調查時送客的時候（30 分鐘最多一次），說「喜歡的話，歡迎掃畫面上的 QR Code 幫我們留個評論喔」，畫面中間出現評論 QR Code 20 秒（迎賓看板也會一直顯示）。英日韓客人用他的語言說。"),
    toggleRow("邀請留評論", null, !!settings.voiceShopReview, (v) => { settings.voiceShopReview = v; }),
    h("p", {}, "評論網址（Google 地圖「索取更多評論」的連結）"), url,
    h("p", { class: "note" }, "Google 商家：在 Google 地圖找到自己的店 →「索取評論」或「分享評論表單」→ 複製連結貼在這裡。沒填網址只會用說的邀請。"),
  ], [{ label: "取消" }, { label: "試試看", keepOpen: true, onClick: () => { save(); showReviewQr(true); } },
    { label: "儲存", kind: "primary", onClick: () => { save(); toast("已儲存"); } }]);
}

/** 節日問候設定 */
function shopHolidaySheet() {
  const date = h("input", { type: "text", maxlength: 10, placeholder: "5/20", value: (settings.voiceShopHolidayDate || "").replace("-", "/") });
  const text = h("input", { type: "text", maxlength: 30, placeholder: "週年慶快樂", value: settings.voiceShopHolidayText || "" });
  const hol = holidayOf(Date.now(), settings.voiceShopHolidayDate, settings.voiceShopHolidayText);
  sheet("🎊 節日問候", [
    h("p", { class: "note" }, "節日當天歡迎光臨前面加祝福（「新年快樂，恭喜發財，歡迎光臨」），送客時加一句（「祝您中秋節快樂」），迎賓看板也會顯示。英日韓客人用他的語言（Happy New Year!）。內建：元旦、春節（除夕到初五）、元宵、情人節、兒童節、母親節、端午、父親節、中秋、聖誕節、跨年。農曆節日算到 2030 年。"),
    toggleRow("節日問候", null, settings.voiceShopHoliday !== false, (v) => { settings.voiceShopHoliday = v; }),
    h("p", {}, hol ? `今天：${hol.emoji} ${hol.zh}` : "今天不是節日"),
    h("h3", {}, "自訂節日（週年慶、開幕紀念日…）"),
    h("p", {}, "日期（例如 5/20）"), date, h("p", {}, "祝福（例如：週年慶快樂）"), text,
  ], [{ label: "取消" }, { label: "儲存", kind: "primary", keepOpen: true, onClick: () => {
    const d = parseHolidayDate(date.value);
    if (d === null) { toast("看不懂日期，請寫成 5/20"); return; }
    settings.voiceShopHolidayDate = d; settings.voiceShopHolidayText = text.value.trim().slice(0, 30);
    closeSheet(); toast("已儲存");
  } }]);
}

/** 訂位接待：訂位清單；新增、到了、刪除 */
function shopReserveSheet() {
  const res = engine.reservations, today = dayKeyOf(Date.now());
  const name = h("input", { type: "text", maxlength: 12, placeholder: "姓名（例如：王先生）" });
  const time = h("input", { type: "time", value: "19:00" });
  const note = h("input", { type: "text", maxlength: 40, placeholder: "備註（可不填，例如：靠窗、兒童椅）" });
  let day = 0, size = 2;
  const list = res.all();
  sheet("📅 訂位接待", [
    h("p", { class: "note" }, "輸入訂位（姓名、時間、人數）。客人到了：認得臉的熟客（熟客名單有名字）在訂位前後 1 小時內來 → 自動說「王先生您好，您 7 點 4 位的訂位已經準備好了，馬上幫您帶位」；客人說「我有訂位，姓王」（要打開字幕）→ 對得上就帶位，對不上請店員確認。都會叮咚、推播給店員。過了 15 分鐘還沒到會推播提醒。"),
    toggleRow("訂位接待", null, settings.voiceShopReserve !== false, (v) => { settings.voiceShopReserve = v; }),
    h("h3", {}, `訂位（${list.length}）`),
    ...(list.length ? list.map((r) => h("button", { class: "item", onclick: () => {
      closeSheet();
      sheet(resLabel(r), [h("p", {}, r.arrived ? "已到" : "還沒到")], [
        { label: "刪除", kind: "danger", onClick: () => { res.remove(r.id); shopReserveSheet(); } },
        { label: r.arrived ? "改回未到" : "到了", kind: "primary", onClick: () => { res.setArrived(r.id, !r.arrived); shopReserveSheet(); } },
      ]);
    } }, (r.arrived ? "✅ " : "📅 ") + (r.day === today ? "今天" : r.day.slice(5).replace("-", "/")) + " " + resLabel(r))) : [h("p", { class: "note" }, "還沒有訂位")]),
    h("h3", {}, "新增訂位"),
    name, h("div", { class: "row" }, h("div", { class: "label" }, "時間"), time), note,
    h("div", { class: "row" }, h("div", { class: "label" }, "哪一天"), pick([[0, "今天"], [1, "明天"], [2, "後天"]], 0, (v) => { day = Number(v); })),
    h("div", { class: "row" }, h("div", { class: "label" }, "幾位"), pick([1, 2, 3, 4, 5, 6, 8, 10].map((n) => [n, `${n}`]), 2, (v) => { size = Number(v); })),
  ], [{ label: "關閉" }, { label: "新增", kind: "primary", keepOpen: true, onClick: () => {
    const n = name.value.trim();
    if (!n) { toast("請輸入姓名"); return; }
    if (!/^\d{2}:\d{2}$/.test(time.value)) { toast("請選時間"); return; }
    res.add(n, dayKeyOf(Date.now() + day * 86400000), time.value, size, note.value);
    closeSheet(); toast("已新增"); shopReserveSheet();
  } }]);
}

/** 櫃台禁區（員工區）：在畫面上畫出不讓客人進去的格子 */
function shopZoneSheet() {
  const n = (settings.voiceShopZoneCells || "").split("").filter((x) => x === "1").length;
  sheet("🚫 櫃台禁區提醒", [
    h("p", { class: "note" }, "在畫面上把櫃台後面、倉庫門口等員工區塗起來。不是店員的人（店員要登記在人臉名單）走進去 2 秒：營業中說「不好意思，這裡是員工區喔，需要幫忙請找店員」，叮咚、推播給店員；打烊後推播「🚨 打烊後有人進入員工區」。人還在的話每分鐘再提醒一次。看的是人的身體中心點在哪一格。"),
    toggleRow("櫃台禁區提醒", null, !!settings.voiceShopZone, (v) => { settings.voiceShopZone = v; }),
    toggleRow("營業中用說的提醒客人", "關掉的話只叮咚、推播給店員", settings.voiceShopZoneSay !== false, (v) => { settings.voiceShopZoneSay = v; }),
    h("p", {}, n ? `已畫 ${n} 格` : "還沒畫禁區"),
  ], [{ label: "關閉" }, { label: "清除禁區", kind: "danger", onClick: () => { settings.voiceShopZoneCells = ""; toast("已清除"); } },
    { label: "畫禁區", kind: "primary", onClick: () => {
      let got = false;
      engine.zoneShotWanted = (c) => { got = true; zoneEditor(c); };
      setTimeout(() => { if (!got) { engine.zoneShotWanted = null; toast("拿不到畫面：請先打開商店模式、鏡頭開著", 3500); } }, 4000);
    } }]);
}

function zoneEditor(shot) {
  const cells = (settings.voiceShopZoneCells || "").length === ZONE_COLS * ZONE_ROWS ? settings.voiceShopZoneCells.split("") : Array(ZONE_COLS * ZONE_ROWS).fill("0");
  const cv = h("canvas", { style: "width:100%;height:auto;touch-action:none;border-radius:8px;display:block" });
  cv.width = shot.width; cv.height = shot.height;
  const g = cv.getContext("2d");
  const draw = () => {
    g.drawImage(shot, 0, 0);
    const cw = cv.width / ZONE_COLS, ch = cv.height / ZONE_ROWS;
    g.fillStyle = "#ff3b3088";
    cells.forEach((v, i) => { if (v === "1") g.fillRect((i % ZONE_COLS) * cw, Math.floor(i / ZONE_COLS) * ch, cw, ch); });
    g.strokeStyle = "#ffffffaa"; g.lineWidth = Math.max(1, cv.width / 400);
    g.beginPath();
    for (let k = 1; k < ZONE_COLS; k++) { g.moveTo(k * cw, 0); g.lineTo(k * cw, cv.height); }
    for (let r = 1; r < ZONE_ROWS; r++) { g.moveTo(0, r * ch); g.lineTo(cv.width, r * ch); }
    g.stroke();
  };
  let paintTo = "1", last = -1, down = false;
  const cellAt = (e) => {
    const b = cv.getBoundingClientRect();
    const k = Math.min(ZONE_COLS - 1, Math.max(0, Math.floor((e.clientX - b.left) / b.width * ZONE_COLS)));
    const r = Math.min(ZONE_ROWS - 1, Math.max(0, Math.floor((e.clientY - b.top) / b.height * ZONE_ROWS)));
    return r * ZONE_COLS + k;
  };
  cv.onpointerdown = (e) => { down = true; cv.setPointerCapture?.(e.pointerId); const i = cellAt(e); paintTo = cells[i] === "1" ? "0" : "1"; cells[i] = paintTo; last = i; draw(); };
  cv.onpointermove = (e) => { if (!down) return; const i = cellAt(e); if (i !== last) { cells[i] = paintTo; last = i; draw(); } };
  cv.onpointerup = cv.onpointercancel = () => { down = false; };
  draw();
  sheet("🚫 畫禁區", [h("p", { class: "note" }, "點格子（或用手指拖過去）塗紅色 = 員工區；再點一次取消。"), cv],
    [{ label: "取消" }, { label: "儲存", kind: "primary", onClick: () => {
      const s = cells.join(""), any = s.includes("1");
      settings.voiceShopZoneCells = any ? s : "";
      if (any) settings.voiceShopZone = true;
      toast(any ? "已儲存，櫃台禁區提醒已打開" : "已清除禁區");
    } }]);
}

/** 熟客名單：來過 2 次以上（或取了名字）的客人；點一下取名字或刪除 */
async function regularsSheet() {
  const c = engine.customers;
  await c.ready;
  const list = c.regulars();
  const fmt = (t) => new Date(t).toLocaleString("zh-TW", { month: "numeric", day: "numeric", hour: "2-digit", minute: "2-digit", hour12: false });
  listSheet(`🛎️ 熟客名單（${list.length} 位）`, list.length ? list.map((x) => ({
    label: labelOf(x) + (x.gender ? `（${x.gender}）` : ""),
    sub: `來了 ${x.visits} 次，上次 ${fmt(x.lastSeen)}` + (x.totalMs > 0 ? `，平均待 ${Math.max(1, Math.floor(x.totalMs / x.visits / 60000))} 分鐘` : "") + (x.note ? `　📝 ${x.note}` : "")
      + (x.birthday ? `　🎂 ${x.birthday.replace("-", "/")}` : "") + (settings.voiceShopStamp ? `　🎟️ ${stampsOf(x)}／${settings.voiceShopStampGoal || 10} 點` : ""),
    onClick: () => regularSheet(x),
  })) : [{ label: `（還沒有熟客，共記得 ${c.count()} 位客人）` }], [
    ...(c.count() ? [{ label: "全部刪除", kind: "danger", onClick: () => confirmSheet(`刪除所有客人的臉部特徵（${c.count()} 位）？`, "來客統計會留著。刪除後無法復原。", "刪除", () => { c.clearCustomers(); toast("已刪除"); }) }] : []),
    { label: "關閉" },
  ], h("p", { class: "note" }, `商店模式打開「認得熟客」時，客人的臉部特徵會自動記下來（不存照片），同一位客人隔 30 分鐘以上再來算來第二次，之後會說「歡迎再次光臨」；取了名字會叫名字（例如「王先生」）。全部加密存在這個瀏覽器，${KEEP_DAYS} 天沒來自動刪掉。看錯難免（長得像、戴口罩）。建議在店裡貼告示，告知有使用影像辨識。點一位可以取名字、寫備註或刪除。`));
}

function regularSheet(x) {
  const c = engine.customers;
  const name = h("input", { type: "text", placeholder: "例如：王先生、陳小姐（空白＝不叫名字）", maxlength: 12, value: x.name || "" });
  const note = h("input", { type: "text", placeholder: "例如：喜歡無糖、常買拿鐵、對花生過敏", maxlength: 100, value: x.note || "" });
  const bday = h("input", { type: "text", placeholder: "月/日，例如 12/25（空白＝不知道）", maxlength: 5, value: (x.birthday || "").replace("-", "/") });
  const stamps = h("input", { type: "number", min: 0, max: 99, style: "width:6em", value: String(stampsOf(x)) });
  sheet(labelOf(x), [h("p", {}, "名字"), name, h("p", {}, "📝 備註"), note,
    h("p", { class: "note" }, "備註會寫在熟客到店的推播裡（「推播寫客人名字」關掉時不寫）；這位客人在鏡頭前時，備註也會和問題一起送給雲端 AI，讓助理參考（不會直接念出來）。加密存在這個瀏覽器。"),
    h("p", {}, "🎂 生日"), bday,
    h("p", {}, `🎟️ 集點（現在幾點${settings.voiceShopStamp ? `，集滿 ${settings.voiceShopStampGoal || 10} 點` : "；來店集點沒開"}）`), stamps,
    x.rewards ? h("p", { class: "note" }, `已經兌換過 ${x.rewards} 次。`) : null], [
    { label: "刪除", kind: "danger", onClick: () => confirmSheet(`刪除${labelOf(x)}的臉部特徵？`, "刪除後無法復原。", "刪除", () => { c.remove(x.id); toast("已刪除"); regularsSheet(); }) },
    { label: "取消", onClick: regularsSheet },
    { label: "儲存", kind: "primary", onClick: () => {
      c.rename(x.id, name.value); c.setNote(x.id, note.value);
      const okB = c.setBirthday(x.id, bday.value) !== null;
      const n = parseInt(stamps.value, 10);
      if (Number.isFinite(n) && n !== stampsOf(x)) c.setStamps(x.id, n);
      toast(okB ? "已儲存" : "生日看不懂，請寫成 12/25"); regularsSheet();
    } },
  ]);
}

/** 店家資料：客人問助理（AI 回覆）就照這個回答 */
function shopInfoSheet() {
  const box = h("textarea", { rows: 8, maxlength: 2000, style: "width:100%;box-sizing:border-box",
    placeholder: "例如：\n營業時間 9:00～21:00，週一公休\n拿鐵 80 元、美式 60 元，今天第二杯半價\n廁所在店內最後面左手邊\nWi-Fi：shop-guest，密碼 12345678" });
  box.value = settings.voiceShopInfo || "";
  sheet("🏪 店家資料", [
    h("p", { class: "note" }, "寫下客人常問的事，客人問助理時就照這個回答；沒寫到的會說不確定、請問店員。要打開字幕和 AI 回覆。⚠️ 這些文字會和聽到的話一起送到雲端 AI（Groq／Gemini），只寫可以公開給客人的事。"),
    box,
  ], [{ label: "取消" }, { label: "儲存", kind: "primary", onClick: () => { settings.voiceShopInfo = box.value.slice(0, 2000); toast("已儲存"); } }]);
}

/** 排隊叫號：叫下一號、再叫一次、歸零 */
function shopQueueSheet() {
  const q = engine.queue;
  sheet("🎫 排隊叫號", [
    toggleRow("排隊叫號", "客人說「我要候位」「取號」→ 給號碼、說前面還有幾位；店員說「叫下一號」「再叫一次」→ 叮咚、念「請 15 號客人到櫃台」（念兩次，外國客人加念他的語言）。客人問「現在叫到幾號」也會回答。要打開字幕",
      !!settings.voiceShopQueue, (v) => { settings.voiceShopQueue = v; engine.queueChanged(); }),
    h("p", { class: "note" }, "現在：" + (q.called ? `叫到 ${q.called} 號，` : "還沒叫號，") + `發到 ${q.last} 號，還有 ${q.waiting} 位在等。每天從 1 號開始。`),
    h("p", { class: "note" }, "叫號要店員說：店員（登記的家人）要在鏡頭前，或聲紋認得出是店員；沒登記任何家人時誰說都可以。也可以把手勢設成「叫下一號」，或按下面的按鈕。"),
  ], [
    { label: "號碼歸零", kind: "danger", onClick: () => { q.reset(); engine.queueChanged(); toast("已歸零"); } },
    { label: "再叫一次", onClick: () => { speaker.unlock?.(); toast(engine.queueAgain()); shopQueueSheet(); } },
    { label: "叫下一號", kind: "primary", onClick: () => { speaker.unlock?.(); toast(engine.queueNext()); shopQueueSheet(); } },
  ]);
}

/** 店員打卡：今天、這個月（或上個月）的出勤 */
function staffClockSheet(monthOffset) {
  const sc = engine.staffClock;
  sc.saveIfDirty();
  const d = new Date(); d.setDate(1); d.setMonth(d.getMonth() - monthOffset);
  const ym = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}`;
  const rows = sc.monthDays(ym).reverse().map(([k, m]) => k.slice(5).replace("-", "/") + "  " + Object.entries(m).map(([n, [a, b]]) => `${n} ${hmOf(a)}～${hmOf(b)}`).join("，"));
  sheet("🕘 店員打卡", [
    h("p", { class: "note" }, "登記成「家人」的店員，每天第一次被認出＝上班，最後一次被認出＝下班（臉要被鏡頭認出來；中途離開不會扣掉）。只存在這個瀏覽器，留 100 天。打烊報告會附上當天出勤，月底最後一天附上整個月的總計。"),
    toggleRow("店員打卡", null, settings.voiceShopClock !== false, (v) => { settings.voiceShopClock = v; }),
    toggleRow("店員上班時推播", "例如「小美 08:55 到店」", !!settings.voiceShopClockPush, (v) => { settings.voiceShopClockPush = v; }),
    monthOffset === 0 ? h("h3", {}, "今天") : null,
    monthOffset === 0 ? h("p", {}, sc.dayText() || "今天還沒有人打卡") : null,
    h("h3", {}, `${ym} 總計`),
    h("p", {}, sc.monthText(ym)),
    rows.length ? h("pre", { style: "white-space:pre-wrap;font-size:13px;margin:4px 0" }, rows.join("\n")) : null,
  ], [
    { label: "全部刪除", kind: "danger", onClick: () => confirmSheet("刪除所有出勤紀錄？", "刪除後無法復原。", "刪除", () => { sc.clear(); toast("已刪除"); }) },
    { label: "推播總計", keepOpen: true, onClick: async () => {
      if (!settings.pushEnabled || !settings.pushTopic) { toast("請先打開推播、填好頻道"); return; }
      try { await push("🕘 出勤總計", sc.monthText(ym), "clock"); toast("已送出"); } catch (e) { toast("失敗：" + e.message); }
    } },
    { label: monthOffset === 0 ? "看上個月" : "看這個月", onClick: () => setTimeout(() => staffClockSheet(monthOffset === 0 ? 1 : 0), 0) },
    { label: "關閉" },
  ]);
}

/** 寵物入店提醒 */
function shopPetSheet() {
  const box = h("input", { maxlength: 100, style: "width:100%;box-sizing:border-box", placeholder: "您好，本店寵物請放在推車或籠子裡，謝謝配合" });
  box.value = settings.voiceShopPetText || "";
  sheet("🐾 寵物入店提醒", [
    toggleRow("寵物入店提醒", "看到狗或貓（登記過的自己家寵物不算）就說一句；同一隻 2 分鐘內不重複", !!settings.voiceShopPet, (v) => { settings.voiceShopPet = v; }),
    h("div", { class: "row" }, h("div", { class: "label" }, "要說什麼"),
      pick([["rule", "提醒規定"], ["welcome", "歡迎毛小孩"]], settings.voiceShopPetMode || "rule", (v) => { settings.voiceShopPetMode = v; })),
    h("p", {}, "自己寫要說的話（中文；空白用預設）"), box,
    h("p", { class: "note" }, "預設：提醒規定說「您好，本店寵物請放在推車或籠子裡，謝謝配合」；歡迎毛小孩說「哇，可愛的狗狗，歡迎光臨！」。外國客人用英日韓說。"),
    toggleRow("看到寵物時推播給店員", null, !!settings.voiceShopPetPush, (v) => { settings.voiceShopPetPush = v; }),
  ], [
    { label: "取消" },
    { label: "儲存", kind: "primary", onClick: () => { settings.voiceShopPetText = box.value.trim(); toast("已儲存"); } },
  ]);
}

/** 定時廣播：有客人時每隔幾分鐘念一句（每行一句，輪流） */
function shopAnnounceSheet() {
  const box = h("textarea", { rows: 6, maxlength: 1000, style: "width:100%;box-sizing:border-box",
    placeholder: "例如：\n今日特價：拿鐵第二杯半價\n加入會員，消費滿 500 送 50 元折價券\nWe have free Wi-Fi. Please ask our staff for the password." });
  box.value = settings.voiceShopAnnounceText || "";
  sheet("📢 定時廣播", [
    toggleRow("定時廣播", "有客人待了 20 秒以上才念，沒客人不念；打烊後不念", !!settings.voiceShopAnnounce, (v) => { settings.voiceShopAnnounce = v; }),
    h("div", { class: "row" }, h("div", { class: "label" }, "每隔多久念一句"),
      pick([[10, "10 分鐘"], [15, "15 分鐘"], [30, "30 分鐘"], [60, "1 小時"]], settings.voiceShopAnnounceMin || 30, (v) => { settings.voiceShopAnnounceMin = Number(v); })),
    h("p", {}, "要念的話，每行一句，輪流念（英日韓的句子會用那個語言的聲音念）"), box,
    h("p", { class: "note" }, "打烊前 10 分鐘提醒在「營業時間」裡設定。"),
  ], [
    { label: "試聽第一句", keepOpen: true, onClick: () => { const t = box.value.split("\n").map((s) => s.trim()).find(Boolean); if (t) { speaker.unlock?.(); speaker.say(t, false, true); } else toast("還沒有要念的話"); } },
    { label: "取消" },
    { label: "儲存", kind: "primary", onClick: () => { settings.voiceShopAnnounceText = box.value.slice(0, 1000); toast("已儲存"); } },
  ]);
}

/** 營業時間：打烊推播報告、打烊後變保全 */
function shopHoursSheet() {
  const open = h("input", { type: "time", value: (settings.voiceShopOpen || "09:00").padStart(5, "0") });
  const close = h("input", { type: "time", value: (settings.voiceShopClose || "21:00").padStart(5, "0") });
  const now = !settings.voiceShopHours ? "沒設定營業時間" : engine.shopClosed() ? "已打烊" : "營業中";
  sheet("🕘 營業時間", [
    toggleRow("設定營業時間", "營業時間以外不說歡迎光臨、不算來客", settings.voiceShopHours, (v) => { settings.voiceShopHours = v; settings.voiceShopHoursState = ""; }),
    h("p", {}, "開店時間"), open,
    h("p", {}, "打烊時間（營業到半夜就填 02:00）"), close,
    toggleRow("打烊時推播今日來客報告", "例如「12/21 來客 58 位（新客 21、回頭客 9），平均停留 12 分鐘；最忙 12～13 點」", settings.voiceShopReport !== false, (v) => { settings.voiceShopReport = v; }),
    toggleRow("📢 打烊前 10 分鐘提醒客人", "有客人時說「各位貴賓您好，本店將在 10 分鐘後打烊」（外國客人再用他的語言說一次）", settings.voiceShopLastCall !== false, (v) => { settings.voiceShopLastCall = v; }),
    toggleRow("打烊後自動變保全", "打烊時打開陌生人警報（推播通知），開店時關掉陌生人警報、恢復接待", settings.voiceShopGuard !== false, (v) => { settings.voiceShopGuard = v; }),
    h("p", { class: "note" }, "推播用「推播到家人手機（ntfy）」的頻道，要先打開。這個網頁要一直開著才會切換。現在：" + now),
  ], [
    { label: "測試報告", onClick: async () => { try { toast("已送出（" + await push("📊 今日來客報告（測試）", engine.customers.report(Date.now()), "bar_chart") + "）"); } catch (e) { toast("失敗：" + e.message); } } },
    { label: "關閉" },
    { label: "儲存", kind: "primary", onClick: () => {
      if (!open.value || !close.value) { toast("請填開店和打烊時間"); return; }
      settings.voiceShopOpen = open.value; settings.voiceShopClose = close.value; settings.voiceShopHoursState = ""; toast("已儲存");
    } },
  ]);
}

/** 來客統計：今天每小時、新客／回頭客、平均停留、最近 7 天 */
async function shopStatsSheet() {
  const c = engine.customers;
  await c.ready;
  const d = c.today();
  const bar = (n, max) => "▇".repeat(Math.ceil(n * 12 / Math.max(max, 1)));
  const max = Math.max(...d.hours);
  const hours = d.hours.map((n, hr) => [hr, n]).filter(([, n]) => n > 0);
  const days = c.lastDays(7), max7 = Math.max(...days.map(([, x]) => dayTotal(x)));
  const week = engine.weekText(engine.lastWeekStart());
  const pre = (lines) => h("pre", { style: "font-family:inherit;white-space:pre-wrap;margin:4px 0;line-height:1.6" }, lines.join("\n"));
  sheet("📊 來客統計", [
    h("p", { class: "note" }, `商店模式打開時自動統計：畫面上的人變多就算來客（看不到臉的也算，店員不算）；新客／回頭客、停留時間要打開「認得熟客」，看得到臉的才算。只存在這個瀏覽器，留 ${KEEP_DAYS} 天。`),
    h("h3", {}, "今天"),
    h("p", {}, c.summary()),
    hours.length ? pre(hours.map(([hr, n]) => `${String(hr).padStart(2, "0")} 點  ${bar(n, max)} ${n}`)) : h("p", { class: "note" }, "今天還沒有客人。"),
    h("h3", {}, "最近 7 天"),
    pre(days.map(([k, x]) => `${k.slice(5).replace("-", "/")}  ${bar(dayTotal(x), max7)} ${dayTotal(x)}` + (x.newCount + x.returning ? `（新 ${x.newCount}、回頭 ${x.returning}）` : ""))),
    satText(d.good, d.ok, d.bad) ? h("p", {}, "今天" + satText(d.good, d.ok, d.bad)) : null,
    h("h3", {}, "📈 上週報告"),
    pre(week.split("\n")),
    toggleRow("每週一推播上週報告", "星期一早上 8 點以後推播到店員手機（用「推播到家人手機」的頻道）", settings.voiceShopWeekly !== false, (v) => { settings.voiceShopWeekly = v; }),
  ], [
    { label: "推播上週報告", keepOpen: true, onClick: async () => {
      if (!settings.pushEnabled || !settings.pushTopic) { toast("請先打開推播、填好頻道"); return; }
      try { await push("📈 上週營業報告", week, "chart_with_upwards_trend"); toast("已送出"); } catch (e) { toast("失敗：" + e.message); }
    } },
    { label: "🔥 人潮熱區圖", onClick: () => heatmapSheet(1) },
    { label: "清除統計", kind: "danger", onClick: () => confirmSheet("清除來客統計？", "刪除後無法復原。", "刪除", () => { c.clearStats(); toast("已刪除"); }) },
    { label: "關閉" },
  ]);
}

/** 人潮熱區圖：客人在畫面哪裡停留比較久（今天、7 天、30 天） */
async function heatmapSheet(days) {
  const hm = engine.heatmap;
  hm.saveIfDirty();
  const g = hm.grid(days);
  const img = await hm.render(g);
  img.style.cssText = "width:100%;height:auto;border-radius:8px;margin:6px 0";
  sheet(`🔥 人潮熱區圖（${days === 1 ? "今天" : `最近 ${days} 天`}）`, [
    img,
    h("p", {}, hm.describe(g)),
    h("p", { class: "note" }, `紅色＝客人待最久的地方，藍色＝很少人。只算客人（認出是店員的不算），營業時間內記錄。背景是沒有人的時候拍的畫面（不會拍到客人），10 分鐘更新一次；鏡頭移動過，舊的資料位置就不準了，可以清除重來。全部只存在這個瀏覽器，留 ${HEAT_KEEP_DAYS} 天。`),
    toggleRow("記錄人潮熱區", null, settings.voiceShopHeat !== false, (v) => { settings.voiceShopHeat = v; }),
    h("div", { class: "buttons" }, ...[[1, "今天"], [7, "7 天"], [30, "30 天"]].map(([d, l]) => h("button", { class: "btn", onclick: () => heatmapSheet(d) }, l))),
  ], [
    { label: "清除", kind: "danger", onClick: () => confirmSheet("清除人潮熱區圖？", "熱區資料和背景畫面都會刪除，無法復原。", "刪除", () => { hm.clear(); toast("已刪除"); }) },
    { label: "關閉" },
  ]);
}

/** 迎賓看板設定 */
function signSheet() {
  const inp = (key, placeholder, max) => { const e = h("input", { type: "text", placeholder, maxlength: max }); e.value = settings[key] || ""; return e; };
  const name = inp("signName", "例如：小鸚咖啡", 30), wifi = inp("signWifi", "例如：shop-guest", 32), pass = inp("signWifiPass", "", 63);
  const url = inp("signUrl", "https://", 300), urlLabel = inp("signUrlLabel", "例如：掃描看菜單", 20);
  const text = h("textarea", { rows: 3, maxlength: 1000, style: "width:100%;box-sizing:border-box", placeholder: "例如：\n今日特價：拿鐵第二杯半價\n加入會員送 50 元折價券" });
  text.value = settings.signText || "";
  const save = () => Object.assign(settings, { signName: name.value.trim(), signText: text.value, signWifi: wifi.value.trim(), signWifiPass: pass.value, signUrl: url.value.trim(), signUrlLabel: urlLabel.value.trim() });
  sheet("🖥️ 迎賓看板", [
    h("p", { class: "note" }, "整個畫面變成店門口的看板：大字「歡迎光臨」（中英日韓輪流；聽到客人說外語就用他的語言）、店名、輪播的字、Wi-Fi 和 QR Code、時間、叫號。鏡頭和辨識在後面照常跑（歡迎光臨、熟客、警報都照舊）。建議用平板，放在門口客人看得到、鏡頭對著門口的地方。要先按「開始」打開鏡頭。左上角「✕」或 Esc 離開。"),
    h("p", {}, "店名（大字顯示在最上面）"), name,
    h("p", {}, "輪流顯示的字（每行一句，6 秒換一句；空白就用「定時廣播」的句子）"), text,
    h("p", {}, "Wi-Fi 名稱（空白＝不顯示）"), wifi,
    h("p", {}, "Wi-Fi 密碼（會顯示在看板上，客人掃 QR Code 直接連線）"), pass,
    h("p", {}, "QR Code 網址（菜單、LINE、粉絲專頁…；空白＝不顯示）"), url,
    h("p", {}, "QR Code 下面的字"), urlLabel,
    toggleRow("沒人時變暗", "1 分鐘沒看到人就蓋暗（瀏覽器不能調螢幕亮度）；有人靠近馬上亮起來", settings.signDim !== false, (v) => { settings.signDim = v; }),
  ], [
    { label: "取消" },
    { label: "儲存", onClick: () => { save(); toast("已儲存"); } },
    { label: "儲存並打開看板", kind: "primary", onClick: async () => { save(); if (!running) toast("鏡頭還沒開：看板會顯示，但不會偵測有沒有人"); await sign.show(); } },
  ]);
}

/** 助理的記憶：每個家人各自一份，只存在這個瀏覽器 */
function memorySheet() {
  const people = personMemory.people();
  const items = [];
  for (const p of people) {
    personMemory.get(p).forEach((x, i) => items.push({
      label: `${p}：${x.text}`, sub: new Date(x.time).toLocaleString("zh-TW", { month: "numeric", day: "numeric", hour: "2-digit", minute: "2-digit", hour12: false }) + "　點一下刪除",
      onClick: () => confirmSheet(`刪除記憶「${x.text}」？`, "刪除後無法復原。", "刪除", () => { personMemory.remove(p, i); toast("已刪除"); memorySheet(); }),
    }));
  }
  if (!items.length) items.push({ label: "（還沒有記住任何事）" });
  listSheet("🧠 助理的記憶", items, [
    ...people.map((p) => ({ label: `忘掉${p}的全部`, kind: "danger", onClick: () => confirmSheet(`刪除${p}的全部記憶？`, "刪除後無法復原。", "刪除", () => { personMemory.clear(p); toast("已刪除"); memorySheet(); }) })),
    { label: "關閉" },
  ], h("p", { class: "note" }, "家人站在鏡頭前（或聽聲音認得出是誰）時，跟助理說「記住我喜歡喝無糖咖啡」「記起來我每天八點吃藥」它就會記住；之後問「我喜歡喝什麼」會照記憶回答。說「忘掉咖啡的事」「忘掉全部」可以刪。記憶只存在這個瀏覽器；只有那個人在鏡頭前時才把他的記憶送給雲端 AI。「回到預設值」不會刪記憶。"));
}

function faceList() {
  const names = engine.faceDb.names();
  listSheet(`人臉名單（${names.length} 人）`, names.length ? names.map((n) => ({
    label: n, onClick: () => confirmSheet(`刪除「${n}」的臉部特徵、聲紋和助理對他的記憶？`, "刪除後無法復原。", "刪除", async () => { await engine.faceDb.remove(n); personMemory.clear(n); voicePrints.clear(n); engine.syncVoiceprint(); toast("已刪除"); }),
  })) : [{ label: "（尚未登記任何人）" }], [
    { label: "全部刪除", kind: "danger", onClick: () => confirmSheet("刪除所有人的臉部特徵？", "刪除後無法復原。", "刪除", async () => { await engine.faceDb.clear(); toast("已刪除"); }) },
    { label: "新增", kind: "primary", onClick: enrollFace },
    { label: "關閉" },
  ]);
}

function enrollFace() {
  const name = h("input", { type: "text", placeholder: "名字", maxlength: 20 });
  const consent = h("input", { type: "checkbox" });
  sheet("登記人臉", [
    name,
    h("label", { class: "check" }, consent, h("span", {}, "此人已同意登記臉部特徵。（只存特徵數字、不存照片；加密存在這台裝置；可隨時刪除）")),
    h("p", { class: "note" }, "讓要登記的人正對鏡頭，畫面中只能有他一張臉。可用「翻轉」自己登記。"),
  ], [{ label: "取消" }, { label: "開始登記", kind: "primary", keepOpen: true, onClick: () => {
    const n = name.value.trim();
    if (!n) { toast("請輸入名字"); return; }
    if (!consent.checked) { toast("需要本人同意才能登記"); return; }
    closeSheet();
    if (!settings.faces) setFeature("faces", true);
    engine.pendingFaceEnroll = n;
    enrollStatus(`登記「${n}」：準備中…`, false);
  } }]);
}

function petList() {
  const keys = engine.petDb.names();
  listSheet(`寵物名單（${keys.length} 隻）`, keys.length ? keys.map((k) => ({
    label: `${NAMES[petSpecies(k)]}：${petName(k)}`,
    onClick: () => confirmSheet(`刪除「${petName(k)}」？`, "刪除後無法復原。", "刪除", async () => { await engine.petDb.remove(k); toast("已刪除"); }),
  })) : [{ label: "（尚未登記任何寵物）" }], [
    { label: "全部刪除", kind: "danger", onClick: () => confirmSheet("刪除所有寵物？", "刪除後無法復原。", "刪除", async () => { await engine.petDb.clear(); toast("已刪除"); }) },
    { label: "新增", kind: "primary", onClick: enrollPet },
    { label: "關閉" },
  ]);
}

function enrollPet() {
  const name = h("input", { type: "text", placeholder: "寵物名字", maxlength: 20 });
  const kind = h("select", {}, h("option", { value: CAT }, "貓"), h("option", { value: DOG }, "狗"));
  sheet("登記寵物", [name, kind,
    h("p", { class: "note" }, "讓寵物出現在畫面中（只能有一隻同種的），慢慢從不同角度拍，會自動收集 8 張。")],
  [{ label: "取消" }, { label: "開始登記", kind: "primary", keepOpen: true, onClick: () => {
    const n = name.value.trim();
    if (!n) { toast("請輸入名字"); return; }
    closeSheet();
    if (!settings.pets) setFeature("pets", true);
    const cls = parseInt(kind.value, 10);
    engine.pendingPetEnroll = { cls, name: n };
    enrollStatus(`登記${NAMES[cls]}「${n}」：準備中…`, false);
  } }]);
}

function customItems() {
  if (!Vocab.names.length) { sheet("自訂物品", h("p", {}, "詞彙表沒有載入")); return; }
  const sel = new Set(Vocab.selected());
  const boxes = Vocab.names.map((n, i) => {
    const cb = h("input", { type: "checkbox", checked: sel.has(i), onchange: (e) => {
      if (e.target.checked && sel.size >= Vocab.MAX_SELECTED) { e.target.checked = false; toast(`最多 ${Vocab.MAX_SELECTED} 種`); return; }
      e.target.checked ? sel.add(i) : sel.delete(i);
    } });
    return h("label", { class: "check" }, cb, h("span", {}, `${n}（${Vocab.prompts[i]}）`));
  });
  sheet(`自訂物品：最多選 ${Vocab.MAX_SELECTED} 種`, [
    h("p", { class: "note" }, "準確度看東西而定：眼鏡、帽子、枕頭、平板比較準；手錶、筆、耳機、襪子這類小東西常常認不出來。"),
    ...boxes,
  ], [{ label: "取消" }, { label: "儲存", kind: "primary", onClick: () => {
    Vocab.setSelected([...sel]);
    engine.customItemsChanged = true;
    toast(settings.customItems ? `已儲存，偵測 ${sel.size} 種` : "已儲存（自訂物品偵測目前關閉，可在設定打開）");
  } }]);
}

// ---------------- 找東西 ----------------
$("btnFind").addEventListener("click", async () => {
  const all = engine.memory.all();
  const urls = [];
  const rows = await Promise.all(all.map(async (s) => {
    const b = await engine.memory.thumb(s.key);
    const url = b ? URL.createObjectURL(b) : "";
    if (url) urls.push(url);
    return h("div", { class: "sighting" }, h("img", { src: url, alt: "" }),
      h("div", {}, h("div", {}, labelName(s.cls)), h("div", { class: "note" }, `${ago(s.time)}${s.location ? " · " + s.location : ""}`)));
  }));
  sheet("找東西：最後看到的位置", [
    settings.memory ? null : h("p", { class: "note" }, "「找東西記錄」目前關閉（設定 → 功能開關）。"),
    rows.length ? rows : h("p", {}, "（還沒有紀錄）"),
  ], [
    { label: "清除紀錄", kind: "danger", onClick: () => confirmSheet("清除所有找東西的紀錄？", "刪除後無法復原。", "清除", async () => { await engine.memory.clear(); toast("已清除"); }) },
    { label: "開始找…", kind: "primary", onClick: chooseSearch },
    { label: "關閉" },
  ], () => urls.forEach((u) => URL.revokeObjectURL(u)));
});

function chooseSearch() {
  const list = [...FINDABLE].map((c) => ({ cls: c, name: NAMES[c] }));
  for (const i of Vocab.selected()) list.push({ cls: Vocab.BASE + i, name: Vocab.names[i] });
  listSheet("要找什麼？", list.map((x) => ({ label: x.name, onClick: () => { engine.searchCls = x.cls; showSearch(x.cls); } })), [{ label: "取消" }]);
}

// ---------------- 翻轉 ----------------
$("btnFlip").addEventListener("click", async () => toast(await engine.camera.flip()));

// ---------------- 縮放手勢（兩指捏合、點兩下回到 1×）----------------
{
  const stage = $("stage");
  const pts = new Map();
  let d0 = 0, z0 = 1, lastTap = 0;
  stage.addEventListener("pointerdown", (e) => {
    pts.set(e.pointerId, [e.clientX, e.clientY]);
    if (pts.size === 2) { const [a, b] = [...pts.values()]; d0 = Math.hypot(a[0] - b[0], a[1] - b[1]); z0 = cam.zoom; }
    if (pts.size === 1) {
      const now = performance.now();
      if (now - lastTap < 300) applyZoom(1);
      lastTap = now;
    }
  });
  stage.addEventListener("pointermove", (e) => {
    if (!pts.has(e.pointerId)) return;
    pts.set(e.pointerId, [e.clientX, e.clientY]);
    if (pts.size === 2 && d0 > 0) { const [a, b] = [...pts.values()]; applyZoom(z0 * Math.hypot(a[0] - b[0], a[1] - b[1]) / d0); }
  });
  const up = (e) => { pts.delete(e.pointerId); if (pts.size < 2) d0 = 0; };
  stage.addEventListener("pointerup", up);
  stage.addEventListener("pointercancel", up);
}

// ---------------- 設定 ----------------
$("btnSettings").addEventListener("click", showSettings);

function showSettings() {
  const tg = (key, label, sub, onChange) => toggleRow(label, sub, settings[key], (v) => { settings[key] = v; onChange?.(v); });
  const feat = (key, label, sub) => toggleRow(label, sub, settings[key], (v) => setFeature(key, v));
  const bench = JSON.parse(localStorage.getItem("benchmark") || "null");
  const det = engine.detector;
  const benchTable = bench ? h("table", { class: "bench" }, bench.results.map((r) => h("tr", {},
    h("td", {}, (det && r.ep === det.ep ? "✅ " : "") + r.label),
    h("td", {}, r.error ? "無法使用" : `${r.ms.toFixed(1)} ms`),
    h("td", { class: "note" }, r.error ? r.error.slice(0, 60) : r.ok ? `差 ${r.diff.toFixed(2)}` : `結果不對（差 ${r.diff.toFixed(1)}）`)))) : h("p", { class: "note" }, "還沒測速");

  const server = h("input", { type: "url", value: settings.pushServer, onchange: (e) => { settings.pushServer = e.target.value.trim().replace(/\/+$/, ""); } });
  const topic = h("input", { type: "text", value: settings.pushTopic, onchange: (e) => { settings.pushTopic = e.target.value.trim(); } });
  const loc = h("input", { type: "text", value: settings.location, placeholder: "例如：客廳", onchange: (e) => { settings.location = e.target.value.trim(); } });
  const res = h("select", { style: "width:auto;max-width:60%", onchange: (e) => { settings.maxWidth = parseInt(e.target.value, 10); } },
    [480, 640, 960].map((w) => h("option", { value: w, selected: settings.maxWidth === w }, `${w}${w === 640 ? "（標準）" : w === 480 ? "（最快）" : "（遠處較準）"}`)));

  sheet("設定", [
    h("h3", {}, "功能開關（跑不動可以關掉）"),
    h("p", { class: "note" }, "關掉的功能不會下載、不會執行。畫面太慢時上方會出現提示，點一下就關閉最耗時的功能。"),
    feat("objects", "物體偵測（顯示 80 種物品的框）", "關掉時仍會在背景偵測「人／貓狗」，給人臉和寵物用"),
    feat("faces", "人臉辨識（家人／陌生人）", "下載約 20 MB"),
    feat("pets", "寵物個體辨識", "下載約 4 MB"),
    feat("customItems", "自訂物品（鑰匙、眼鏡…）", "下載約 20 MB；比主模型慢約 3 倍，每 4 幀才跑一次"),
    feat("gestures", "手勢控制", "下載約 8 MB"),
    feat("memory", "找東西記錄（記住東西最後出現的位置）"),

    h("h3", {}, "硬體與速度"),
    h("p", {}, `目前：${det ? det.label : "尚未載入"}`),
    benchTable,
    h("div", { class: "buttons" }, h("button", { class: "btn primary", onclick: () => { closeSheet(); engine.requestBenchmark = true; settings.autoTuned = false; } }, "重新測速")),
    h("div", { class: "row" }, h("div", { class: "label" }, "辨識解析度"), res),
    tg("powerSave", "省電模式（最多 15 fps，自訂物品每 8 幀）"),
    tg("idleSlowdown", "閒置降速（5 秒沒看到東西就降到 5 fps）"),
    tg("showStats", "顯示速度統計", null, (v) => { if (!v) $("stats").textContent = ""; }),

    h("h3", {}, "警報"),
    tg("strangerAlert", "陌生人出現時警報"),
    tg("dangerAlert", "偵測到刀、剪刀時警報"),
    caps.vibrate ? tg("vibrate", "震動") : toggleRow("震動", caps.isIOS ? "iPhone 的瀏覽器不支援震動" : "這個瀏覽器不支援震動", false, () => {}, true),
    tg("sound", "聲音"),
    tg("strangerPhoto", "陌生人出現時拍照存證", "存在這個 App 裡（錄影 → 查看錄影與照片），不會上傳"),

    h("h3", {}, "推播到家人手機（ntfy）"),
    tg("pushEnabled", "開啟推播（只傳文字，不傳照片）"),
    h("p", { class: "note" }, "家人在手機安裝「ntfy」App，訂閱下面的頻道名稱即可。頻道名稱等於密碼，請勿外流。使用公開伺服器 ntfy.sh 時，訊息會經過它的伺服器；也可以填自己架設的伺服器。"),
    h("p", {}, "伺服器"), server, h("p", {}, "頻道名稱"), topic,
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: async () => {
      try { toast("已送出（" + await push("VisionApp 測試", "這是測試通知，收到代表設定成功。") + "）"); } catch (e) { toast("失敗：" + e.message); }
    } }, "傳送測試通知")),

    h("h3", {}, "📺 遠端觀看"),
    toggleRow("分享畫面給遠端手機", "另一台手機用瀏覽器打開連結（或輸入配對碼）就能即時看這個鏡頭；點對點加密、不錄影。有人在看時右上角會顯示「👁️ 遠端觀看中」。📞 對講：看的人按住「說話」，聲音從這台裝置的喇叭播出來（右上角顯示「🎙️ 遠端說話中」）",
      settings.shareOn, (v) => { settings.shareOn = v; syncShare(); }),
    toggleRow("　🎤 也送這台裝置的聲音（店裡的聲音）", "打開後看的人也聽得到店裡的聲音，可以和客人對話。⚠️ 會傳送店裡的談話，請在店裡告知。改了之後，看的人要重新連線才生效",
      !!settings.shareAudio, (v) => { settings.shareAudio = v; syncShare(); }),
    h("p", { class: "note" }, `配對碼：${shareCode()}（等於密碼，只給信任的人）。連線資訊經過「推播到家人手機」設定的 ntfy 伺服器（加密，看不到畫面）。網頁版只能分享一個鏡頭；兩邊都用行動網路時可能連不上，其中一邊連 Wi-Fi 比較穩。這個網頁要開著才能看。`),
    h("div", { class: "buttons" },
      h("button", { class: "btn", onclick: async () => {
        const url = viewUrl(shareCode());
        if (navigator.share) navigator.share({ title: "遠端觀看", url }).catch(() => {});
        else { await navigator.clipboard?.writeText(url).catch(() => {}); toast("已複製連結：" + url); }
      } }, "分享觀看連結"),
      h("button", { class: "btn", onclick: () => confirmSheet("換一組配對碼？", "舊的連結和配對碼就不能看了，正在看的人也會斷線。", "換", () => { settings.shareCode = newCode(); syncShare(); toast("已換成：" + settings.shareCode); }, "primary") }, "換配對碼")),

    h("h3", {}, "語音播報"),
    tg("voice", "語音播報"),
    tg("voiceFamily", "家人出現時打招呼（同一人 10 分鐘一次）"),
    tg("voiceShop", "🛎️ 商店模式：客人來說「歡迎光臨」、離開說「謝謝光臨」",
      "畫面上的人變多（維持 1 秒）說歡迎光臨，變少（維持 3 秒）說謝謝光臨；臉被認出是登記家人（店員）的不算客人。語音播報關著也會說。鏡頭對著門口效果最好",
      () => { engine.shop.reset(); engine.queueChanged(); }),
    tg("voiceShopGender", "　分辨先生／小姐（「先生您好」「小姐您好」）", "用畫面在這台裝置上判斷，不上傳；不確定時只說「您好」。看錯難免，介意可以關掉"),
    tg("voiceShopCare", "　主動關心客人", "客人待了 1 分鐘問「請問需要幫忙嗎」（每位客人一次）"),
    tg("voiceShopRegulars", "　認得熟客（記住客人的臉）", "再來的客人說「歡迎再次光臨」，取了名字會叫名字。只存臉部特徵、不存照片，加密存在這個瀏覽器，90 天沒來自動刪掉；建議在店裡貼告示"),
    tg("voiceShopNotify", "　⭐ 熟客來店推播給店員", "用下面「推播到家人手機（ntfy）」的頻道（要先打開推播）；店員手機裝 ntfy 訂閱同一個頻道。每位熟客每次來店通知一次"),
    h("div", { class: "row" }, h("div", { class: "label" }, "　來幾次以上要通知", h("span", { class: "sub" }, "取了名字的一律通知")),
      pick([[2, "2 次"], [3, "3 次"], [5, "5 次"], [10, "10 次"]], settings.voiceShopNotifyVisits || 3, (v) => { settings.voiceShopNotifyVisits = Number(v); })),
    tg("voiceShopNotifyName", "　推播寫客人名字", "關掉只寫「客人 #12」：名字不經過推播伺服器（公開的 ntfy.sh）"),
    tg("voiceShopChime", "　🔔 熟客來店時門口「叮咚」", "這台裝置發出門鈴聲提醒附近的店員（不說是誰）"),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: playChime }, "試聽叮咚"), h("button", { class: "btn", onclick: async () => {
      if (!settings.pushEnabled || !settings.pushTopic) { toast("請先在下面「推播到家人手機」打開推播"); return; }
      try { toast("已送出（" + await push("⭐ 熟客到店", "王先生 到店（第 5 次來，上次 12/3，平均待 15 分鐘）（測試）", "star") + "）"); } catch (e) { toast("失敗：" + e.message); }
    } }, "測試熟客推播")),
    tg("voiceShopForeign", "　🌏 外語接待（英語、日語、韓語）", "聽到客人說英語、日語、韓語，就用同樣的語言說謝謝光臨、主動關心、叫店員；AI 助理也用那個語言回答；熟客下次來直接用他的語言歡迎。要打開字幕。外語用 Gemini 雲端聲音最自然；沒開就用瀏覽器那個語言的聲音"),
    tg("voiceShopWelcomeEn", "　歡迎時加說英文「Welcome!」", "中文歡迎之後再說一句英文（外國客人多的店）"),
    tg("voiceShopCallStaff", "　🙋 客人可以叫店員", "客人說「找店員」「結帳」「有人在嗎」→ 門口叮咚＋推播給店員。要打開字幕；開了 AI 回覆由 AI 判斷，沒開就聽這些詞"),
    tg("voiceShopLeftBehind", "　🧳 客人忘了東西提醒", "客人都離開時，畫面上多了客人來之前沒有的手機、包包、雨傘、筆電…（錢包、鑰匙、眼鏡要在「自訂物品」選了才認得）→ 說「您的手機好像忘了拿喔」、叮咚、推播給店員。店裡本來就放著的東西不算；鏡頭要看得到桌面、櫃台"),
    tg("voiceShopNoStaff", "　🙋 櫃台沒人提醒", "有客人、但一段時間沒看到店員（要把店員登記成「家人」，臉要被認出來）→ 跟客人說「請稍等，店員馬上就來」、叮咚、推播給店員。沒登記任何家人時不提醒"),
    h("div", { class: "row" }, h("div", { class: "label" }, "　客人等多久沒看到店員就提醒"),
      pick([[30, "30 秒"], [60, "1 分鐘"], [120, "2 分鐘"], [300, "5 分鐘"]], settings.voiceShopNoStaffSec || 60, (v) => { settings.voiceShopNoStaffSec = Number(v); })),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: shopInfoSheet }, "🏪 店家資料（客人問答）"), h("button", { class: "btn", onclick: shopHoursSheet }, "🕘 營業時間")),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: shopAnnounceSheet }, "📢 定時廣播"), h("button", { class: "btn", onclick: shopQueueSheet }, "🎫 排隊叫號")),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: signSheet }, "🖥️ 迎賓看板"), h("button", { class: "btn", onclick: () => heatmapSheet(1) }, "🔥 人潮熱區圖")),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: () => staffClockSheet(0) }, "🕘 店員打卡"), h("button", { class: "btn", onclick: shopPetSheet }, "🐾 寵物入店提醒")),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: shopSurveySheet }, "😊 滿意度調查"), h("button", { class: "btn", onclick: shopStampSheet }, "🎂 生日・🎁 集點")),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: shopReserveSheet }, "📅 訂位接待"), h("button", { class: "btn", onclick: shopHolidaySheet }, "🎊 節日問候")),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: shopZoneSheet }, "🚫 櫃台禁區"), h("button", { class: "btn", onclick: shopReviewSheet }, "⭐ 邀請留評論")),
    h("div", { class: "row" }, h("div", { class: "label" }, "　🈵 客滿提醒", h("span", { class: "sub" }, "畫面上的客人超過幾位，新來的客人就說「不好意思，目前客滿」（開了排隊叫號會請他取號），並推播給店員（10 分鐘一次）。只算鏡頭看得到的人")),
      pick([[0, "不限"], [5, "5 位"], [10, "10 位"], [20, "20 位"], [30, "30 位"]], +settings.voiceShopCapacity || 0, (v) => { settings.voiceShopCapacity = Number(v); })),
    tg("voiceShopLoiter", "　👀 徘徊提醒", "同一個地方一直有人（不是店員）超過設定的時間 → 推播給店員；營業中會親切地說「您好，需要幫忙嗎？歡迎進來看看」。適合鏡頭對著門口、騎樓、櫃台外；店裡有座位、客人會坐很久的不適合（會一直提醒）"),
    h("div", { class: "row" }, h("div", { class: "label" }, "　待多久算徘徊"),
      pick([[2, "2 分鐘"], [5, "5 分鐘"], [10, "10 分鐘"], [20, "20 分鐘"]], settings.voiceShopLoiterMin || 5, (v) => { settings.voiceShopLoiterMin = Number(v); })),
    tg("voiceShopLoiterSay", "　徘徊時開口招呼", "營業中說「您好，需要幫忙嗎？歡迎進來看看」（打烊後只推播）"),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: regularsSheet }, "🛎️ 熟客名單"), h("button", { class: "btn", onclick: shopStatsSheet }, "📊 來客統計")),
    tg("voicePets", "登記的寵物出現時唸名字"),
    tg("voiceAlerts", "警報、找到東西時唸出來"),
    voiceRows(),
    h("p", { class: "note" }, "語音引擎：" + speaker.status),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: () => speaker.say("你好，我是台灣的聲音，今天天氣很好", true, true) }, "試聽")),
    tg("voiceCloud", "☁️ Gemini 雲端聲音（比較自然）", "用 Google Gemini 念，語氣像真人；英日韓也能念。要網路，第一次念一句約 1～2 秒（常說的句子會存在這台裝置，第二次馬上念）。⚠️ 念的文字（包括家人、熟客的名字）會送到 Google。連不上或額度用完時自動改用瀏覽器的聲音；警報一律用瀏覽器的聲音",
      (v) => { cloudVoice.resetError(); if (v) cloudVoice.unlock(); }),
    h("div", { class: "row" }, h("div", { class: "label" }, "　雲端聲音"),
      pick(Object.entries(CLOUD_VOICES), settings.voiceCloudName || "Kore", (v) => { settings.voiceCloudName = v; })),
    cloudVoice.lastError ? h("p", { class: "note" }, `　上次雲端聲音失敗：${cloudVoice.lastError}（10 分鐘內先用瀏覽器的聲音）`) : null,
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: () => {
      if (!settings.voiceCloud) { toast("請先打開 Gemini 雲端聲音"); return; }
      cloudVoice.unlock(); cloudVoice.resetError(); speaker.say(`${timeWord()}，歡迎光臨，今天想找點什麼呢？`, false, true);
    } }, "試聽雲端聲音")),

    h("h3", {}, "手勢控制"),
    tg("gestureFamilyOnly", "只接受登記的家人比手勢"),
    tg("gesturePinchZoom", "🤏 捏合連續縮放"),
    tg("gestureSwapHands", "左右手對調（左右手認反時打開）"),
    h("div", { class: "buttons" }, h("button", { class: "btn", onclick: gestureMap }, "設定手勢動作")),

    h("h3", {}, "聲音辨識"),
    caps.mic ? soundToggle() : toggleRow("聽聲音（麥克風）", "這個瀏覽器不能使用麥克風", false, () => {}, true),
    h("p", { class: "note" }, "聲音只在這台裝置的記憶體裡即時分析：不錄音、不存檔、不上傳；沒打開下面的「說話字幕」時不辨識說話內容（只知道「有人說話」）。第一次打開要下載約 27 MB。"),
    tg("soundShow", "畫面上顯示聽到的聲音", null, (v) => { if (!v) $("soundLabel").hidden = true; }),
    caps.captions ? captionToggle() : toggleRow("說話字幕（語音轉文字）", caps.isIOS
      ? "iPhone／iPad 記憶體不夠跑這個模型（約 240 MB），請用 Android App 或電腦"
      : "這個瀏覽器不支援", false, () => {}, true),
    caps.captions ? parrotToggle() : null,
    caps.captions ? aiReplyRows() : null,
    h("p", { class: "note" }, "字幕也是在這台裝置上辨識（中文、英文、粵語、日文、韓文），聲音不上傳；文字只顯示在畫面上，不存檔、不寫進錄影記錄、不推播。要先打開「聽聲音」。請尊重別人的談話隱私：未經同意監聽他人的對話可能違法。"),
    engine.caption.error ? h("p", { class: "note" }, "⚠️ 字幕：" + engine.caption.error) : null,
    caps.voiceprint ? toggleRow("🎙️ 聽聲音認出是誰在說話（聲紋）",
      `家人單獨在鏡頭前、被認出時說的話會學他的聲音；學幾句之後，不在鏡頭前也認得出是爸爸還是媽媽說的（有開字幕會寫「爸爸：…」，沒開字幕${caps.isIOS ? "（iPhone／iPad）" : ""}會顯示「🎙️ 爸爸在說話」）。要打開「聽聲音」。全部在這台裝置上，聲音和聲紋都不上傳；第一次用會下載約 ${SPEAKER_MB} MB`,
      settings.voicePrint, (v) => {
        engine.setToggle("voicePrint", v);
        if (v && !engine.sound.running) toast("打開「聽聲音」並按「開始」之後就會啟動");
      }) : null,
    engine.caption.spkError ? h("p", { class: "note" }, "⚠️ 聲紋：" + engine.caption.spkError) : null,
    caps.voiceprint ? h("div", { class: "buttons" }, h("button", { class: "btn", onclick: voicePrintSheet }, `家人的聲紋（${voicePrints.people().length} 人）`)) : null,
    tg("soundPetVoice", "寵物叫時唸名字", "聽到狗叫或貓叫、畫面上也看到登記的寵物時唸「○○在叫」"),
    h("div", { class: "buttons" },
      h("button", { class: "btn", onclick: showRecentSounds }, "最近聽到的"),
      h("button", { class: "btn", onclick: showSoundAlerts }, "選擇警報聲音")),
    engine.sound.error ? h("p", { class: "note" }, "⚠️ " + engine.sound.error) : null,
    h("h3", {}, "開放描述聲音辨識（CLAP，電腦版）"),
    caps.clap ? clapToggle() : toggleRow("聽懂更多聲音（CLAP）", caps.isIOS
      ? "iPhone／iPad 記憶體不夠跑這個模型（約 150 MB，執行要 1 GB 以上），請在電腦上使用"
      : "這個瀏覽器不支援", false, () => {}, true),
    caps.clap ? h("p", { class: "note" }, `另外辨識 110 多種家裡常見的聲音（例如拉拉鍊、鑰匙開門、果汁機、垃圾車音樂），也能自己用英文描述新的聲音。要先打開上面的「聽聲音」。第一次要下載約 145 MB，每 3 秒分析一次最近 5 秒。${caps.isMobile ? "手機上比較耗電、耗記憶體，預設關閉。" : ""}`) : null,
    caps.clap && engine.clap.ready ? h("p", { class: "note" }, `目前：${engine.clap.ep === "webgpu" ? "GPU" : "CPU"}${engine.clap.lastMs ? `，每次 ${Math.round(engine.clap.lastMs)} ms` : ""}${engine.clap.note ? "（" + engine.clap.note + "）" : ""}`) : null,
    caps.clap ? h("div", { class: "buttons" },
      h("button", { class: "btn", onclick: showClapCustom }, "自訂聲音描述"),
      h("button", { class: "btn", onclick: showClapAlerts }, "選擇警報（CLAP）")) : null,
    caps.clap && engine.clap.error ? h("p", { class: "note" }, "⚠️ " + engine.clap.error) : null,

    h("h3", {}, "居家機器人"),
    tg("robotFall", "跌倒／躺在地上偵測", "有人時才跑姿勢模型（下載約 6 MB）；跌倒、或躺在地上（不是床或沙發）不動太久就警報"),
    h("div", { class: "row" }, h("div", { class: "label" }, "躺著不動多久要警報"),
      pick([[30, "30 秒"], [60, "1 分"], [120, "2 分"], [300, "5 分"]], settings.robotLyingSeconds, (v) => { settings.robotLyingSeconds = v; })),
    tg("robotScene", "場景辨識", "約每秒一次：認房間、火焰／濃煙、地上有水、居家檢查點（第一次下載約 23 MB）", () => engine.stopRobotModels()),
    tg("robotFireAlert", "火焰／濃煙警報", "輔助用，不能取代煙霧偵測器"),
    tg("robotWaterAlert", "地上有水提醒"),
    tg("robotObstacles", "地上障礙物", "畫面下方、前方的襪子、電線、玩具、寵物大便…（和自訂物品輪流偵測，會比較慢）", (v) => { engine.customItemsChanged = true; if (!v) engine.stopRobotModels(); }),
    tg("robotDepth", "估距離", "框上顯示幾公尺（單鏡頭推估，誤差約 1～2 成；超廣角更不準；第一次下載約 49 MB，手機上較慢）", () => engine.stopRobotModels()),
    h("div", { class: "buttons" },
      h("button", { class: "btn", onclick: () => { closeSheet(); showRooms(); } }, "房間"),
      h("button", { class: "btn", onclick: () => { closeSheet(); showHomeCheck(); } }, "居家檢查")),
    engine.scene?.error ? h("p", { class: "note" }, "⚠️ 場景辨識：" + engine.scene.error) : null,
    engine.depth?.error ? h("p", { class: "note" }, "⚠️ 估距離：" + engine.depth.error) : null,
    engine.parts.fall?.error ? h("p", { class: "note" }, "⚠️ 姿勢模型：" + engine.parts.fall.error) : null,

    h("h3", {}, "位置"),
    h("p", { class: "note" }, "找東西和警報會附上這個位置（例如這台裝置放在客廳）。打開場景辨識時，認得出房間就用房間。"), loc,

    h("h3", {}, "網頁版做不到的功能"),
    toggleRow("背景監看", "瀏覽器在背景或關螢幕時會停止相機，無法繼續辨識。需要背景監看請用 Android App。", false, () => {}, true),
    toggleRow("手勢、居家事件廣播給機器人程式", "網頁不能發送 Android 系統廣播。", false, () => {}, true),
    caps.battery ? null : toggleRow("手勢唸出電量", "這個瀏覽器不提供電量資訊。", false, () => {}, true),
    toggleRow("App 內下載更新", "網頁版不用下載：每次開啟會自動更新到最新版。", false, () => {}, true),

    h("h3", {}, "版本與資料"),
    h("p", {}, `目前版本：${VERSION}`),
    updateInfo() ? h("p", {}, `🆕 有新版本：${updateInfo().version}`) : null,
    h("p", { class: "note" }, "開著的時候每 30 分鐘、回到畫面時都會檢查；有新版本時上方會出現藍色提醒。"),
    h("div", { class: "buttons" },
      updateInfo() ? h("button", { class: "btn primary", onclick: () => { closeSheet(); showUpdateSheet(); } }, "更新到新版") : null,
      isStandalone() ? null : h("button", { class: "btn primary", onclick: showInstallGuide }, "安裝到主畫面"),
      h("button", { class: "btn", onclick: () => confirmSheet("重新下載模型？", "會刪除已下載的模型快取，下次開啟時重新下載（名單和設定會保留）。", "刪除快取", async () => {
        for (const k of await caches.keys()) await caches.delete(k);
        localStorage.removeItem("backend");
        location.reload();
      }) }, "重新下載模型"),
      h("button", { class: "btn", onclick: () => confirmSheet("刪除所有資料？", "人臉、寵物名單、錄影、照片、找東西紀錄、設定都會刪除，無法復原。", "全部刪除", async () => {
        indexedDB.deleteDatabase("vision-app");
        localStorage.clear();
        for (const k of await caches.keys()) await caches.delete(k);
        location.reload();
      }) }, "刪除所有資料")),
  ], [
    // 最下方同一排：回到預設值、檢查更新、關閉
    { label: "回到預設值", kind: "danger", onClick: confirmResetSettings },
    { label: "檢查更新", onClick: () => checkUpdateNow($("updateBanner")) },
    { label: "關閉" },
  ]);
}

/** 設定回到預設值：保留名單、錄影、模型、推播頻道、位置；重新載入讓麥克風、模型等照新設定開關 */
function confirmResetSettings() {
  sheet("所有設定回到預設值？", [
    h("p", {}, "所有設定（手勢動作也是）改回剛開始的樣子：麥克風、字幕、鸚鵡、推播會關掉，警報、語音播報等回到預設。"),
    h("p", { class: "note" }, "會保留：人臉、寵物名單、房間、自訂物品清單、錄影和照片、下載的模型、推播頻道名稱、目前位置。"),
  ], [
    { label: "取消", onClick: showSettings },
    { label: "回到預設值", kind: "danger", onClick: () => {
      resetSettings();
      GestureMap.reset();
      toast("已回到預設值");
      setTimeout(() => location.reload(), 600);
    } },
  ]);
}

// ---------------- 聲音辨識 ----------------
function soundToggle() {
  const row = toggleRow("聽聲音（麥克風）", "辨識狗叫、貓叫、玻璃破碎、煙霧警報、嬰兒哭、敲門、門鈴等 40 多種聲音", settings.soundEnabled, async (v) => {
    settings.soundEnabled = v;
    if (!v) { engine.stopSound(); return; }
    engine.sound.prepare();            // 在點擊當下（iPhone 需要）
    if (!running) { toast("按「開始」之後就會開始聽"); return; }
    toast("載入聲音模型中…");
    if (await startSound()) toast("開始聽聲音（不錄音）");
    else row.querySelector("input").checked = false;
  });
  return row;
}

/** 選聲音和音高（台灣女聲排前面；名字看不出男女的請用試聽挑） */
function voiceRows() {
  const vs = speaker.voices();
  const label = (v) => `${v.name.replace(/^Microsoft\s*/, "").replace(/\s*-\s*Chinese.*$/, "")}${voiceGender(v) ? "（" + voiceGender(v) + "）" : ""}${v.localService ? "" : " ☁"}`;
  const opts = [["", "自動（台灣、不連網、女聲優先）"], ...vs.map((v) => [v.name, label(v)])];
  return h("div", {},
    breezeToggle(),
    h("div", { class: "row" }, h("div", { class: "label" }, settings.voiceBreeze ? "有英文時用的聲音" : "聲音"),
      pick(opts, settings.voiceName || "", (v) => { settings.voiceName = v; speaker.applyVoice(); speaker.say("你好，我是台灣的聲音", true, true); })),
    h("div", { class: "row" }, h("div", { class: "label" }, "音高"),
      pick([[1, "正常"], [1.15, "高一點"], [1.3, "更高"]], settings.voicePitch || 1, (v) => { settings.voicePitch = v; speaker.say("這樣的聲音可以嗎", true, true); })),
    vs.some((v) => !v.localService) ? h("p", { class: "note" }, "☁ 是線上語音：念的文字會送到瀏覽器廠商（例如微軟、Google）的伺服器。想完全不連網請選沒有 ☁ 的。") : null,
    vs.some((v) => /zh[-_]TW/i.test(v.lang)) ? null : h("p", { class: "note" }, "⚠️ 這台裝置沒有台灣中文聲音。Windows：設定 → 時間與語言 → 語音 → 新增語音 → 中文（台灣）；iPhone：設定 → 輔助使用 → 朗讀內容 → 聲音 → 中文（台灣）→ 美佳。"),
  );
}

const BREEZE_MB = 124;
/** 台灣腔女聲（聯發科 Breeze2）：在這台裝置上合成，選了才下載模型 */
function breezeToggle() {
  return toggleRow("🇹🇼 台灣腔女聲（Breeze2，推薦）",
    `聯發科開源的台灣中文語音，在這台裝置上合成、不用網路；預設打開，第一次會自動下載約 ${BREEZE_MB} MB（手機上比較慢、比較耗電，不想用可以關掉）`,
    settings.voiceBreeze, async (v) => {
      settings.voiceBreeze = v;
      if (!v) { breeze.ready && breeze.stop(); speaker.applyVoice(); speaker.say("改回原本的聲音", true, true); return; }
      breeze.unlock();
      let last = -1;
      breeze.onProgress = (got, total) => {
        const p = Math.floor(got * 100 / total);
        if (p !== last && p % 5 === 0) { last = p; toast(`下載台灣腔女聲 ${p}%`, 3000); }
      };
      if (!breeze.ready) toast(`下載台灣腔女聲（約 ${BREEZE_MB} MB，只有第一次）…`, 4000);
      try {
        await speaker.loadBreeze();
        toast("台灣腔女聲可以用了");
        speaker.say("你好，我是台灣的聲音，今天天氣很好", true, true);
      } catch (e) {
        settings.voiceBreeze = false;
        speaker.applyVoice();
        toast("台灣腔女聲無法使用：" + (e.message || e), 6000);
      }
    });
}

function parrotToggle() {
  return toggleRow("🦜 鸚鵡模式（念出聽到的話）", "每說完一句，就用語音念一遍字幕；裝置自己在念的時候不聽，不會一直重複自己", settings.parrot, (v) => {
    settings.parrot = v;
    if (v && !settings.captions) toast("要先打開上面的「說話字幕」");
    else if (v) toast("對著麥克風說一句話試試看（建議戴耳機或把音量轉小，避免回音）", 4000);
  });
}

function aiReplyRows() {
  const r = engine.responder;
  return h("div", {},
    toggleRow("🤖 鸚鵡改成 AI 回覆（免費 AI）", "不再照念，而是讓 AI 判斷要不要回、回什麼：有人在跟它說話才回，家人聊天、電視聲音就不出聲；也聽得懂指令（放大、拍照、開始錄影…）。要連網", settings.parrotAi, (v) => {
      settings.parrotAi = v;
      r.reset();
      if (v && !settings.parrot) toast("也要打開上面的「鸚鵡模式」");
    }),
    // 開關正下方：目前的雲端 AI、模型和最後一次的狀態
    h("p", { class: "note", id: "aiNow" }, `☁ 目前雲端 AI：${r.current()}`, h("br"),
      `狀態：${r.status || "還沒用過"}${r.lastMs ? `（${Math.round(r.lastMs)} ms）` : ""}`),
    h("div", { class: "row" }, h("div", { class: "label" }, "助理的名字", h("span", { class: "sub" }, "叫它的名字就是在跟它說話")),
      h("input", { type: "text", value: settings.aiName || "小鸚", placeholder: "小鸚", style: "width:auto;max-width:40%",
        onchange: (e) => { const v = e.target.value.trim(); if (v !== settings.aiName) { settings.aiName = v; r.reset(); } } })),
    h("div", { class: "buttons" }, h("button", {
      class: "btn", onclick: async (e) => {
        e.target.disabled = true;
        toast("測試下一個雲端 AI…");
        const msg = await r.switchNext();
        e.target.disabled = false;
        toast(msg, 4000);
        const el = document.getElementById("aiNow");
        if (el) el.replaceChildren(`☁ 目前雲端 AI：${r.current()}`, h("br"), `狀態：${r.status}${r.lastMs ? `（${Math.round(r.lastMs)} ms）` : ""}`);
      },
    }, "切換到下一個雲端 AI"), h("button", { class: "btn", onclick: memorySheet }, `🧠 助理的記憶（${personMemory.count()}）`)),
    h("p", { class: "note" }, "使用內建的免費雲端 AI（Groq 優先，Google Gemini 備用），不用設定：Groq 失敗就自動換 Gemini，都失敗就重複聽到的話。大家共用免費額度，用完會暫停到隔天。⚠️ 字幕聽到的「文字」（不是聲音）、時間和目前位置會送到 Google 或 Groq；不送畫面或人臉；鏡頭前或聽聲音認出的家人，會送他的名字和助理對他的記憶（別人的不送）。Gemini 免費版的內容 Google 可能拿去改進產品，不要對它說私密的事。對話只在記憶體，安靜 5 分鐘就忘掉。"),
  );
}

function captionToggle() {
  return toggleRow("說話字幕（語音轉文字）", `把說話的內容即時顯示在畫面上；第一次要下載約 ${CAPTION_MB} MB`, settings.captions, async (v) => {
    settings.captions = v;
    if (!v) { engine.stopCaptions(); return; }
    if (!settings.soundEnabled || !engine.sound.running) { toast("打開「聽聲音」並按「開始」之後就會啟動"); return; }
    toast(`下載字幕模型中（約 ${CAPTION_MB} MB，只有第一次）…`, 4000);
    if (await engine.startCaptions()) toast("字幕已開啟，對著麥克風說話試試看");
  });
}

function clapToggle() {
  return toggleRow("聽懂更多聲音（CLAP）", caps.isMobile ? "手機預設關閉" : "電腦預設開啟", clapOn(), async (v) => {
    settings.clapEnabled = v;
    if (!v) { engine.stopClap(); return; }
    if (!settings.soundEnabled || !engine.sound.running) { toast("打開「聽聲音」並按「開始」之後就會啟動"); return; }
    toast("下載聲音模型中（約 145 MB，只有第一次）…", 4000);
    if (await engine.startClap()) toast("CLAP 已啟動（" + (engine.clap.ep === "webgpu" ? "GPU" : "CPU") + "）");
  });
}

function showClapCustom() {
  const list = settings.clapCustom || [];
  const name = h("input", { type: "text", placeholder: "顯示的名字，例如：貓抓沙發", maxlength: 20 });
  const prompt = h("input", { type: "text", placeholder: "英文描述，例如：a cat scratching a sofa", maxlength: 120 });
  sheet("自訂聲音描述", [
    h("p", { class: "note" }, "用英文描述聲音（模型只懂英文），越具體越準，例如「a cat scratching a sofa」、「a dog drinking water from a bowl」。第一次新增要下載約 127 MB 的文字模型。"),
    ...list.map((c) => h("div", { class: "row" }, h("div", { class: "label" }, c.name, h("span", { class: "sub" }, c.prompt)),
      h("button", { class: "btn", onclick: () => { engine.clap.removeCustom(c.name); settings.clapAlerts = (settings.clapAlerts || []).filter((n) => n !== c.name); showClapCustom(); } }, "刪除"))),
    list.length ? null : h("p", { class: "note" }, "還沒有自訂描述。"),
    h("p", {}, "名字"), name, h("p", {}, "英文描述"), prompt,
  ], [
    { label: "關閉" },
    { label: "新增", kind: "primary", keepOpen: true, onClick: async () => {
      const n = name.value.trim(), p = prompt.value.trim();
      if (!n || !p) { toast("請填名字和英文描述"); return; }
      if (/[^\x20-\x7e]/.test(p)) { toast("描述請用英文"); return; }
      toast("處理中（第一次要下載文字模型）…", 60000);
      try { await engine.clap.addCustom(n, p); toast("已新增：" + n); showClapCustom(); }
      catch (e) { toast("新增失敗：" + (e.message || e), 5000); }
    } },
  ]);
}

async function showClapAlerts() {
  let names;
  try { names = await engine.clap.names(); } catch (e) { toast("無法載入清單：" + e.message); return; }
  const sel = new Set(settings.clapAlerts || []);
  sheet("要警報的聲音（CLAP）", [
    h("p", { class: "note" }, "CLAP 比較容易認錯相近的聲音（例如吸塵器和吹風機），預設不警報；需要時自己勾選。同一種聲音 30 秒內只警報一次。"),
    ...names.map((n) => h("label", { class: "row" }, h("div", { class: "label" }, n),
      h("input", { type: "checkbox", checked: sel.has(n), onchange: (e) => (e.target.checked ? sel.add(n) : sel.delete(n)) }))),
  ], [
    { label: "全部取消", onClick: () => { settings.clapAlerts = []; toast("已全部取消"); } },
    { label: "取消" },
    { label: "儲存", kind: "primary", onClick: () => { settings.clapAlerts = [...sel]; toast("已儲存"); } },
  ]);
}

async function showRecentSounds() {
  const list = engine.recentSounds();
  sheet("最近聽到的聲音", [
    list.length ? null : h("p", { class: "note" }, engine.sound.running ? "還沒聽到可辨識的聲音。" : "聲音辨識沒有開。"),
    ...list.map(([t, name]) => h("div", { class: "row" }, h("div", { class: "label" }, name, h("span", { class: "sub" }, ago(t))))),
    h("p", { class: "note" }, "只記類別和時間，存在記憶體裡，關掉網頁就清除。"),
  ]);
}

async function showSoundAlerts() {
  const groups = (await loadSoundGroups()).groups;
  const sel = new Set(settings.soundAlertKeys || groups.filter((g) => g.alert).map((g) => g.key));
  sheet("要警報的聲音", [
    h("p", { class: "note" }, "勾選的聲音出現時會像陌生人警報一樣：橫幅、震動、語音，推播有開也會通知家人（只傳文字）。同一種聲音 30 秒內只警報一次。"),
    ...groups.map((g) => h("label", { class: "row" }, h("div", { class: "label" }, g.name),
      h("input", { type: "checkbox", checked: sel.has(g.key), onchange: (e) => (e.target.checked ? sel.add(g.key) : sel.delete(g.key)) }))),
  ], [
    { label: "恢復預設", onClick: () => { settings.soundAlertKeys = null; toast("已恢復預設"); } },
    { label: "取消" },
    { label: "儲存", kind: "primary", onClick: () => { settings.soundAlertKeys = [...sel]; toast("已儲存"); } },
  ]);
}

function gestureMap() {
  const rows = Object.entries(GESTURE_LABELS).map(([g, label]) => {
    const r = GestureMap.get(g, "R"), l = GestureMap.get(g, "L");
    return { label, sub: r === l ? `左右手：${ACTIONS[r]}` : `右手：${ACTIONS[r]}　左手：${ACTIONS[l]}`, onClick: () => chooseHand(g, label) };
  });
  listSheet("手勢動作（點一下修改）", rows, [
    { label: "恢復預設", onClick: () => { GestureMap.reset(); toast("已恢復預設"); } },
    { label: "關閉" },
  ]);
}

function chooseHand(g, label) {
  listSheet(label, [
    { label: "右手", onClick: () => chooseAction(g, label, ["R"]) },
    { label: "左手", onClick: () => chooseAction(g, label, ["L"]) },
    { label: "左右手一起設", onClick: () => chooseAction(g, label, ["R", "L"]) },
  ], [{ label: "返回", onClick: gestureMap }]);
}

function chooseAction(g, label, hands) {
  listSheet(`${label}（${hands.length > 1 ? "左右手" : hands[0] === "R" ? "右手" : "左手"}）`,
    Object.entries(ACTIONS).map(([a, text]) => ({ label: text, onClick: () => { hands.forEach((hd) => GestureMap.set(g, hd, a)); gestureMap(); } })),
    [{ label: "返回", onClick: gestureMap }]);
}

/** 更新前：錄影中就先停止並存檔 */
function stopRecordingAndWait() {
  if (!recorder.active) return Promise.resolve();
  return new Promise((res) => {
    const prev = recorder.onChange;
    recorder.onChange = (on, id) => { prev?.(on, id); if (!on) { recorder.onChange = prev; res(); } };
    recorder.stop();
    setTimeout(res, 5000);
  });
}

// ---------------- 啟動 ----------------
progress.onProgress = (got, total, name) => {
  if (!enrolling) showMessage(`下載${name === "ONNX Runtime" ? "執行環境" : "模型"}中… ${(got / 1e6).toFixed(1)} / ${(total / 1e6).toFixed(1)} MB`);
  if (got >= total) showMessage(null);
};

async function start() {
  $("btnStart").disabled = true;
  engine.queueChanged();
  speaker.unlock();
  if (settings.soundEnabled && caps.mic) engine.sound.prepare();   // iPhone：要在點擊當下準備聲音
  try {
    await startCamera();
  } catch (e) {
    $("btnStart").disabled = false;
    $("startNote").textContent = e.name === "NotAllowedError" ? "需要相機權限才能辨識。請在瀏覽器設定允許使用相機。" : "相機啟動失敗：" + (e.message || e);
    return;
  }
  $("start").hidden = true;
  if (settings.shareOn) syncShare();
  showMessage("載入中…");
  await engine.init();
  running = true;
  schedule();
  keepAwake();
  if (settings.soundEnabled && caps.mic) startSound();
}

/** 開始聽聲音；失敗時關掉設定並說明原因 */
async function startSound() {
  const ok = await engine.startSound();
  if (!ok) {
    settings.soundEnabled = false;
    toast("聲音辨識無法啟動：" + (engine.sound.error || "未知原因"), 5000);
  }
  return ok;
}

async function keepAwake() {
  try { if (caps.wakeLock && !document.hidden) wakeLock = await navigator.wakeLock.request("screen"); } catch { /* 不支援 */ }
}

document.addEventListener("visibilitychange", async () => {
  if (document.hidden) {
    if (recorder.active) recorder.stop();       // 離開畫面：錄影自動停止並存檔
    return;
  }
  keepAwake();
  // 回到畫面：麥克風被系統停掉了（例如 iPhone 切到背景）就重新開始聽
  if (running && settings.soundEnabled && engine.sound.stream?.getAudioTracks()[0]?.readyState !== "live") {
    engine.stopSound(); engine.sound.prepare(); startSound();
  }
  if (running && (!cam.track || cam.track.readyState === "ended")) {
    try { await startCamera(); } catch (e) { showMessage("相機啟動失敗：" + e.message); }
  }
});

initSheet();
$("btnStart").addEventListener("click", start);
document.addEventListener("click", () => speaker.unlock(), { once: true });
if (!navigator.mediaDevices?.getUserMedia) {
  $("btnStart").disabled = true;
  $("startNote").textContent = "這個瀏覽器不能使用相機（需要 HTTPS 和較新的瀏覽器）。";
}
mountInstallHint($("installHintBox"));
initUpdateCheck({ banner: $("updateBanner"), onBeforeReload: stopRecordingAndWait });
if ("serviceWorker" in navigator) navigator.serviceWorker.register("sw.js").catch((e) => console.warn("service worker", e));

// 除錯用：網址加上 ?debug 才會開放
if (new URLSearchParams(location.search).has("debug")) window.__vision = { engine, cam, get last() { return last; } };
