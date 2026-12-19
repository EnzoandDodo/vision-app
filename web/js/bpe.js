// RoBERTa 的 byte-level BPE 斷詞（CLAP 文字模型用）。和 HuggingFace tokenizers 的結果比對過。
// 規則：ByteLevel（不加前置空白）→ BPE 合併 → 前後加 <s>(0) </s>(2)
const PAT = /'s|'t|'re|'ve|'m|'ll|'d| ?\p{L}+| ?\p{N}+| ?[^\s\p{L}\p{N}]+|\s+(?!\S)|\s+/gu;

function bytesToUnicode() {
  const bs = [];
  for (let i = 33; i <= 126; i++) bs.push(i);
  for (let i = 161; i <= 172; i++) bs.push(i);
  for (let i = 174; i <= 255; i++) bs.push(i);
  const cs = [...bs];
  let n = 0;
  for (let b = 0; b < 256; b++) if (!bs.includes(b)) { bs.push(b); cs.push(256 + n); n++; }
  const map = new Map();
  bs.forEach((b, i) => map.set(b, String.fromCharCode(cs[i])));
  return map;
}

export class BpeTokenizer {
  /** data: {vocab: {token: id}, merges: ["a b", ...]} */
  constructor(data) {
    this.vocab = data.vocab;
    this.ranks = new Map(data.merges.map((m, i) => [m, i]));
    this.byteMap = bytesToUnicode();
    this.cache = new Map();
    this.enc = new TextEncoder();
  }

  bpe(token) {
    const hit = this.cache.get(token);
    if (hit) return hit;
    let word = [...token];
    while (word.length > 1) {
      let best = null, bestRank = Infinity;
      for (let i = 0; i < word.length - 1; i++) {
        const r = this.ranks.get(word[i] + " " + word[i + 1]);
        if (r !== undefined && r < bestRank) { bestRank = r; best = i; }
      }
      if (best === null) break;
      const a = word[best], b = word[best + 1];
      const next = [];
      for (let i = 0; i < word.length;) {
        if (i < word.length - 1 && word[i] === a && word[i + 1] === b) { next.push(a + b); i += 2; } else { next.push(word[i]); i++; }
      }
      word = next;
    }
    this.cache.set(token, word);
    return word;
  }

  /** 回傳 token id 陣列（含 <s> </s>），最長 maxLen */
  encode(text, maxLen = 77) {
    const ids = [0];
    for (const m of text.matchAll(PAT)) {
      const mapped = [...this.enc.encode(m[0])].map((b) => this.byteMap.get(b)).join("");
      for (const t of this.bpe(mapped)) ids.push(this.vocab[t] ?? 3);
    }
    ids.length = Math.min(ids.length, maxLen - 1);
    ids.push(2);
    return ids;
  }
}
