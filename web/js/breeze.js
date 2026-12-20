// 台灣腔女聲（聯發科 Breeze2）：背景執行緒合成（tts_worker.js），這裡用 Web Audio 接著播。
// 模型約 124 MB，放在網站上，選了才下載（存在瀏覽器快取，之後不用網路）。
export const breeze = {
  worker: null,
  ctx: null,
  ready: false,
  error: null,
  /** 打斷時加一：舊的句子就不播了 */
  gen: 0,
  nextId: 0,
  pending: new Set(),
  playEnd: 0,
  sources: new Set(),
  loading: null,
  onProgress: null,

  /** 載入模型（第一次會下載）。回傳 Promise，失敗時 reject */
  load() {
    if (this.ready) return Promise.resolve();
    if (this.loading) return this.loading;
    this.error = null;
    this.loading = new Promise((resolve, reject) => {
      this.worker ??= new Worker(new URL("./tts_worker.js", import.meta.url), { type: "module" });
      this.worker.onmessage = (e) => {
        const m = e.data;
        if (m.type === "progress") this.onProgress?.(m.got, m.total, m.label);
        else if (m.type === "ready") { this.ready = true; this.loading = null; resolve(); }
        else if (m.type === "audio") this.play(m);
        else if (m.type === "done") this.pending.delete(m.id);
        else if (m.type === "error") {
          this.error = m.message;
          if (m.id === undefined) { this.loading = null; reject(new Error(m.message)); }
          else this.pending.delete(m.id);
        }
      };
      this.worker.onerror = (e) => { this.error = e.message || "無法啟動"; this.loading = null; reject(new Error(this.error)); };
      this.worker.postMessage({ type: "init" });
    });
    return this.loading;
  },

  /** 使用者點擊時呼叫：瀏覽器要有點擊才能出聲 */
  unlock() {
    this.ctx ??= new (window.AudioContext || window.webkitAudioContext)();
    if (this.ctx.state === "suspended") this.ctx.resume();
  },

  /** flush：插隊，打斷正在念的、清掉排隊的 */
  speak(text, flush = false) {
    if (flush) this.stop();
    this.unlock();
    const id = this.nextId++;
    this.pending.add(id);
    this.worker.postMessage({ type: "say", id, text, gen: this.gen });
  },

  play(m) {
    if (m.gen !== this.gen || !this.ctx) return;
    const buf = this.ctx.createBuffer(1, m.samples.length, m.rate);
    buf.copyToChannel(m.samples, 0);
    const src = this.ctx.createBufferSource();
    src.buffer = buf;
    src.connect(this.ctx.destination);
    const at = Math.max(this.ctx.currentTime + 0.02, this.playEnd);
    src.start(at);
    this.playEnd = at + buf.duration;
    this.sources.add(src);
    src.onended = () => this.sources.delete(src);
  },

  stop() {
    this.gen++;
    this.worker?.postMessage({ type: "flush", gen: this.gen });
    for (const s of this.sources) { try { s.stop(); } catch {} }
    this.sources.clear();
    this.playEnd = 0;
  },

  /** 有句子在合成或正在播 */
  busy() { return this.pending.size > 0 || (!!this.ctx && this.ctx.currentTime < this.playEnd); },
};
