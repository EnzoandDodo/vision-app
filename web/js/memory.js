// 助理的記憶：每個登記的家人各自一份（「記住我喜歡喝無糖咖啡」），只存在這個瀏覽器（localStorage）。
// 那個人在鏡頭前跟助理說話時，才把他的記憶附在問題裡送給雲端 AI；別人的記憶不送。
// 「回到預設值」不會刪；刪除家人時一起刪。和 Android 版 PersonMemory.kt 相同規則。
const KEY = "person_memory";
export const MAX_PER_PERSON = 30;
export const MAX_LEN = 60;
const ALL = new Set(["全部", "所有", "全部記憶", "所有記憶", "all"]);

function load() {
  try { return JSON.parse(localStorage.getItem(KEY) || "{}") || {}; } catch { return {}; }
}
function save(m) {
  for (const k of Object.keys(m)) if (!m[k]?.length) delete m[k];
  try { localStorage.setItem(KEY, JSON.stringify(m)); } catch {}
}

export const personMemory = {
  people: () => Object.keys(load()).filter((k) => load()[k]?.length).sort(),
  get: (person) => load()[person] || [],
  count: () => Object.values(load()).reduce((n, a) => n + (a?.length || 0), 0),
  /** 記住一件事（同樣的話不重複記；超過上限丟掉最舊的）。回傳實際存的文字，空的回傳 null */
  add(person, text) {
    const t = String(text || "").trim().slice(0, MAX_LEN);
    if (!t) return null;
    const m = load();
    m[person] = [...(m[person] || []).filter((x) => x.text !== t), { text: t, time: Date.now() }].slice(-MAX_PER_PERSON);
    save(m);
    return t;
  },
  /** 忘掉：「全部」清掉這個人的所有記憶；否則刪掉包含這段文字（或被它包含）的記憶。回傳刪了幾條 */
  forget(person, what) {
    const m = load();
    const list = m[person] || [];
    const w = String(what || "").trim();
    const keep = !w || ALL.has(w) ? [] : list.filter((x) => !(x.text.includes(w) || w.includes(x.text)));
    m[person] = keep;
    save(m);
    return list.length - keep.length;
  },
  remove(person, index) {
    const m = load();
    if (m[person] && index >= 0 && index < m[person].length) { m[person].splice(index, 1); save(m); }
  },
  clear(person) { const m = load(); delete m[person]; save(m); },
};
