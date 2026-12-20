// 說話字幕（語音轉文字）：把麥克風的樣本交給背景執行緒（asr_worker.js），收回要顯示的文字。
// 全部在這台裝置上：聲音不上傳；文字只顯示在畫面上，不存檔、不寫進錄影記錄、不推播。
import { settings, caps } from "./settings.js";

export const CAPTION_MB = 240;
const SEND_MS = 250;

export const captionsOn = () => caps.captions && !!settings.captions;

export class CaptionMonitor {
  constructor(sound, onText) {
    this.sound = sound; this.onText = onText;
    this.worker = null; this.ready = false; this.running = false; this.error = null; this.lastMs = 0;
    this.onStatus = null;
    this.onFinal = null;       // 說完一句：鸚鵡模式
    this.muted = null;         // () => 裝置自己正在念（這段聲音不辨識）
    this.bufMuted = false;
    this.buf = []; this.bufLen = 0; this.rate = 0; this.lastSend = 0;
  }

  /** 開始（要先開始聽聲音）。第一次會下載約 240 MB 的模型。
   *  voiceOnly：只認是誰在說話（聲紋），不辨識內容：只下載約 29 MB，iPhone 也能用 */
  async start(voiceOnly = false) {
    if (this.running && this.voiceOnly === voiceOnly) return true;
    if (this.worker && this.voiceOnly !== voiceOnly) this.stop(true);   // 換模式：重開背景執行緒
    this.voiceOnly = voiceOnly;
    this.error = null;
    try {
      if (!this.worker) {
        this.worker = new Worker(new URL("./asr_worker.js", import.meta.url), { type: "module" });
        this.worker.onmessage = (e) => this.onMessage(e.data);
        this.readyPromise = new Promise((res, rej) => { this.readyRes = res; this.readyRej = rej; });
        this.worker.postMessage({ type: "init", voiceOnly });
        this.onStatus?.(voiceOnly ? "🎙️ 聲紋載入中…" : "📝 字幕模型載入中…");
      }
      await this.readyPromise;
      this.onStatus?.(null);
      this.running = true;
      this.onStarted?.();
      this.sound.onSamples = (data, rate) => this.push(data, rate);
      return true;
    } catch (e) {
      this.error = e.message || String(e);
      this.onStatus?.(null);
      this.stop(true);
      return false;
    }
  }

  onMessage(m) {
    if (m.type === "progress") {
      const pct = m.total ? Math.round(m.got / m.total * 100) : 0;
      this.onStatus?.(`📝 下載字幕模型 ${pct}%（約 ${CAPTION_MB} MB，只有第一次）`);
    } else if (m.type === "ready") { this.ready = true; this.readyRes(); }
    else if (m.type === "final") {
      if (!this.running) return;
      if (m.text) this.onFinal?.(m.text, m.who, m.emb); else this.onVoice?.(m.who, m.emb);   // 只認聲紋：沒有文字
    }
    else if (m.type === "spkProgress") this.onStatus?.(m.total && m.got < m.total ? `🎙️ 下載聲紋模型 ${Math.round(m.got / m.total * 100)}%（約 28 MB，只有第一次）` : null);
    else if (m.type === "spkReady") { this.spkError = null; this.onStatus?.(null); }
    else if (m.type === "spkError") { this.spkError = m.message; this.onStatus?.(null); console.error("聲紋", m.message); }
    else if (m.type === "caption") { if (m.ms) this.lastMs = m.ms; if (this.running) this.onText(m.text); }
    else if (m.type === "error") {
      console.error("字幕", m.during, m.message);
      if (m.during === "init") this.readyRej(new Error(m.message));
      else { this.error = m.message; this.stop(); this.onText(null); }
    }
  }

  /** 聲紋：開關和家人的聲紋（背景執行緒用來認是誰在說話） */
  setVoiceprint(on, prints) { this.worker?.postMessage({ type: "voiceprint", on, prints }); }

  push(data, rate) {
    if (!this.running) return;
    this.rate = rate;
    this.buf.push(Float32Array.from(data)); this.bufLen += data.length;
    if (this.muted?.()) this.bufMuted = true;
    const now = performance.now();
    if (now - this.lastSend < SEND_MS) return;
    this.lastSend = now;
    const out = new Float32Array(this.bufLen);
    let o = 0;
    for (const b of this.buf) { out.set(b, o); o += b.length; }
    this.buf = []; this.bufLen = 0;
    const muted = this.bufMuted; this.bufMuted = false;
    this.worker.postMessage({ type: "audio", samples: out, rate, muted }, [out.buffer]);
  }

  /** 停止；terminate = true 時連背景執行緒一起關掉（釋放記憶體） */
  stop(terminate = false) {
    this.running = false;
    if (this.sound.onSamples) this.sound.onSamples = null;
    this.buf = []; this.bufLen = 0;
    this.worker?.postMessage({ type: "reset" });
    this.onText(null);
    if (terminate && this.worker) { this.worker.terminate(); this.worker = null; this.ready = false; }
  }
}
