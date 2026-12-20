// Cloudflare Pages Function：鸚鵡「AI 回覆」的內建金鑰轉接。
// App 和網頁版沒填自己的金鑰時打這裡；金鑰只放在 Cloudflare 的環境變數（GEMINI_API_KEY、GROQ_API_KEY），不會出現在程式或網頁裡。
//   POST /api/ai/gemini/<模型>   → generativelanguage.googleapis.com …/models/<模型>:generateContent
//   POST /api/ai/groq            → api.groq.com/openai/v1/chat/completions
// 防濫用：只轉這兩個網址、限制模型名稱、請求大小和回覆長度；額度用完時 Google／Groq 會回 429。
const MAX_BODY = 48 * 1024;
const MAX_TOKENS = 2048;

const json = (status, message) =>
  new Response(JSON.stringify({ error: { message } }), { status, headers: { "content-type": "application/json; charset=utf-8" } });

export async function onRequestPost({ request, env, params }) {
  const [provider, model] = params.path || [];
  const text = await request.text();
  if (text.length > MAX_BODY) return json(413, "請求太大");
  let body;
  try { body = JSON.parse(text); } catch { return json(400, "不是 JSON"); }

  if (provider === "gemini") {
    if (!env.GEMINI_API_KEY) return json(503, "內建的 Gemini 金鑰還沒設定");
    if (!/^(gemini|gemma)[a-z0-9.\-]*$/.test(model || "")) return json(400, "模型名稱不對");
    body.generationConfig = { ...(body.generationConfig || {}) };
    body.generationConfig.maxOutputTokens = Math.min(body.generationConfig.maxOutputTokens || MAX_TOKENS, MAX_TOKENS);
    return forward(`https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent`,
      { "x-goog-api-key": env.GEMINI_API_KEY }, body);
  }
  if (provider === "groq") {
    if (!env.GROQ_API_KEY) return json(503, "內建的 Groq 金鑰還沒設定");
    if (!/^[a-z0-9.\-/_]+$/i.test(body.model || "")) return json(400, "模型名稱不對");
    body.max_tokens = Math.min(body.max_tokens || MAX_TOKENS, MAX_TOKENS);
    delete body.stream;
    return forward("https://api.groq.com/openai/v1/chat/completions", { authorization: "Bearer " + env.GROQ_API_KEY }, body);
  }
  return json(404, "沒有這個 AI");
}

async function forward(url, headers, body) {
  const r = await fetch(url, { method: "POST", headers: { "content-type": "application/json", ...headers }, body: JSON.stringify(body) });
  return new Response(await r.text(), { status: r.status, headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" } });
}
