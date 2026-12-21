// Cloudflare Pages Function：介紹簡報「客人的問題」存在雲端（Cloudflare KV，綁定名稱 DECK_Q），換台裝置也看得到。
// 每家店一把「後台鑰匙」（隨機 32 碼，放在請求標頭 x-deck-key）：有鑰匙的裝置才讀寫得到，雲端只存鑰匙的雜湊。
//   GET    /api/deck-q                       → { items: [...] }
//   POST   /api/deck-q   { q, said, why, page, at }   新問題（同樣還沒回答的問題就加次數）
//   PUT    /api/deck-q   { id, answer }       補答案（空字串＝清掉答案）
//   DELETE /api/deck-q?id=…  或  ?answered=1  刪一題／刪掉已回答的
const MAX_BODY = 8 * 1024;
const MAX_ITEMS = 300;

const out = (status, data) =>
  new Response(JSON.stringify(data), { status, headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" } });

async function slot(request, env) {
  if (!env.DECK_Q) return { err: out(503, { error: "雲端還沒設定（Cloudflare KV）" }) };
  const key = request.headers.get("x-deck-key") || "";
  if (!/^[a-f0-9]{32}$/.test(key)) return { err: out(401, { error: "後台鑰匙不對" }) };
  const h = await crypto.subtle.digest("SHA-256", new TextEncoder().encode("deckq:" + key));
  return { name: "q:" + [...new Uint8Array(h)].map((b) => b.toString(16).padStart(2, "0")).join("") };
}
const load = async (env, name) => { try { const a = JSON.parse((await env.DECK_Q.get(name)) || "[]"); return Array.isArray(a) ? a : []; } catch { return []; } };
const store = (env, name, items) => env.DECK_Q.put(name, JSON.stringify(items.slice(-MAX_ITEMS)));
const clip = (v, n) => String(v ?? "").slice(0, n);
const norm = (t) => t.replace(/[\s，。！？、,.!?]/g, "");

export async function onRequest({ request, env }) {
  const s = await slot(request, env);
  if (s.err) return s.err;
  const m = request.method;
  if (m === "GET") return out(200, { items: await load(env, s.name) });
  let body = {};
  if (m === "POST" || m === "PUT") {
    const text = await request.text();
    if (text.length > MAX_BODY) return out(413, { error: "太大" });
    try { body = JSON.parse(text) || {}; } catch { return out(400, { error: "不是 JSON" }); }
  }
  const items = await load(env, s.name);
  if (m === "POST") {
    const q = clip(body.q, 300).trim();
    if (!q) return out(400, { error: "沒有問題" });
    const at = Number.isFinite(+body.at) && +body.at > 0 ? Math.min(+body.at, Date.now()) : Date.now();
    const same = items.find((x) => !x.answer && norm(x.q) === norm(q));
    if (same) { same.count = (same.count || 1) + 1; same.at = Math.max(same.at || 0, at); }
    else items.push({ id: Date.now().toString(36) + Math.random().toString(36).slice(2, 6), q, at, page: Math.max(0, Math.min(99, parseInt(body.page, 10) || 0)),
      said: clip(body.said, 500), why: clip(body.why, 40), count: 1, answer: "" });
    await store(env, s.name, items);
    return out(200, { ok: true });
  }
  if (m === "PUT") {
    const x = items.find((y) => y.id === body.id);
    if (!x) return out(404, { error: "找不到這個問題" });
    x.answer = clip(body.answer, 1000).trim(); x.answeredAt = Date.now();
    await store(env, s.name, items);
    return out(200, { ok: true });
  }
  if (m === "DELETE") {
    const u = new URL(request.url);
    const keep = u.searchParams.get("answered") ? items.filter((x) => !x.answer) : items.filter((x) => x.id !== u.searchParams.get("id"));
    await store(env, s.name, keep);
    return out(200, { ok: true });
  }
  return out(405, { error: "不支援" });
}
