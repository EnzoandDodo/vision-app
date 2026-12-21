// 遠端觀看頁：輸入配對碼（或網址 #配對碼），看分享端的鏡頭畫面（Android 雙鏡頭時兩個畫面）
import { ShareViewer, cleanCode } from "./share.js";

const $ = (id) => document.getElementById(id);
const server = new URLSearchParams(location.search).get("server") || "https://ntfy.sh";
let viewer = null;

function status(t) { $("status").textContent = t; }

function onTrack(i, stream, label) {
  let fig = document.getElementById("cam" + i);
  if (!fig) {
    fig = document.createElement("figure"); fig.id = "cam" + i; fig.hidden = true;
    const v = document.createElement("video"); v.playsInline = true; v.muted = true; v.autoplay = true;
    const cap = document.createElement("figcaption");
    fig.append(v, cap); $("cams").append(fig);
    // 有畫面才顯示（雙鏡頭沒開時第二個鏡頭沒有畫面）
    v.addEventListener("resize", () => { fig.hidden = !v.videoWidth; });
    v.addEventListener("loadedmetadata", () => { fig.hidden = !v.videoWidth; });
  }
  fig.querySelector("figcaption").textContent = label;
  const v = fig.querySelector("video");
  v.srcObject = stream; v.play().catch(() => {});
  $("full").hidden = false;
}

// 對講：店裡的聲音（要按了才播，瀏覽器不讓自動播聲音）＋按住說話
const shopAudio = new Audio();
function onAudio(stream, hasAudio, canTalk) {
  shopAudio.srcObject = stream;
  $("talkbar").hidden = !canTalk && !hasAudio;
  $("talk").hidden = !canTalk;
  $("listen").hidden = !hasAudio;
  setListen(false);
}
function setListen(on) {
  $("listen").classList.toggle("on", on);
  $("listen").textContent = on ? "🔇 關掉店裡聲音" : "🔊 聽店裡聲音";
  if (on) shopAudio.play().catch(() => {}); else shopAudio.pause();
}
$("listen").onclick = () => setListen(!$("listen").classList.contains("on"));
let talking = false;
async function setTalk(on) {
  if (talking === on || !viewer) return;
  talking = on;
  $("talk").classList.toggle("on", on);
  $("talk").textContent = on ? "🎙️ 說話中…放開結束" : "🎙️ 按住說話";
  const ok = await viewer.talk(on);
  if (!ok && on) { talking = false; $("talk").classList.remove("on"); $("talk").textContent = "🎙️ 按住說話"; }
}
const talkBtn = $("talk");
talkBtn.addEventListener("pointerdown", (e) => { e.preventDefault(); talkBtn.setPointerCapture?.(e.pointerId); setTalk(true); });
for (const ev of ["pointerup", "pointercancel", "lostpointercapture"]) talkBtn.addEventListener(ev, () => setTalk(false));
talkBtn.addEventListener("contextmenu", (e) => e.preventDefault());
addEventListener("blur", () => setTalk(false));

async function go() {
  const code = cleanCode($("code").value);
  if (code.length < 6) { status("請輸入配對碼"); return; }
  history.replaceState(null, "", "#" + code);
  viewer?.stop();
  $("cams").replaceChildren();
  $("talkbar").hidden = true; talking = false;
  viewer = new ShareViewer(onTrack, status);
  viewer.onAudio = onAudio;
  try { await viewer.start(server, code); } catch (e) { status("連線失敗：" + (e.message || e)); }
}

$("go").onclick = go;
$("code").onkeydown = (e) => { if (e.key === "Enter") go(); };
$("full").onclick = () => document.documentElement.requestFullscreen?.().catch(() => {});
addEventListener("pagehide", () => viewer?.stop());
const fromHash = cleanCode(location.hash.slice(1));
if (fromHash) { $("code").value = fromHash; go(); }
