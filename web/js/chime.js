// 門口提示音「叮咚」（熟客來店提醒店員）：用 Web Audio 合成，不用音檔。和 Android 版 Chime.kt 相同的聲音：
// E6（1319 Hz）→ C6（1047 Hz），各約 0.45 秒、指數衰減，加一點泛音像門鈴。
let ctx = null;
const getCtx = () => (ctx ??= new (window.AudioContext || window.webkitAudioContext)());
// iPhone 要在使用者點擊時才能出聲：第一次點畫面就先準備好
if (typeof document !== "undefined") {
  document.addEventListener("pointerdown", () => { try { getCtx().resume(); } catch {} }, { once: true, capture: true });
}

export function playChime() {
  try {
    const a = getCtx();
    a.resume?.();
    const t0 = a.currentTime + 0.02;
    const out = a.createGain(); out.gain.value = 0.35; out.connect(a.destination);
    for (const [f, start] of [[1318.5, 0], [1046.5, 0.42]]) {
      for (const [k, amp] of [[1, 1], [2, 0.3], [3, 0.1]]) {
        const o = a.createOscillator(), g = a.createGain();
        o.frequency.value = f * k;
        const t = t0 + start;
        g.gain.setValueAtTime(0, t);
        g.gain.linearRampToValueAtTime(amp, t + 0.005);
        g.gain.setTargetAtTime(0, t + 0.005, 0.2);   // 時間常數 0.2 秒 ≈ exp(-5t)
        o.connect(g).connect(out);
        o.start(t); o.stop(t + 1.2);
      }
    }
  } catch (e) { console.warn("提示音播放失敗", e); }
}
