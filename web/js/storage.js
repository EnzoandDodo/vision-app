// 本機儲存：IndexedDB（資料只在這台裝置的這個瀏覽器裡，不會上傳）
// 人臉／寵物特徵用 AES-256-GCM 加密；金鑰由瀏覽器產生、設定成「不可匯出」，存在 IndexedDB。

const DB_NAME = "vision-app";
const STORES = ["kv", "blobs"];
let dbPromise = null;

function db() {
  if (!dbPromise) {
    dbPromise = new Promise((resolve, reject) => {
      const req = indexedDB.open(DB_NAME, 1);
      req.onupgradeneeded = () => { for (const s of STORES) req.result.createObjectStore(s); };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
  }
  return dbPromise;
}

function tx(store, mode, fn) {
  return db().then((d) => new Promise((resolve, reject) => {
    const t = d.transaction(store, mode);
    const r = fn(t.objectStore(store));
    t.oncomplete = () => resolve(r?.result);
    t.onerror = () => reject(t.error);
    t.onabort = () => reject(t.error);
  }));
}

export const idb = {
  get: (store, key) => tx(store, "readonly", (s) => s.get(key)),
  set: (store, key, value) => tx(store, "readwrite", (s) => s.put(value, key)),
  del: (store, key) => tx(store, "readwrite", (s) => s.delete(key)),
  keys: (store) => tx(store, "readonly", (s) => s.getAllKeys()),
};

// ---- 加密 ----
let keyPromise = null;
function key() {
  if (!keyPromise) {
    keyPromise = (async () => {
      let k = await idb.get("kv", "crypto_key");
      if (!k) {
        k = await crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, ["encrypt", "decrypt"]);
        await idb.set("kv", "crypto_key", k);
      }
      return k;
    })();
  }
  return keyPromise;
}

export async function saveEncrypted(name, obj) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const plain = new TextEncoder().encode(JSON.stringify(obj));
  const enc = await crypto.subtle.encrypt({ name: "AES-GCM", iv }, await key(), plain);
  await idb.set("kv", name, { iv, data: new Uint8Array(enc) });
}

export async function loadEncrypted(name) {
  const rec = await idb.get("kv", name);
  if (!rec) return null;
  const plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv: rec.iv }, await key(), rec.data);
  return JSON.parse(new TextDecoder().decode(plain));
}

// Float32Array ⇄ base64（存特徵向量用）
export function f32ToB64(v) {
  const b = new Uint8Array(v.buffer, v.byteOffset, v.byteLength);
  let s = "";
  for (let i = 0; i < b.length; i += 0x8000) s += String.fromCharCode(...b.subarray(i, i + 0x8000));
  return btoa(s);
}
export function b64ToF32(s) {
  const b = Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
  return new Float32Array(b.buffer);
}

/** 已登記的人臉（或寵物）特徵；只存數字、加密、只在這台裝置 */
export class EmbeddingDB {
  constructor(name, threshold) { this.name = name; this.threshold = threshold; this.people = []; }

  async load() {
    try {
      const d = await loadEncrypted(this.name);
      this.people = (d?.people || []).map((p) => ({ name: p.name, samples: p.samples.map(b64ToF32) }));
    } catch (e) {
      console.error("讀取名單失敗，從空白開始", e);
      this.people = [];
    }
    return this;
  }

  async save() {
    await saveEncrypted(this.name, { version: 1, people: this.people.map((p) => ({ name: p.name, samples: p.samples.map(f32ToB64) })) });
  }

  names() { return this.people.map((p) => p.name); }
  count() { return this.people.length; }
  async add(name, samples) { this.people = this.people.filter((p) => p.name !== name); this.people.push({ name, samples }); await this.save(); }
  async remove(name) { this.people = this.people.filter((p) => p.name !== name); await this.save(); }
  async clear() { this.people = []; await idb.del("kv", this.name); }

  static dot(a, b) { let s = 0; for (let i = 0; i < a.length; i++) s += a[i] * b[i]; return s; }

  /** 最像的人；低於門檻或和第二像的差距不夠 → null */
  match(emb, filter = () => true, margin = 0) {
    let best = null, second = -1;
    for (const p of this.people) {
      if (!filter(p.name)) continue;
      let mine = -1;
      for (const s of p.samples) mine = Math.max(mine, EmbeddingDB.dot(s, emb));
      if (!best || mine > best.similarity) {
        if (best) second = best.similarity;
        best = { name: p.name, similarity: mine };
      } else if (mine > second) second = mine;
    }
    if (!best || best.similarity < this.threshold) return null;
    if (second >= 0 && best.similarity - second < margin) return null;
    return best;
  }

  bestSimilarity(emb, filter = () => true) {
    let best = -1;
    for (const p of this.people) if (filter(p.name)) for (const s of p.samples) best = Math.max(best, EmbeddingDB.dot(s, emb));
    return best;
  }
}

export function l2normalize(v) {
  let n = 0;
  for (const x of v) n += x * x;
  n = Math.sqrt(n);
  const out = new Float32Array(v.length);
  if (n > 0) for (let i = 0; i < v.length; i++) out[i] = v[i] / n;
  return out;
}
