// 網頁版的更新提醒：定時（和回到畫面時）讀 version.json，版本不同就在上方顯示「有新版本」，按了重新載入。
// 網頁本身是「先連網」，重新載入就是最新版；模型沒變不會重新下載。
import { VERSION } from "./version.js";
import { h, sheet, toast } from "./ui.js";

const CHECK_EVERY_MS = 30 * 60_000;
let lastCheck = 0;
let latest = null;          // {version, notes}
let beforeReload = null;    // 例如錄影中先停止存檔

export function initUpdateCheck({ banner, onBeforeReload }) {
  beforeReload = onBeforeReload;
  banner.addEventListener("click", showUpdateSheet);
  const run = () => check().then(() => render(banner));
  if (VERSION === "dev") return;          // 開發中不檢查
  run();
  setInterval(run, CHECK_EVERY_MS);
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && Date.now() - lastCheck > 5 * 60_000) run();
  });
}

async function check() {
  lastCheck = Date.now();
  try {
    const r = await fetch("version.json?t=" + Date.now(), { cache: "no-store" });
    if (!r.ok) return null;
    const v = await r.json();
    latest = v.version && v.version !== VERSION ? v : null;
  } catch { /* 沒網路：下次再查 */ }
  return latest;
}

function render(banner) {
  if (!latest) { banner.hidden = true; return; }
  banner.textContent = `⬆ 有新版本 ${latest.version}　點這裡更新`;
  banner.hidden = false;
}

export function showUpdateSheet() {
  if (!latest) return;
  sheet(`有新版本：${latest.version}`, [
    h("p", { class: "note" }, `目前版本：${VERSION}`),
    latest.notes ? h("p", { style: "white-space:pre-line" }, latest.notes) : null,
    h("p", { class: "note" }, "網頁版更新只要重新載入（幾秒鐘）。名單、設定、錄影都會保留，模型沒變不會重新下載。"),
  ], [{ label: "稍後" }, { label: "立即更新", kind: "primary", onClick: reloadToUpdate }]);
}

export async function reloadToUpdate() {
  toast("更新中…");
  try { await beforeReload?.(); } catch { /* 不擋更新 */ }
  try { await (await navigator.serviceWorker?.getRegistration())?.update(); } catch { /* 沒有 service worker */ }
  location.reload();
}

/** 設定裡的「檢查更新」 */
export async function checkUpdateNow(banner) {
  if (VERSION === "dev") { toast("開發版不檢查更新"); return; }
  toast("檢查更新中…");
  const v = await check();
  render(banner);
  if (v) showUpdateSheet(); else toast("已經是最新版");
}

export const updateInfo = () => latest;
