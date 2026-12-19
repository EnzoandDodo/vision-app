// 物體追蹤（和 Android 版 ObjectTracker.kt 相同的規則）：
// 同類別、重疊 > 0.3 視為同一個東西；連續 2 幀或分數 ≥ 0.6 才顯示；4 幀沒看到才移除；框做平滑。
const IOU_MATCH = 0.3, CONFIRM_HITS = 2, INSTANT_SCORE = 0.6, MAX_MISSES = 3, SMOOTH = 0.6;

export function iou(a, b) {
  const iw = Math.max(0, Math.min(a.right, b.right) - Math.max(a.left, b.left));
  const ih = Math.max(0, Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top));
  const inter = iw * ih;
  const union = (a.right - a.left) * (a.bottom - a.top) + (b.right - b.left) * (b.bottom - b.top) - inter;
  return union <= 0 ? 0 : inter / union;
}

export class ObjectTracker {
  constructor(startId = 1) { this.tracks = []; this.nextId = startId; }

  update(dets) {
    const matched = new Set();
    const fresh = [];
    for (const d of [...dets].sort((a, b) => b.score - a.score)) {
      let best = null, bestIou = IOU_MATCH;
      for (const t of this.tracks) {
        if (t.cls !== d.cls || matched.has(t)) continue;
        const v = iou(t, d);
        if (v > bestIou) { bestIou = v; best = t; }
      }
      if (best) {
        best.left += SMOOTH * (d.left - best.left);
        best.top += SMOOTH * (d.top - best.top);
        best.right += SMOOTH * (d.right - best.right);
        best.bottom += SMOOTH * (d.bottom - best.bottom);
        best.score = d.score; best.hits++; best.misses = 0;
        matched.add(best);
      } else {
        fresh.push({ id: this.nextId++, cls: d.cls, score: d.score, left: d.left, top: d.top,
          right: d.right, bottom: d.bottom, hits: 1, misses: 0, confirmed: false });
      }
    }
    this.tracks = this.tracks.filter((t) => matched.has(t) || ++t.misses <= MAX_MISSES);
    this.tracks.push(...fresh);
    const out = [];
    for (const t of this.tracks) {
      const newly = !t.confirmed && t.misses === 0 && (t.hits >= CONFIRM_HITS || t.score >= INSTANT_SCORE);
      if (newly) t.confirmed = true;
      if (t.confirmed) {
        out.push({ id: t.id, cls: t.cls, score: t.score, left: t.left, top: t.top,
          right: t.right, bottom: t.bottom, isNew: newly });
      }
    }
    return out;
  }

  clear() { this.tracks = []; }
}
