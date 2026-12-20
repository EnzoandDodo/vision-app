// 聲音辨識：MediaPipe Audio Classifier + YAMNet（和 Android 版同一個模型、同一份類別對照表）。
// 麥克風預設關閉；聲音只在記憶體裡分析：不錄音、不存檔、不上傳。說話內容只有使用者打開「說話字幕」時才辨識（caption.js）。
import { fetchModel } from "./runtime.js";

const WINDOW_S = 0.975;      // YAMNet 一次看 0.975 秒
const HOP_MS = 500;          // 每 0.5 秒分析一次
const LONG_S = 5;            // 另外留最近 5 秒給 CLAP（開放描述的聲音辨識）用

let groupsP = null;
/** {threshold, alertThreshold, groups:[{key,name,alert,classes}]} */
export function loadSoundGroups() {
  groupsP ??= fetch(new URL("../sound_groups.json", import.meta.url)).then((r) => {
    if (!r.ok) throw new Error("找不到聲音類別表");
    return r.json();
  });
  return groupsP;
}

// 收麥克風樣本的 AudioWorklet（用 Blob 網址載入，不用另外的檔案）
const WORKLET = `
class Tap extends AudioWorkletProcessor {
  process(inputs) {
    const ch = inputs[0] && inputs[0][0];
    if (ch) this.port.postMessage(ch.slice(0));
    return true;
  }
}
registerProcessor("vision-tap", Tap);`;

export class SoundMonitor {
  constructor(onResult) {
    this.onResult = onResult;           // (list of {group, score}) => void
    this.ctx = null; this.stream = null; this.classifier = null; this.groups = null;
    this.ring = null; this.pos = 0; this.filled = 0; this.timer = 0;
    this.running = false; this.error = null; this.lastMs = 0;
    this.onSamples = null;              // (樣本, 取樣率)：說話字幕用
  }

  /** 在使用者點擊時呼叫（iPhone 一定要在點擊當下建立／恢復 AudioContext） */
  prepare() {
    try {
      this.ctx ??= new AudioContext();
      if (this.ctx.state === "suspended") this.ctx.resume();
    } catch (e) { console.warn("AudioContext", e); }
  }

  async start() {
    if (this.running) return true;
    this.error = null;
    try {
      this.prepare();
      if (!this.ctx) throw new Error("這個瀏覽器不能處理聲音");
      const [groups, classifier] = await Promise.all([loadSoundGroups(), this.loadClassifier()]);
      this.groups = groups;
      this.classifier = classifier;
      // 關掉回音消除、降噪：那些是為了講電話，會把環境音濾掉
      this.stream = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: false, channelCount: 1 },
      });
      await this.ctx.resume();
      const rate = this.ctx.sampleRate;
      this.win = Math.round(WINDOW_S * rate);
      this.ring = new Float32Array(this.win);
      this.pos = 0; this.filled = 0;
      this.longN = Math.round(LONG_S * rate);
      this.long = new Float32Array(this.longN);
      this.lpos = 0; this.lfilled = 0;
      const src = this.ctx.createMediaStreamSource(this.stream);
      const push = (data) => {
        this.onSamples?.(data, rate);   // 說話字幕（打開時才有）
        for (let i = 0; i < data.length; i++) {
          this.ring[this.pos] = data[i];
          this.pos = (this.pos + 1) % this.win;
        }
        this.filled = Math.min(this.win, this.filled + data.length);
        for (let i = 0; i < data.length; i++) {
          this.long[this.lpos] = data[i];
          this.lpos = (this.lpos + 1) % this.longN;
        }
        this.lfilled = Math.min(this.longN, this.lfilled + data.length);
      };
      if (this.ctx.audioWorklet) {
        const url = URL.createObjectURL(new Blob([WORKLET], { type: "text/javascript" }));
        await this.ctx.audioWorklet.addModule(url);
        URL.revokeObjectURL(url);
        this.node = new AudioWorkletNode(this.ctx, "vision-tap");
        this.node.port.onmessage = (e) => push(e.data);
      } else {
        this.node = this.ctx.createScriptProcessor(4096, 1, 1);
        this.node.onaudioprocess = (e) => push(e.inputBuffer.getChannelData(0));
      }
      // 接到一個音量 0 的輸出，瀏覽器才會持續處理（不會從喇叭放出來）
      const mute = this.ctx.createGain();
      mute.gain.value = 0;
      src.connect(this.node).connect(mute).connect(this.ctx.destination);
      this.src = src; this.mute = mute;
      this.running = true;
      this.timer = setInterval(() => this.tick(), HOP_MS);
      return true;
    } catch (e) {
      console.error("聲音辨識無法啟動", e);
      this.error = e.name === "NotAllowedError" ? "沒有麥克風權限" : (e.message || String(e));
      this.stop();
      return false;
    }
  }

  async loadClassifier() {
    if (this.classifier) return this.classifier;
    const { FilesetResolver, AudioClassifier } = await import("../vendor/mediapipe-audio/audio_bundle.mjs");
    const fileset = await FilesetResolver.forAudioTasks(new URL("../vendor/mediapipe-audio/wasm", import.meta.url).href);
    const model = await fetchModel("yamnet.tflite");
    return AudioClassifier.createFromOptions(fileset, {
      baseOptions: { modelAssetBuffer: model },
      maxResults: -1,
      scoreThreshold: 0,
    });
  }

  tick() {
    if (!this.running || this.filled < this.win) return;
    // 環形緩衝區 → 按時間順序
    const x = new Float32Array(this.win);
    x.set(this.ring.subarray(this.pos));
    x.set(this.ring.subarray(0, this.pos), this.win - this.pos);
    const t0 = performance.now();
    let scores;
    try {
      const res = this.classifier.classify(x, this.ctx.sampleRate);
      const cats = res?.[0]?.classifications?.[0]?.categories || [];
      scores = new Float32Array(521);
      for (const c of cats) scores[c.index] = c.score;
    } catch (e) {
      console.error("聲音辨識失敗", e);
      this.error = e.message || String(e);
      this.stop();
      this.onResult([]);
      return;
    }
    this.lastMs = performance.now() - t0;
    const out = [];
    for (const g of this.groups.groups) {
      let m = 0;
      for (const c of g.classes) if (scores[c] > m) m = scores[c];
      if (m >= this.groups.threshold) out.push({ group: g, score: m });
    }
    out.sort((a, b) => b.score - a.score);
    this.onResult(out);
  }

  /** 最近 seconds 秒的聲音（按時間順序）與取樣率；還不夠長就回傳 null */
  recent(seconds = LONG_S) {
    if (!this.running || !this.long) return null;
    const n = Math.min(this.longN, Math.round(seconds * this.ctx.sampleRate));
    if (this.lfilled < n) return null;
    const out = new Float32Array(n);
    let start = (this.lpos - n + this.longN) % this.longN;
    const first = Math.min(n, this.longN - start);
    out.set(this.long.subarray(start, start + first));
    if (first < n) out.set(this.long.subarray(0, n - first), first);
    return { samples: out, rate: this.ctx.sampleRate };
  }

  stop() {
    this.running = false;
    clearInterval(this.timer);
    try { this.src?.disconnect(); this.node?.disconnect(); this.mute?.disconnect(); } catch { /* 已經斷了 */ }
    this.stream?.getTracks().forEach((t) => t.stop());
    this.stream = null; this.src = null; this.node = null;
  }
}
