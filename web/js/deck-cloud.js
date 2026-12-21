// 介紹簡報「客人的問題」：存在雲端（/api/deck-q），換台裝置也看得到。一般 script（簡報和後台都用），提供 window.DeckCloud。
// 每家店一把後台鑰匙：第一次用就隨機產生，存在這台裝置；用「?k=鑰匙」的連結打開簡報或後台，那台裝置就連上同一家店。
// 連不上雲端時先存在這台裝置，連上了再補送；雲端還沒設定（伺服器回 503）就只存在這台裝置（和以前一樣）。
(function () {
  const KEY_KEY = "shopDeckKey", PENDING = "shopDeckQuestions", CACHE = "shopDeckQCache";
  const API = "/api/deck-q";
  const read = (k, d) => { try { const v = JSON.parse(localStorage.getItem(k) || "null"); return v ?? d; } catch { return d; } };
  const write = (k, v) => { try { localStorage.setItem(k, JSON.stringify(v)); } catch { /* 存不下 */ } };
  const norm = (t) => String(t || "").replace(/[\s，。！？、,.!?]/g, "");

  // 網址帶 ?k=鑰匙：記下來，然後從網址拿掉（不要留在畫面上或被分享出去）
  try {
    const u = new URL(location.href), k = (u.searchParams.get("k") || "").toLowerCase();
    if (/^[a-f0-9]{32}$/.test(k)) { localStorage.setItem(KEY_KEY, k); u.searchParams.delete("k"); history.replaceState(history.state, "", u.pathname + u.search + u.hash); }
  } catch { /* 舊瀏覽器 */ }
  function key() {
    let k = localStorage.getItem(KEY_KEY) || "";
    if (!/^[a-f0-9]{32}$/.test(k)) {
      const b = new Uint8Array(16); crypto.getRandomValues(b);
      k = [...b].map((x) => x.toString(16).padStart(2, "0")).join("");
      try { localStorage.setItem(KEY_KEY, k); } catch { /* 存不下 */ }
    }
    return k;
  }
  let localOnly = false;   // 伺服器說雲端還沒設定
  async function call(method, body, query = "") {
    const r = await fetch(API + query, { method, headers: { "x-deck-key": key(), ...(body ? { "content-type": "application/json" } : {}) }, body: body ? JSON.stringify(body) : undefined });
    if (r.status === 503) { localOnly = true; throw new Error("雲端還沒設定"); }
    if (!r.ok) throw new Error("HTTP " + r.status);
    localOnly = false;
    return r.json();
  }
  // ---- 只存在這台裝置的時候（雲端還沒設定）：和雲端一樣的操作，改在本機做 ----
  const pending = () => { const a = read(PENDING, []); return Array.isArray(a) ? a : []; };
  function localAdd(list, x) {
    const same = list.find((y) => !y.answer && norm(y.q) === norm(x.q));
    if (same) { same.count = (same.count || 1) + 1; same.at = Math.max(same.at || 0, x.at); }
    else list.push({ id: Date.now().toString(36) + Math.random().toString(36).slice(2, 6), count: 1, answer: "", ...x });
    return list.slice(-300);
  }
  /** 把還沒送上雲端的問題補送 */
  async function flush() {
    const list = pending().filter((x) => !x.answer);
    if (!list.length || localOnly) return;
    const left = [];
    for (const x of list) {
      try { for (let n = 0; n < (x.count || 1); n++) await call("POST", { q: x.q, said: x.said, why: x.why, page: x.page, at: x.at }); }
      catch { left.push(x); if (localOnly) { left.push(...list.slice(list.indexOf(x) + 1)); break; } }
    }
    write(PENDING, [...pending().filter((x) => x.answer), ...left]);
  }
  const DeckCloud = {
    key,
    get localOnly() { return localOnly; },
    linkFor: (page) => `${location.origin}/${page}?k=${key()}`,
    /** 新問題：先存本機，再送雲端 */
    async add(x) {
      write(PENDING, localAdd(pending(), { q: x.q, said: x.said || "", why: x.why || "", page: x.page || 0, at: Date.now() }));
      try { await flush(); } catch { /* 下次再送 */ }
    },
    /** 全部問題：{ items, cloud, error } */
    async list() {
      try {
        await flush().catch(() => {});
        const { items } = await call("GET");
        write(CACHE, items);
        const extra = pending().filter((x) => !x.answer);   // 還沒送上去的也列出來
        return { items: [...items, ...extra.map((x) => ({ ...x, pending: true }))], cloud: true };
      } catch (e) {
        if (localOnly) return { items: pending(), cloud: false, error: e.message, localOnly: true };
        return { items: [...read(CACHE, []), ...pending().filter((x) => !x.answer).map((x) => ({ ...x, pending: true }))], cloud: false, error: e.message };
      }
    },
    async answer(id, text) {
      if (localOnly) { const a = pending(); const x = a.find((y) => y.id === id); if (x) { x.answer = text; x.answeredAt = Date.now(); write(PENDING, a); } return; }
      await call("PUT", { id, answer: text });
    },
    async remove(id) {
      write(PENDING, pending().filter((x) => x.id !== id));
      if (!localOnly) await call("DELETE", null, "?id=" + encodeURIComponent(id));
    },
    async clearAnswered() {
      write(PENDING, pending().filter((x) => !x.answer));
      if (!localOnly) await call("DELETE", null, "?answered=1");
    },
    /** 店家補過答案的問答（給 AI 參考）：雲端的優先，連不上就用上次存的 */
    answered() { return [...read(CACHE, []), ...pending()].filter((x) => x.answer && String(x.answer).trim()); },
    refresh() { return DeckCloud.list().catch(() => null); },
  };
  window.DeckCloud = DeckCloud;
})();
