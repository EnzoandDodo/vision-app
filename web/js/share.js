// 遠端觀看：把鏡頭畫面即時分享給另一台手機（WebRTC，點對點、加密，畫面不經過伺服器）。
// 和 Android 版 RemoteShare.kt 相同的協定：
//  - 配對碼（10 個字）→ ntfy 頻道名稱（SHA-256 雜湊）和 AES-256-GCM 金鑰：ntfy 只看到亂碼，沒有配對碼的人看不懂、也假造不了
//  - 只交換「連線資訊」（SDP，含 IP 位址），不是畫面；畫面走 WebRTC（DTLS-SRTP 加密）
//  - 觀看端送 hello → 分享端回 offer（有幾個鏡頭、叫什麼）→ 觀看端回 answer；不用 trickle（等候選位址收齊再送）
//  - ntfy 一則訊息最多 4096 字：加密後切成 3000 字一段
//  - 只用 STUN（沒有 TURN 轉接）：同一個 Wi-Fi、大部分家用網路可以；兩邊都是行動網路時可能連不上
//  - 對講：offer 裡一個聲音軌（分享端打開「也送店裡的聲音」時 sendrecv，否則 recvonly），觀看端按住說話才送聲音；
//    資料通道「ctl」：觀看端送 {"talk": true/false}，分享端顯示「遠端說話中」
export const STUN = [{ urls: ["stun:stun.l.google.com:19302", "stun:stun.cloudflare.com:3478"] }];
export const MAX_VIEWERS = 3;
const CHUNK = 3000;
const ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789";

export function newCode() {
  const r = crypto.getRandomValues(new Uint8Array(10));
  return Array.from(r, (b) => ALPHABET[b % ALPHABET.length]).join("");
}
export const cleanCode = (s) => (s || "").toLowerCase().replace(/[^a-z0-9]/g, "");
export const viewUrl = (code) => `${location.origin}/view.html#${code}`;

const enc = new TextEncoder(), dec = new TextDecoder();
const sha = async (s) => new Uint8Array(await crypto.subtle.digest("SHA-256", enc.encode(s)));
const hex = (b) => Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
const b64 = (b) => { let s = ""; for (let i = 0; i < b.length; i += 0x8000) s += String.fromCharCode(...b.subarray(i, i + 0x8000)); return btoa(s); };
const unb64 = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
const rid = () => hex(crypto.getRandomValues(new Uint8Array(6)));

/** 用配對碼在 ntfy 上收發加密訊息 */
export class Signal {
  constructor(server, code, onMessage) {
    this.server = (server || "https://ntfy.sh").replace(/\/+$/, "");
    this.code = cleanCode(code); this.onMessage = onMessage;
    this.parts = new Map(); this.es = null; this.closed = false;
  }

  async open() {
    this.topic = "vs-" + hex(await sha("vision-share-topic:" + this.code)).slice(0, 32);
    this.key = await crypto.subtle.importKey("raw", await sha("vision-share-key:" + this.code), "AES-GCM", false, ["encrypt", "decrypt"]);
    await new Promise((resolve) => {
      this.es = new EventSource(`${this.server}/${this.topic}/sse`);
      this.es.onopen = () => resolve();
      this.es.onerror = () => { this.onError?.(); setTimeout(resolve, 3000); };   // EventSource 會自己重連
      this.es.onmessage = (e) => this.receive(e.data);
    });
  }

  async send(obj) {
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const ct = new Uint8Array(await crypto.subtle.encrypt({ name: "AES-GCM", iv }, this.key, enc.encode(JSON.stringify(obj))));
    const all = new Uint8Array(12 + ct.length); all.set(iv); all.set(ct, 12);
    const d = b64(all), m = rid(), k = Math.ceil(d.length / CHUNK);
    for (let n = 0; n < k; n++) {
      await fetch(`${this.server}/${this.topic}`, { method: "POST", body: JSON.stringify({ m, n, k, d: d.slice(n * CHUNK, (n + 1) * CHUNK) }) });
    }
  }

  async receive(data) {
    try {
      const ev = JSON.parse(data);
      if (ev.event !== "message" || !ev.message) return;
      const { m, n, k, d } = JSON.parse(ev.message);
      if (typeof m !== "string" || !(k >= 1 && k <= 40)) return;
      const p = this.parts.get(m) || { got: new Array(k), count: 0, at: Date.now() };
      if (p.got[n] === undefined) { p.got[n] = d; p.count++; }
      this.parts.set(m, p);
      for (const [id, x] of this.parts) if (Date.now() - x.at > 60000) this.parts.delete(id);
      if (p.count < k) return;
      this.parts.delete(m);
      const all = unb64(p.got.join(""));
      const plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv: all.subarray(0, 12) }, this.key, all.subarray(12));
      this.onMessage(JSON.parse(dec.decode(plain)));
    } catch { /* 不是我們的、或配對碼不對：不理 */ }
  }

  close() { this.closed = true; this.es?.close(); }
}

/** 等候選位址收齊（最多 4 秒）再送：不用 trickle，訊息比較少 */
function gathered(pc) {
  if (pc.iceGatheringState === "complete") return Promise.resolve();
  return new Promise((resolve) => {
    const t = setTimeout(resolve, 4000);
    pc.addEventListener("icegatheringstatechange", () => { if (pc.iceGatheringState === "complete") { clearTimeout(t); resolve(); } });
  });
}

/** 分享端（網頁版：一個鏡頭） */
export class ShareSender {
  constructor() {
    this.id = rid(); this.peers = new Map(); this.track = null; this.label = "鏡頭"; this.signal = null; this.onChange = null;
    this.mic = null;          // 店裡的聲音（打開「也送店裡的聲音」才有）
    this.onTalk = null;       // 觀看端開始／停止說話
    this.talking = new Set();
  }

  setTalking(id, on) {
    const before = this.talking.size > 0;
    if (id === null) this.talking.clear(); else if (on) this.talking.add(id); else this.talking.delete(id);
    if ((this.talking.size > 0) !== before) this.onTalk?.(this.talking.size > 0);
  }

  /** 打開／關掉「也送店裡的聲音」（新的連線才生效） */
  async setMic(on) {
    if (!on) { this.mic?.getTracks().forEach((t) => t.stop()); this.mic = null; return true; }
    if (this.mic) return true;
    try { this.mic = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true } }); return true; } catch { return false; }
  }

  get viewers() { return [...this.peers.values()].filter((p) => p.connectionState === "connected").length; }

  async start(server, code) {
    this.stop();
    this.signal = new Signal(server, code, (msg) => this.onMessage(msg));
    await this.signal.open();
  }

  stop() {
    this.signal?.close(); this.signal = null;
    for (const pc of this.peers.values()) pc.close();
    this.peers.clear(); this.onChange?.(); this.setTalking(null, false);
  }

  /** 換鏡頭時呼叫：已經連上的觀看者直接換畫面 */
  setTrack(track, label) {
    this.track = track; this.label = label || this.label;
    for (const pc of this.peers.values()) pc.getTransceivers()[0]?.sender.replaceTrack(track).catch(() => {});
  }

  async onMessage(msg) {
    if (msg.t === "hello" && msg.from) {
      if (this.peers.size >= MAX_VIEWERS) { this.peers.forEach((pc, id) => { if (pc.connectionState !== "connected") { pc.close(); this.peers.delete(id); } }); }
      if (this.peers.size >= MAX_VIEWERS) return this.signal.send({ t: "full", to: msg.from });
      this.peers.get(msg.from)?.close();
      const pc = new RTCPeerConnection({ iceServers: STUN });
      this.peers.set(msg.from, pc);
      pc.addTransceiver(this.track || "video", { direction: "sendonly", streams: [] });
      // 對講：收觀看端的聲音（從喇叭播）；打開「也送店裡的聲音」時也送麥克風
      const micTrack = this.mic?.getAudioTracks()[0];
      pc.addTransceiver(micTrack || "audio", { direction: micTrack ? "sendrecv" : "recvonly" });
      pc.ontrack = (e) => {
        if (e.track.kind !== "audio") return;
        const a = new Audio(); a.autoplay = true; a.srcObject = new MediaStream([e.track]);
        a.play().catch(() => {});
        pc.addEventListener("connectionstatechange", () => { if (["failed", "closed"].includes(pc.connectionState)) a.srcObject = null; });
      };
      const dc = pc.createDataChannel("ctl");
      dc.onmessage = (e) => { try { const j = JSON.parse(e.data); if ("talk" in j && this.peers.get(msg.from) === pc) this.setTalking(msg.from, !!j.talk); } catch { /* 不理 */ } };
      pc.onconnectionstatechange = () => {
        if (["failed", "closed", "disconnected"].includes(pc.connectionState)) this.setTalking(msg.from, false);
        if (["failed", "closed"].includes(pc.connectionState)) { pc.close(); if (this.peers.get(msg.from) === pc) this.peers.delete(msg.from); }
        this.onChange?.();
      };
      await pc.setLocalDescription(await pc.createOffer());
      await gathered(pc);
      await this.signal.send({ t: "offer", from: this.id, to: msg.from, sdp: pc.localDescription.sdp, cams: [this.label], audio: !!micTrack, talk: true });
    } else if (msg.t === "answer" && msg.to === this.id) {
      const pc = this.peers.get(msg.from);
      if (pc && pc.signalingState === "have-local-offer") await pc.setRemoteDescription({ type: "answer", sdp: msg.sdp });
    } else if (msg.t === "bye") {
      this.peers.get(msg.from)?.close(); this.peers.delete(msg.from); this.setTalking(msg.from, false); this.onChange?.();
    }
  }
}

/** 觀看端 */
export class ShareViewer {
  constructor(onTrack, onStatus) {
    this.id = rid(); this.onTrack = onTrack; this.onStatus = onStatus; this.pc = null; this.signal = null;
    this.onAudio = null;      // (stream, 分享端有沒有送店裡的聲音, 可不可以對講)
    this.mic = null; this.audioTx = null; this.dc = null;
  }

  /** 按住說話（true）／放開（false）：第一次會要麥克風權限 */
  async talk(on) {
    if (!this.audioTx) return false;
    if (on && !this.mic) {
      try { this.mic = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true } }); }
      catch { this.onStatus("沒有麥克風權限，不能說話"); return false; }
    }
    const t = this.mic?.getAudioTracks()[0];
    if (!t) return false;
    t.enabled = on;
    if (this.audioTx.sender.track !== t) await this.audioTx.sender.replaceTrack(t).catch(() => {});
    try { if (this.dc?.readyState === "open") this.dc.send(JSON.stringify({ talk: on })); } catch { /* 不理 */ }
    return true;
  }

  async start(server, code) {
    this.signal = new Signal(server, code, (msg) => this.onMessage(msg));
    this.signal.onError = () => this.onStatus("連不上通知伺服器，重試中…");
    this.onStatus("連線中…");
    await this.signal.open();
    this.hello();
  }

  hello() {
    clearTimeout(this.timer);
    this.signal.send({ t: "hello", from: this.id }).catch(() => this.onStatus("送不出去，請檢查網路"));
    this.timer = setTimeout(() => { if (!this.pc) this.onStatus("找不到分享的手機：請確認那支手機的 VisionApp 開著、打開了「分享畫面給遠端手機」，配對碼也正確"); }, 12000);
  }

  async onMessage(msg) {
    if (msg.to !== this.id) return;
    if (msg.t === "full") { this.onStatus(`觀看的人太多了（最多 ${MAX_VIEWERS} 台）`); return; }
    if (msg.t !== "offer") return;
    this.pc?.close();
    const pc = this.pc = new RTCPeerConnection({ iceServers: STUN });
    const cams = msg.cams || [];
    let i = 0;
    pc.ontrack = (e) => {
      if (e.track.kind === "audio") return;   // 聲音在下面 setRemoteDescription 之後處理
      const k = i++; this.onTrack(k, new MediaStream([e.track]), cams[k] || `鏡頭 ${k + 1}`);
    };
    pc.ondatachannel = (e) => { this.dc = e.channel; };
    pc.onconnectionstatechange = () => {
      const s = pc.connectionState;
      if (s === "connected") this.onStatus("");
      else if (s === "connecting") this.onStatus("連線中…");
      else if (s === "failed" || s === "disconnected") {
        this.onStatus(s === "failed" ? "連不上：兩邊都用行動網路時常常連不上，請試試其中一邊連 Wi-Fi。10 秒後重試…" : "斷線了，重新連線中…");
        if (this.pc === pc) { clearTimeout(this.retry); this.retry = setTimeout(() => { if (this.pc === pc && pc.connectionState !== "connected") { pc.close(); this.pc = null; this.hello(); } }, s === "failed" ? 10000 : 5000); }
      }
    };
    await pc.setRemoteDescription({ type: "offer", sdp: msg.sdp });
    // 對講：聲音軌改成可以送（按住說話才真的送聲音）
    this.audioTx = null;
    if (msg.talk) {
      const tx = pc.getTransceivers().find((t) => t.receiver.track.kind === "audio");
      if (tx) { tx.direction = msg.audio ? "sendrecv" : "sendonly"; this.audioTx = tx; if (this.mic) tx.sender.replaceTrack(this.mic.getAudioTracks()[0]).catch(() => {}); }
    }
    const rx = pc.getTransceivers().find((t) => t.receiver.track.kind === "audio");
    if (rx && (msg.talk || msg.audio)) this.onAudio?.(new MediaStream([rx.receiver.track]), !!msg.audio, !!this.audioTx);
    await pc.setLocalDescription(await pc.createAnswer());
    await gathered(pc);
    await this.signal.send({ t: "answer", from: this.id, to: msg.from, sdp: pc.localDescription.sdp });
    this.onStatus("連線中…");
  }

  stop() { this.signal?.send({ t: "bye", from: this.id }).catch(() => {}); this.signal?.close(); this.pc?.close(); this.mic?.getTracks().forEach((t) => t.stop()); this.mic = null; }
}
