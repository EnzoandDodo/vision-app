// Gemini 雲端聲音（比瀏覽器的聲音自然）：打同一個網站的 /api/ai 轉接（金鑰只在 Cloudflare），回來的是 24 kHz 16-bit PCM。
// 和 Android 版 CloudVoice.kt 相同：念的文字會送到 Google；短句存在瀏覽器（IndexedDB），第二次馬上念；
// 失敗就交給 fallback 用瀏覽器的聲音念，10 分鐘內不再試。
import { idb } from "./storage.js";

export const MODELS = ["gemini-3.8-flash-tts", "gemini-3.8-flash-lite-tts", "gemini-3.1-flash-tts-preview", "gemini-2.5-flash-preview-tts"];
export const VOICES = { Kore: "女聲1", Aoede: "女聲2", Puck: "男聲1", Charon: "男聲2" };
const CACHE_TEXT = 60, CACHE_MAX = 200, DOWN_MS = 10 * 60000;

export function prompt(text, lang) {
  if (lang === "en") return `Say this in a warm, natural, friendly shop-assistant voice: ${text}`;
  if (lang === "ja") return `温かく自然な、丁寧な店員の話し方で読んでください：${text}`;
  if (lang === "ko") return `따뜻하고 자연스러운 친절한 점원 말투로 읽어 주세요: ${text}`;
  return `用台灣華語的口音、自然親切的語氣念出下面這句（只念這句）：${text}`;
}

async function sha1(s) {
  const b = new Uint8Array(await crypto.subtle.digest("SHA-1", new TextEncoder().encode(s)));
  return Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
}

export const cloudVoice = {
  ctx: null, chain: Promise.resolve(), gen: 0, pending: 0, playEnd: 0, downUntil: 0, lastError: null, model: null,
  get available() { return Date.now() >= this.downUntil; },
  resetError() { this.downUntil = 0; this.lastError = null; },
  /** iPhone：要在點擊時建立／恢復 AudioContext */
  unlock() {
    this.ctx ??= new (window.AudioContext || window.webkitAudioContext)();
    if (this.ctx.state === "suspended") this.ctx.resume();
  },
  busy() { return this.pending > 0 || (!!this.ctx && this.ctx.currentTime < this.playEnd); },
  stop() { this.gen++; this.src?.stop?.(); this.playEnd = 0; },

  /** 念一句（照順序）；失敗就呼叫 fallback(text) */
  speak(text, lang, voiceName, fallback) {
    const my = this.gen;
    this.pending++;
    const audio = this.fetch(text, lang, voiceName).catch((e) => {
      this.lastError = e.message || String(e);
      console.warn("雲端聲音失敗", this.lastError);
      this.downUntil = Date.now() + DOWN_MS;
      return null;
    });
    this.chain = this.chain.then(async () => {
      try {
        const pcm = await audio;
        if (my !== this.gen) return;
        if (!pcm) { fallback(text); return; }
        await this.play(pcm, my);
      } finally { this.pending--; }
    });
  },

  async fetch(text, lang, voiceName) {
    const cacheable = text.length <= CACHE_TEXT;
    const key = "tts:" + await sha1(`${voiceName}|${lang}|${text}`);
    if (cacheable) { const hit = await idb.get("blobs", key).catch(() => null); if (hit) return new Int16Array(hit); }
    const body = JSON.stringify({
      contents: [{ parts: [{ text: prompt(text, lang) }] }],
      generationConfig: { responseModalities: ["AUDIO"], speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName } } } },
    });
    let last = null;
    for (const m of this.model ? [this.model, ...MODELS.filter((x) => x !== this.model)] : MODELS) {
      const r = await fetch(`/api/ai/gemini/${m}`, { method: "POST", headers: { "content-type": "application/json" }, body });
      const j = await r.json().catch(() => ({}));
      if (r.status === 404 || r.status === 400) { last = new Error(`${m} HTTP ${r.status}`); continue; }   // 沒有這個模型：試下一個
      if (!r.ok) throw new Error(`HTTP ${r.status} ${j.error?.message || ""}`.trim());
      const part = (j.candidates?.[0]?.content?.parts || []).find((p) => p.inlineData);
      if (!part) throw new Error("回覆裡沒有聲音");
      const rate = +(/rate=(\d+)/.exec(part.inlineData.mimeType || "")?.[1] || 24000);
      const bytes = Uint8Array.from(atob(part.inlineData.data), (c) => c.charCodeAt(0));
      const pcm = new Int16Array(bytes.buffer, 0, bytes.length >> 1);
      this.model = m;
      if (rate !== 24000) throw new Error("取樣率不對：" + rate);
      if (cacheable) this.save(key, pcm.buffer.slice(0));
      return pcm;
    }
    throw last || new Error("沒有可用的雲端聲音模型");
  },

  async save(key, buf) {
    try {
      await idb.set("blobs", key, buf);
      const index = (await idb.get("kv", "tts_cache")) || [];
      const next = [key, ...index.filter((k) => k !== key)];
      for (const k of next.splice(CACHE_MAX)) idb.del("blobs", k).catch(() => {});
      await idb.set("kv", "tts_cache", next);
    } catch {}
  },

  play(pcm, my) {
    this.unlock();
    const ctx = this.ctx;
    const f = new Float32Array(pcm.length);
    for (let i = 0; i < pcm.length; i++) f[i] = pcm[i] / 32768;
    const buf = ctx.createBuffer(1, f.length, 24000);
    buf.copyToChannel(f, 0);
    const src = ctx.createBufferSource();
    src.buffer = buf; src.connect(ctx.destination);
    this.src = src;
    const at = ctx.currentTime + 0.02;
    this.playEnd = at + buf.duration;
    src.start(at);
    return new Promise((resolve) => { src.onended = resolve; setTimeout(resolve, (buf.duration + 1) * 1000); });
  },
};
