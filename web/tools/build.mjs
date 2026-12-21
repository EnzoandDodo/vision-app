// 產生要部署的網站到 web/dist/：網頁、執行庫（從 node_modules 複製；超過 24 MiB 的檔案分塊）、模型、版本號。
// 用法：node tools/build.mjs [版本號]
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";

const WEB = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const NM = path.join(WEB, "node_modules");
const DIST = path.join(WEB, "dist");
const VENDOR = path.join(DIST, "vendor");
const CHUNK = 24 * 1024 * 1024;
const version = process.argv[2] || "dev";

const pkgVersion = (name) => JSON.parse(fs.readFileSync(path.join(NM, name, "package.json"))).version;
const copy = (src, dst) => { fs.mkdirSync(path.dirname(dst), { recursive: true }); fs.copyFileSync(src, dst); };
const walk = (d) => fs.readdirSync(d, { withFileTypes: true }).flatMap((e) => (e.isDirectory() ? walk(path.join(d, e.name)) : [path.join(d, e.name)]));

fs.rmSync(DIST, { recursive: true, force: true });

// 網頁本身
for (const f of ["index.html", "view.html", "shop-deck.html", "deck-questions.html", "style.css", "manifest.webmanifest", "sw.js", "_headers"]) copy(path.join(WEB, f), path.join(DIST, f));
for (const d of ["js", "icons"]) for (const f of walk(path.join(WEB, d))) copy(f, path.join(DIST, path.relative(WEB, f)));

// 模型（scripts/export_web_models.py 產生）
const MODELS = path.join(WEB, "models");
if (!fs.existsSync(path.join(MODELS, "manifest.json"))) throw new Error("還沒有 web/models/（先跑 scripts/export_web_models.py）");
const manifest = JSON.parse(fs.readFileSync(path.join(MODELS, "manifest.json")));
for (const [name, m] of Object.entries(manifest)) for (const f of m.parts || [name]) copy(path.join(MODELS, f), path.join(DIST, "models", f));
copy(path.join(MODELS, "manifest.json"), path.join(DIST, "models", "manifest.json"));

// ONNX Runtime Web：ort.min（WebGPU + WebAssembly），用 JSEP 版的 wasm
const ORT = path.join(NM, "onnxruntime-web", "dist");
for (const f of ["ort.min.mjs", "ort-wasm-simd-threaded.jsep.mjs"]) copy(path.join(ORT, f), path.join(VENDOR, "ort", f));
const wasm = fs.readFileSync(path.join(ORT, "ort-wasm-simd-threaded.jsep.wasm"));
const parts = [];
for (let i = 0; i < wasm.length; i += CHUNK) {
  const name = `ort-wasm-simd-threaded.jsep.wasm.part${i / CHUNK}`;
  fs.writeFileSync(path.join(VENDOR, "ort", name), wasm.subarray(i, i + CHUNK));
  parts.push(name);
}
fs.writeFileSync(path.join(VENDOR, "ort", "wasm.json"), JSON.stringify({
  size: wasm.length, sha256: crypto.createHash("sha256").update(wasm).digest("hex"), parts,
}));

// MediaPipe Tasks Vision（手勢、寵物特徵）
const MP = path.join(NM, "@mediapipe", "tasks-vision");
copy(path.join(MP, "vision_bundle.mjs"), path.join(VENDOR, "mediapipe", "vision_bundle.mjs"));
for (const f of ["vision_wasm_internal.js", "vision_wasm_internal.wasm"]) copy(path.join(MP, "wasm", f), path.join(VENDOR, "mediapipe", "wasm", f));
for (const f of ["LICENSE"]) copy(path.join(MP, f), path.join(VENDOR, "mediapipe", f));
// onnxruntime-web 是 MIT 授權（套件裡沒有附 LICENSE 檔）

// MediaPipe Tasks Audio（聲音辨識 YAMNet；只在打開聲音辨識時才下載）
const MPA = path.join(NM, "@mediapipe", "tasks-audio");
copy(path.join(MPA, "audio_bundle.mjs"), path.join(VENDOR, "mediapipe-audio", "audio_bundle.mjs"));
for (const f of ["audio_wasm_internal.js", "audio_wasm_internal.wasm"]) copy(path.join(MPA, "wasm", f), path.join(VENDOR, "mediapipe-audio", "wasm", f));
copy(path.join(MPA, "LICENSE"), path.join(VENDOR, "mediapipe-audio", "LICENSE"));

// QR Code 產生器（迎賓看板；MIT，Kazuhiko Arase）：路徑帶版本號，換版本時快取跟著換
const QR = path.join(NM, "qrcode-generator");
copy(path.join(QR, "dist", "qrcode.mjs"), path.join(VENDOR, `qrcode-${pkgVersion("qrcode-generator")}`, "qrcode.mjs"));
if (!fs.readFileSync(path.join(WEB, "js", "sign.js"), "utf8").includes(`qrcode-${pkgVersion("qrcode-generator")}/`)) throw new Error("js/sign.js 的 QR_PATH 版本和 qrcode-generator 不一樣");

// 聲音類別對照表（和 Android 版共用）
copy(path.join(WEB, "..", "shared", "sound_groups.json"), path.join(DIST, "sound_groups.json"));

// 版本號
const vendorId = `ort-${pkgVersion("onnxruntime-web")}_mp-${pkgVersion("@mediapipe/tasks-vision")}_mpa-${pkgVersion("@mediapipe/tasks-audio")}`;
const stamp = (file, re, value) => {
  const p = path.join(DIST, file);
  const s = fs.readFileSync(p, "utf8");
  if (!re.test(s)) throw new Error(`${file} 找不到 ${re}`);
  fs.writeFileSync(p, s.replace(re, value));
};
stamp("js/version.js", /VERSION = ".*?"/, `VERSION = "${version}"`);
stamp("sw.js", /const VERSION = ".*?"/, `const VERSION = "${version}"`);
stamp("sw.js", /const VENDOR = ".*?"/, `const VENDOR = "${vendorId}"`);

// 給已開著的網頁檢查有沒有新版本（js/update.js 讀這個檔）
const notesFile = path.join(WEB, "..", "app", "release-notes.txt");
fs.writeFileSync(path.join(DIST, "version.json"), JSON.stringify({
  version, notes: fs.existsSync(notesFile) ? fs.readFileSync(notesFile, "utf8").trim() : "",
}));

// 檢查：每個檔案都要小於 Cloudflare Pages 的 25 MiB 上限
let total = 0;
const files = walk(DIST);
for (const f of files) {
  const size = fs.statSync(f).size;
  total += size;
  if (size > 25 * 1024 * 1024) throw new Error(`${path.relative(DIST, f)} 超過 25 MiB（${size}）`);
}
console.log(`dist：${files.length} 個檔案，${(total / 1e6).toFixed(1)} MB；vendor ${vendorId}；版本 ${version}`);
