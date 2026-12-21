// 商店模式人潮熱區圖（和 Android 版 Heatmap.kt 相同規則）：客人（不是店員）在畫面哪裡停留、待多久（秒），
// 每天一張 32×24 的格子，留 30 天，存在這個瀏覽器（localStorage）。背景是「沒有人的時候」拍的畫面（不會拍到客人）。
export const W = 32, H = 24, KEEP_DAYS = 30;
const KEY = "shop_heatmap", BG_KEY = "shop_heat_bg";
const dayOf = (t) => { const d = new Date(t); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`; };

export function where(x, y) {
  const h = x < 1 / 3 ? "左" : x < 2 / 3 ? "中" : "右", v = y < 1 / 3 ? "上" : y < 2 / 3 ? "中" : "下";
  return h === "中" && v === "中" ? "中間" : h === "中" ? "中" + v : v === "中" ? h + "邊" : h + v;
}

function color(t) {
  const stops = [[0, 0, 255], [0, 220, 255], [0, 220, 0], [255, 230, 0], [255, 0, 0]];
  const p = Math.min(1, Math.max(0, t)) * (stops.length - 1), i = Math.min(Math.floor(p), stops.length - 2), f = p - i;
  return stops[i].map((a, k) => Math.round(a + (stops[i + 1][k] - a) * f));
}

export function blur(g) {
  let a = g;
  for (let r = 0; r < 2; r++) {
    const b = new Float32Array(W * H);
    for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) {
      let s = 0, n = 0;
      for (let dy = -1; dy <= 1; dy++) for (let dx = -1; dx <= 1; dx++) {
        const xx = x + dx, yy = y + dy;
        if (xx >= 0 && xx < W && yy >= 0 && yy < H) { s += a[yy * W + xx]; n++; }
      }
      b[y * W + x] = s / n;
    }
    a = b;
  }
  return a;
}

export class Heatmap {
  constructor(store = globalThis.localStorage) {
    this.store = store; this.days = {}; this.dirtyAt = 0; this.savedAt = 0;
    try { this.days = JSON.parse(store?.getItem(KEY) || "{}"); } catch { this.days = {}; }
    try { this.bgAt = JSON.parse(store?.getItem(BG_KEY) || "null")?.at || 0; } catch { this.bgAt = 0; }
  }
  /** 這一幀的客人（框中心 0..1，[{x,y}]），各加 dtMs */
  add(points, dtMs, now = Date.now()) {
    if (!points.length || dtMs <= 0) return;
    const g = (this.days[dayOf(now)] ??= new Array(W * H).fill(0));
    for (const { x, y } of points) {
      const cx = Math.min(W - 1, Math.max(0, Math.floor(x * W))), cy = Math.min(H - 1, Math.max(0, Math.floor(y * H)));
      g[cy * W + cx] += dtMs / 1000;
    }
    this.dirtyAt = now;
    if (now - this.savedAt > 60000) this.save(now);
  }
  grid(n, now = Date.now()) {
    const out = new Float32Array(W * H);
    for (let i = 0; i < n; i++) { const g = this.days[dayOf(now - i * 86400000)]; if (g) for (let k = 0; k < g.length; k++) out[k] += g[k]; }
    return out;
  }
  describe(g) {
    const total = g.reduce((a, b) => a + b, 0);
    if (total < 1) return "還沒有資料（商店模式開著、有客人時才會記）";
    const nine = new Array(9).fill(0);
    for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) nine[Math.floor(y * 3 / H) * 3 + Math.floor(x * 3 / W)] += g[y * W + x];
    const order = [...nine.keys()].sort((a, b) => nine[b] - nine[a]);
    const name = (i) => where((i % 3 + 0.5) / 3, (Math.floor(i / 3) + 0.5) / 3), pct = (i) => Math.floor(nine[i] * 100 / total);
    return `最多人停留：畫面${name(order[0])}（${pct(order[0])}%），其次${name(order[1])}（${pct(order[1])}%）；最少：${name(order[8])}（${pct(order[8])}%）。共 ${Math.max(1, Math.floor(total / 60))} 人·分鐘`;
  }
  /** 畫到 canvas：背景（沒有就深灰）＋半透明顏色 */
  async render(g, width = 640) {
    const bg = await this.background();
    const height = bg ? Math.round(width * bg.height / bg.width) : Math.round(width * 3 / 4);
    const c = document.createElement("canvas"); c.width = width; c.height = height;
    const ctx = c.getContext("2d");
    if (bg) ctx.drawImage(bg, 0, 0, width, height); else { ctx.fillStyle = "#28282e"; ctx.fillRect(0, 0, width, height); }
    const b = blur(g), max = Math.max(...b);
    if (max <= 0) return c;
    const cells = document.createElement("canvas"); cells.width = W; cells.height = H;
    const cc = cells.getContext("2d"), img = cc.createImageData(W, H);
    for (let k = 0; k < W * H; k++) {
      const t = b[k] / max;
      if (t < 0.05) continue;
      const [r, gg, bb] = color(t);
      img.data.set([r, gg, bb, Math.round(70 + 130 * t)], k * 4);
    }
    cc.putImageData(img, 0, 0);
    ctx.imageSmoothingEnabled = true;
    ctx.drawImage(cells, 0, 0, width, height);
    return c;
  }
  /** 沒有人的時候拍一張背景（video 或 canvas） */
  saveBackground(source, sw, sh) {
    try {
      const s = 480 / Math.max(sw, sh), c = document.createElement("canvas");
      c.width = Math.round(sw * s); c.height = Math.round(sh * s);
      c.getContext("2d").drawImage(source, 0, 0, c.width, c.height);
      this.bgAt = Date.now();
      this.store?.setItem(BG_KEY, JSON.stringify({ at: this.bgAt, url: c.toDataURL("image/jpeg", 0.75) }));
    } catch (e) { console.warn("存熱區背景失敗", e); }
  }
  background() {
    let url = null;
    try { url = JSON.parse(this.store?.getItem(BG_KEY) || "null")?.url; } catch { /* 沒有 */ }
    if (!url) return Promise.resolve(null);
    return new Promise((ok) => { const im = new Image(); im.onload = () => ok(im); im.onerror = () => ok(null); im.src = url; });
  }
  clear() { this.days = {}; this.save(); this.store?.removeItem(BG_KEY); this.bgAt = 0; }
  save(now = Date.now()) {
    const cut = dayOf(now - KEEP_DAYS * 86400000);
    for (const k of Object.keys(this.days)) if (k < cut) delete this.days[k];
    const out = {};
    for (const [k, g] of Object.entries(this.days)) out[k] = g.map((v) => Math.round(v * 10) / 10);
    try { this.store?.setItem(KEY, JSON.stringify(out)); this.savedAt = now; } catch (e) { console.warn("存熱區失敗", e); }
  }
  saveIfDirty() { if (this.dirtyAt > this.savedAt) this.save(); }
}
