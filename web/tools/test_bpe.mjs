// 檢查網頁的 CLAP 斷詞（js/bpe.js）和 Python tokenizers 結果完全相同（CI 在 export_clap.py 之後跑）
// 用法：node test_bpe.mjs clap_bpe.json bpe_samples.json
import fs from "node:fs";
import { BpeTokenizer } from "../js/bpe.js";

const [bpePath, samplesPath] = process.argv.slice(2);
const tok = new BpeTokenizer(JSON.parse(fs.readFileSync(bpePath)));
const samples = JSON.parse(fs.readFileSync(samplesPath));
let bad = 0;
for (const [s, ref] of samples) {
  const got = tok.encode(s);
  if (got.join() !== ref.join()) { bad++; console.log("不同：", s, got.join(), "≠", ref.join()); }
}
console.log(`斷詞比對：${samples.length - bad}/${samples.length} 相同`);
if (bad) process.exit(1);
