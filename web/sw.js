// 離線快取：
//  - 模型、執行環境（網址帶 ?h=內容雜湊）：先用快取，沒有才下載 → 只下載一次
//  - 網頁本身：先連網拿最新版，沒網路才用快取
const VERSION = "dev";          // 部署時換成版本號
const VENDOR = "dev";           // 部署時換成執行庫版本（例如 ort-1.31.1_mp-1.5.0）
const APP_CACHE = "app-" + VERSION;
const VENDOR_CACHE = "vendor-" + VENDOR;
const BIG_CACHE = "models-v1";
const SHELL = ["./", "index.html", "style.css", "manifest.webmanifest", "icons/icon-192.png"];

self.addEventListener("install", (e) => {
  e.waitUntil(caches.open(APP_CACHE).then((c) => c.addAll(SHELL)).then(() => self.skipWaiting()));
});

self.addEventListener("activate", (e) => {
  e.waitUntil((async () => {
    for (const k of await caches.keys()) {
      if ((k.startsWith("app-") && k !== APP_CACHE) || (k.startsWith("vendor-") && k !== VENDOR_CACHE)) await caches.delete(k);
    }
    await self.clients.claim();
  })());
});

self.addEventListener("fetch", (e) => {
  const url = new URL(e.request.url);
  if (e.request.method !== "GET" || url.origin !== location.origin) return;
  if (url.searchParams.has("h")) {
    e.respondWith((async () => {
      const cache = await caches.open(BIG_CACHE);
      const hit = await cache.match(e.request);
      if (hit) return hit;
      const r = await fetch(e.request);
      if (r.ok) {
        // 同一個檔案的舊版本刪掉，避免佔空間
        for (const k of await cache.keys()) {
          const u = new URL(k.url);
          if (u.pathname === url.pathname && u.search !== url.search) await cache.delete(k);
        }
        await cache.put(e.request, r.clone());
      }
      return r;
    })());
    return;
  }
  if (url.pathname.includes("/vendor/") && VENDOR !== "dev") {
    // 執行庫（ONNX Runtime、MediaPipe）：版本沒變就一直用快取
    e.respondWith((async () => {
      const cache = await caches.open(VENDOR_CACHE);
      const hit = await cache.match(e.request, { ignoreSearch: true });
      if (hit) return hit;
      const r = await fetch(e.request);
      if (r.ok) await cache.put(e.request, r.clone());
      return r;
    })());
    return;
  }
  e.respondWith((async () => {
    try {
      const r = await fetch(e.request);
      if (r.ok && !url.pathname.includes("/vendor/")) (await caches.open(APP_CACHE)).put(e.request, r.clone());
      return r;
    } catch (err) {
      const hit = await caches.match(e.request, { ignoreSearch: true });
      if (hit) return hit;
      throw err;
    }
  })());
});
