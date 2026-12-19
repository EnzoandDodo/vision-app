// 提醒「安裝到主畫面」：iPhone/iPad 教用 Safari 分享選單；Android／電腦的 Chrome、Edge 直接跳出安裝。
// 已經從主畫面開啟（standalone）就不提醒。按「不再提醒」之後只在設定裡看得到。
import { h, sheet, toast } from "./ui.js";

const DISMISS_KEY = "installHintDismissed";
let deferredPrompt = null;
const listeners = new Set();

window.addEventListener("beforeinstallprompt", (e) => {
  e.preventDefault();                 // 不要瀏覽器自己的小橫幅，改用我們的提醒
  deferredPrompt = e;
  listeners.forEach((f) => f());
});
window.addEventListener("appinstalled", () => {
  deferredPrompt = null;
  localStorage.setItem(DISMISS_KEY, "1");
  toast("已安裝，之後可以從主畫面的圖示開啟", 3500);
  listeners.forEach((f) => f());
});

const ua = navigator.userAgent;
export const isStandalone = () =>
  matchMedia("(display-mode: standalone)").matches || matchMedia("(display-mode: fullscreen)").matches || navigator.standalone === true;
const isIOS = /iPad|iPhone|iPod/.test(ua) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
// App 內建的瀏覽器（LINE、Facebook、Instagram、微信、Google App…）不能加入主畫面
const inAppName = () => {
  if (/\bLine\//i.test(ua)) return "LINE";
  if (/FBAN|FBAV|FB_IAB/.test(ua)) return "Facebook";
  if (/Instagram/.test(ua)) return "Instagram";
  if (/MicroMessenger/.test(ua)) return "微信";
  if (/\bGSA\//.test(ua)) return "Google App";
  if (isIOS && !/Safari\//.test(ua) && !/CriOS|FxiOS|EdgiOS/.test(ua)) return "這個 App";
  return null;
};

/** 回傳 {kind, title, steps[], canPrompt} */
function guide() {
  const app = inAppName();
  if (app) return {
    kind: "inapp",
    title: `用 ${isIOS ? "Safari" : "Chrome"} 開啟再安裝`,
    steps: [
      `現在是在 ${app} 裡面的瀏覽器，不能加入主畫面，也比較容易當掉。`,
      `按右上或右下的「⋯」或「分享」→ 選「用 ${isIOS ? "Safari " : "瀏覽器"}開啟」。`,
      "或按下面的「複製網址」，再貼到 " + (isIOS ? "Safari" : "Chrome") + "。",
    ],
  };
  if (deferredPrompt) return {
    kind: "prompt",
    title: "安裝到主畫面",
    steps: ["安裝後就像 App 一樣：全螢幕、從主畫面圖示開啟、沒有網路也能用。"],
    canPrompt: true,
  };
  if (isIOS) return {
    kind: "ios",
    title: "加入主畫面",
    steps: [
      "按 Safari 的「分享」按鈕（方框加向上箭頭；在下方或網址列右邊的「⋯」裡）。",
      "往下找「加入主畫面」。",
      "按右上角「加入」。之後從主畫面的「即時辨識」圖示開啟：全螢幕、比較穩，沒網路也能用。",
    ],
  };
  return {
    kind: "other",
    title: "安裝到主畫面",
    steps: ["在瀏覽器選單找「安裝應用程式」或「加到主畫面」。Android 建議直接用 Android App，速度更快、能背景監看。"],
  };
}

async function doInstall() {
  if (!deferredPrompt) return;
  const p = deferredPrompt;
  deferredPrompt = null;
  p.prompt();
  const { outcome } = await p.userChoice.catch(() => ({ outcome: "dismissed" }));
  if (outcome !== "accepted") toast("可以之後在「設定 → 安裝到主畫面」再安裝");
  listeners.forEach((f) => f());
}

function copyUrl() {
  const url = location.origin + location.pathname;
  (navigator.clipboard?.writeText(url) ?? Promise.reject())
    .then(() => toast("已複製網址，請貼到瀏覽器開啟"))
    .catch(() => toast(url, 6000));
}

function actionButtons(g) {
  if (g.canPrompt) return [h("button", { class: "btn primary", onclick: doInstall }, "安裝")];
  if (g.kind === "inapp") return [h("button", { class: "btn primary", onclick: copyUrl }, "複製網址")];
  return [];
}

/** 開始畫面上的提醒卡片 */
export function mountInstallHint(container) {
  const render = () => {
    container.replaceChildren();
    if (isStandalone() || localStorage.getItem(DISMISS_KEY) === "1" || sessionStorage.getItem(DISMISS_KEY)) return;
    const g = guide();
    if (g.kind === "other") return;        // 不確定怎麼裝的瀏覽器就不打擾，設定裡還看得到
    container.append(h("div", { class: "installHint" },
      h("b", {}, "📲 " + g.title),
      g.steps.length > 1 ? h("ol", {}, g.steps.map((s) => h("li", {}, s))) : h("p", {}, g.steps[0]),
      h("div", { class: "buttons" },
        h("button", { class: "btn", onclick: () => { localStorage.setItem(DISMISS_KEY, "1"); render(); } }, "不再提醒"),
        h("button", { class: "btn", onclick: () => { sessionStorage.setItem(DISMISS_KEY, "1"); render(); } }, "稍後"),
        ...actionButtons(g))));
  };
  listeners.add(render);
  render();
}

/** 設定裡的「安裝到主畫面」說明（不管有沒有按過不再提醒） */
export function showInstallGuide() {
  if (isStandalone()) { toast("已經是從主畫面開啟的了"); return; }
  const g = guide();
  sheet(g.title, [g.steps.length > 1 ? h("ol", { class: "steps" }, g.steps.map((s) => h("li", {}, s))) : h("p", {}, g.steps[0])],
    [{ label: "關閉" },
      ...(g.canPrompt ? [{ label: "安裝", kind: "primary", onClick: doInstall }] : []),
      ...(g.kind === "inapp" ? [{ label: "複製網址", kind: "primary", keepOpen: true, onClick: copyUrl }] : [])]);
}
