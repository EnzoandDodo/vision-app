// iPhone／iPad：在 LINE、Facebook、Instagram、微信、Google App、Chrome… 裡打開時，強迫改用 Safari 開
// （這些 App 內的瀏覽器不能加入主畫面、相機和麥克風常常不能用、也比較容易當掉）。
// 一般 script（不是 module），放在 <head> 最前面，越早跳越好。
(function () {
  var ua = navigator.userAgent;
  var isIOS = /iPad|iPhone|iPod/.test(ua) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
  if (!isIOS || navigator.standalone === true) return;   // 不是 iPhone／iPad，或是從主畫面打開的
  var url = new URL(location.href);
  var tried = url.searchParams.has("openExternalBrowser");
  // 已經在 Safari：把 LINE 加的參數拿掉就好
  if (url.searchParams.has("openExternalBrowser")) {
    url.searchParams.delete("openExternalBrowser");
    history.replaceState(null, "", url.toString());
  }
  var app = /\bLine\//i.test(ua) ? "LINE" : /FBAN|FBAV|FB_IAB|FBIOS/.test(ua) ? "Facebook" : /Instagram/.test(ua) ? "Instagram"
    : /MicroMessenger/.test(ua) ? "微信" : /\bGSA\//.test(ua) ? "Google App" : /CriOS/.test(ua) ? "Chrome" : /EdgiOS/.test(ua) ? "Edge"
    : /FxiOS/.test(ua) ? "Firefox" : /OPiOS|OPT\//.test(ua) ? "Opera" : /DuckDuckGo/.test(ua) ? "DuckDuckGo"
    : !/Safari\//.test(ua) ? "這個 App" : null;
  if (!app) return;

  var here = location.href.replace(/[?&]openExternalBrowser=1/, "");
  // LINE：網址加 openExternalBrowser=1，LINE 會自己用 Safari 打開
  if (app === "LINE" && !tried) {     // 已經試過還在 LINE 裡：不要一直重新整理，直接顯示說明
    var u = new URL(here); u.searchParams.set("openExternalBrowser", "1");
    location.replace(u.toString());
  }
  // 其他：iOS 17 以後的 x-safari-https:// 會直接叫出 Safari（有些 App 擋掉，就顯示說明）
  var safari = "x-safari-" + here;
  if (app !== "LINE" && app !== "微信") { try { location.href = safari; } catch (e) { /* 被擋 */ } }

  // 沒跳走（被擋、iOS 太舊）：蓋一層說明，不讓在這裡用
  function block() {
    if (document.getElementById("toSafari")) return;
    var d = document.createElement("div");
    d.id = "toSafari";
    d.setAttribute("style", "position:fixed;inset:0;z-index:99999;background:#16305E;color:#fff;font:17px/1.6 -apple-system,system-ui,sans-serif;" +
      "display:flex;flex-direction:column;justify-content:center;padding:32px 28px;box-sizing:border-box;text-align:left");
    var menu = app === "微信" ? "右上角的「⋯」→「在 Safari 中打開」"
      : app === "LINE" ? "右下角的「⋯」或分享 →「用預設瀏覽器開啟」"
      : app === "Chrome" || app === "Edge" || app === "Firefox" || app === "Opera" ? "網址列的分享 →「在 Safari 中打開」，或複製網址貼到 Safari"
      : "右上或右下的「⋯」→「在 Safari 中開啟」或「用外部瀏覽器開啟」";
    d.innerHTML = '<div style="font-size:26px;font-weight:700;margin-bottom:14px">請用 Safari 開啟</div>' +
      '<div style="color:#c9d3e3;margin-bottom:18px">現在是在 ' + app + ' 裡面開啟，相機、麥克風和「加入主畫面」不能用。</div>' +
      '<a id="toSafariGo" href="' + safari.replace(/"/g, "&quot;") + '" style="display:block;text-align:center;background:#fff;color:#16305E;font-weight:700;border-radius:14px;padding:14px;text-decoration:none;margin-bottom:12px">用 Safari 開啟</a>' +
      '<button id="toSafariCopy" style="width:100%;font:inherit;font-weight:700;color:#fff;background:#2a4a85;border:0;border-radius:14px;padding:14px;margin-bottom:18px">複製網址（貼到 Safari）</button>' +
      '<div style="color:#c9d3e3;font-size:15px">按鈕沒反應的話：按' + menu + '。</div>';
    document.body.appendChild(d);
    document.getElementById("toSafariCopy").onclick = function () {
      var b = this;
      var done = function () { b.textContent = "已複製，打開 Safari 貼上網址"; };
      if (navigator.clipboard) navigator.clipboard.writeText(here).then(done, function () { prompt("複製這個網址，貼到 Safari：", here); });
      else prompt("複製這個網址，貼到 Safari：", here);
    };
  }
  function later() { setTimeout(function () { if (!document.hidden) block(); }, app === "LINE" ? 2500 : 1200); }
  if (document.body) later(); else document.addEventListener("DOMContentLoaded", later);
})();
