# VisionApp 使用的 AI 模型說明

整理日期：2026-12-22（依目前程式碼整理：Android App、網頁版 PWA、功能介紹簡報）

AI 模型分成三類：

1. **雲端 AI**：要連網，會把文字（有時是照片）送到 Google 或 Groq。
2. **裝置上的模型**：在手機或電腦上跑，畫面和聲音不出裝置。
3. **手機／瀏覽器內建的語音**：系統內建的語音辨識和朗讀。

---

## 一覽表

| # | 模型 | 做什麼 | 在哪裡跑 | Android | 網頁版 | 授權 |
|---|------|--------|----------|:---:|:---:|------|
| 1 | Google **Gemini**（gemini-flash-lite-latest） | 鸚鵡 AI 回覆、回答客人問題、簡報開場看鏡頭打招呼 | 雲端 | ✓ | ✓ | Google 服務條款 |
| 2 | **Groq** 上的 OpenAI **gpt-oss-120b** | 鸚鵡 AI 回覆、回答問題（和 Gemini 互為備援） | 雲端 | ✓ | ✓ | Groq 服務條款（模型 Apache-2.0） |
| 3 | Google **Gemini TTS**（雲端聲音） | 比較自然的雲端語音朗讀，可選 4 種聲音 | 雲端 | ✓ | ✓ | Google 服務條款 |
| 4 | **YOLO11n**（Ultralytics） | 物體偵測（人、80 類物品） | 裝置 | ✓ | ✓ | AGPL-3.0 |
| 5 | **YOLOE-11s** ＋ MobileCLIP 文字特徵 | 自訂物品（開放詞彙偵測，能換要找的東西） | 裝置 | ✓ | ✓ | AGPL-3.0 |
| 6 | **YuNet**（OpenCV） | 人臉偵測＋5 個特徵點 | 裝置 | ✓ | ✓ | MIT |
| 7 | **SFace**（OpenCV） | 人臉特徵（認熟客、認家人） | 裝置 | ✓ | ✓ | Apache-2.0 |
| 8 | **MediaPipe Image Embedder**（MobileNet-V3 Small） | 寵物個體辨識 | 裝置 | ✓ | ✓ | Apache-2.0 |
| 9 | **MediaPipe Gesture Recognizer** | 手勢（讚、手掌、勝利、握拳…） | 裝置 | ✓ | ✓ | Apache-2.0 |
| 10 | **MediaPipe Pose Landmarker lite** | 人體姿勢：跌倒、躺在地上 | 裝置 | ✓ | ✓ | Apache-2.0 |
| 11 | **MobileCLIP-S0**（Apple） | 場景：認房間、門窗燈爐火、火焰濃煙、地上有水；先生／小姐判斷 | 裝置 | ✓ | ✓ | **apple-amlr（研究用授權）** |
| 12 | **Depth Anything V2 Metric Indoor Small** | 單鏡頭估距離（公尺） | 裝置 | ✓ | ✓ | Apache-2.0 |
| 13 | **YAMNet**（Google） | 聲音辨識（521 類日常聲音） | 裝置 | ✓ | ✓ | Apache-2.0 |
| 14 | **CLAP**（LAION larger_clap_general） | 開放詞彙聲音辨識（可自己打英文描述） | 裝置 | — | ✓ | Apache-2.0 |
| 15 | **SenseVoice-Small**（FunAudioLLM） | 說話字幕（語音轉文字；中英日韓粵） | 裝置 | ✓ | ✓ | 見下方說明 |
| 16 | **Silero VAD** | 判斷有沒有人在說話 | 裝置 | ✓ | ✓ | MIT |
| 17 | **3D-Speaker CAM++**（阿里巴巴） | 聲紋：認出是誰在說話 | 裝置 | ✓ | ✓ | Apache-2.0 |
| 18 | **Breeze2-VITS**（聯發科） | 台灣腔女聲朗讀 | 裝置 | ✓ | ✓ | 見下方說明 |
| 19 | 手機／瀏覽器內建語音辨識 | 語音指令（簡報鸚鵡、App 說話指令） | 系統 | ✓ | ✓ | 系統內建 |
| 20 | 手機／瀏覽器內建文字轉語音 | 預設的朗讀聲音 | 系統 | ✓ | ✓ | 系統內建 |

---

## 一、雲端 AI（要連網）

### 1. Google Gemini — `gemini-flash-lite-latest`

**用在：**
- **App／網頁版的鸚鵡模式「AI 回覆」**：字幕聽到的句子送給 AI，由 AI 決定要不要回、回什麼，再念出來。
- **商店接待**：店家問答、回答客人問題。
- **功能介紹簡報**：
  - 客人問問題，AI 用語音回答。
  - 開場時看鏡頭前的人，簡單描述並打招呼。這一項會送一張壓縮過的照片。
  - 回答不出來的問題記到後台。

**送出去的資料：**
- App：只送字幕文字、時間和設定的「目前位置」，不送畫面、人臉、家人名字。
- 簡報開場打招呼會送一張鏡頭畫面。
- Gemini 免費版的內容，Google 可能拿去改進產品。

### 2. Groq — `openai/gpt-oss-120b`

- 用途和 Gemini 一樣，兩個互為備援：一個失敗或額度用完（HTTP 429），就換另一個。
- App 預設 Groq 優先，可以按「切換到下一個雲端 AI」改順序。
- `reasoning_effort` 設為 low，回得比較快。

### 3. Gemini 雲端聲音（TTS）

- 依序嘗試這幾個模型，第一個不能用就換下一個：
  1. `gemini-3.8-flash-tts`
  2. `gemini-3.8-flash-lite-tts`
  3. `gemini-3.1-flash-tts-preview`
  4. `gemini-2.5-flash-preview-tts`
- 可以選的聲音：Kore（女聲 1）、Aoede（女聲 2）、Puck（男聲 1）、Charon（男聲 2）。
- 念過的句子會存在手機快取，同一句不會重複花額度。
- 連不上網或失敗時，改用內建聲音。

### 金鑰與轉接（安全）

- App 和網頁版都不直接拿金鑰。
- 請求打到網頁版伺服器的轉接 `/api/ai/gemini/<模型>`、`/api/ai/groq`。這是 Cloudflare Pages Function，程式在 `web/functions/api/ai/[[path]].js`。
- 金鑰只放在 Cloudflare 環境變數和 GitHub Secrets：`GEMINI_API_KEY`、`GROQ_API_KEY`。
- 轉接只允許這兩個服務，並限制模型名稱、請求大小（48 KB）和回覆長度。

---

## 二、裝置上的模型（畫面、聲音不出裝置）

**怎麼跑：**
- Android 用 TensorFlow Lite（GPU／NNAPI／CPU）、MediaPipe Tasks、sherpa-onnx 1.12.40。
- 網頁版用 onnxruntime-web 1.31.1、MediaPipe tasks-vision／tasks-audio 1.5.0。

**模型檔怎麼來：**
- 模型檔在 CI 編譯時由 `scripts/` 裡的程式下載或轉換。
- 每個都檢查 SHA-256，並和原本的模型比對過結果。

### 看畫面

| 模型 | 檔案 | 說明 |
|------|------|------|
| YOLO11n | `yolo11n_float16.tflite`（GPU）、`yolo11n_gl_float16.tflite`（OpenGL GPU）、`yolo11n_int8.tflite`（CPU）、`yolo11n_full_int8.tflite`（NPU）、網頁 `yolo11n.onnx` | 輸入 320×320。依手機硬體挑最快的版本。COCO 80 類：人、車、包包、手機… |
| YOLOE-11s | `custom_yoloe_320.tflite`、`custom_vocab.txt/.bin` | 「自訂物品」：從詞彙表挑最多 16 種東西來找，不用重新訓練。文字特徵事先用 MobileCLIP 算好 |
| YuNet 2023mar | `face_yunet_256x320.tflite`、網頁 `yunet_256x320.onnx` | 找臉和 5 個特徵點 |
| SFace 2021dec | `face_sface_int8.tflite`、網頁 `sface.onnx` | 每張臉轉成 128 維特徵，用來認熟客、認家人、來客人數統計。只存特徵，不存照片 |
| MediaPipe Image Embedder | `pet_embedder.tflite` | 寵物轉成 1024 維特徵，用來認是哪一隻 |
| MediaPipe Gesture Recognizer | `gesture_recognizer.task` | 手部偵測＋21 點關鍵點＋7 種手勢 |
| MediaPipe Pose Landmarker lite | `pose_landmarker_lite.task` | 跌倒、躺在地上 |
| MobileCLIP-S0 影像模型 | `scene_clip.tflite`、`scene_vocab.json/.bin` | 場景與檢查點；先生／小姐判斷（不夠確定就不說） |
| Depth Anything V2 Indoor Small | `depth.tflite`、網頁 `depth.onnx` | 估距離（公尺），已校正低解析度造成的高估 |

### 聽聲音

| 模型 | 檔案 | 說明 |
|------|------|------|
| YAMNet | `yamnet.tflite` | 521 類聲音（門鈴、哭聲、玻璃破…）合併成中文類別，對照表在 `shared/sound_groups.json` |
| CLAP（只有網頁版） | `clap_audio.onnx`、`clap_text.onnx`、`clap_vocab`、`clap_bpe.json` | 用文字描述找聲音，在電腦上可以自己輸入英文描述 |
| SenseVoice-Small int8 | 約 240 MB | 說話字幕。Android 第一次打開字幕時才下載，不放在 APK。輸出的簡體字用 OpenCC 對照表轉成臺灣正體 |
| Silero VAD | `asr_vad.onnx`（0.6 MB） | 只把有人說話的片段交給 SenseVoice |
| 3D-Speaker CAM++ 中文 | 約 28 MB | 每句話轉成 192 維聲紋，和登記的家人比對。第一次用時才下載 |

### 說話

| 模型 | 說明 |
|------|------|
| Breeze2-VITS（聯發科，從 BreezyVoice 精簡） | 台灣腔女聲，在裝置上合成。選這個聲音時才下載。Android 用 sherpa-onnx，網頁版用 onnxruntime-web |

---

## 三、手機／瀏覽器內建的語音

- **語音辨識**：
  - 功能介紹簡報的鸚鵡指令用瀏覽器的 Web Speech API（Chrome、Edge、Safari；Firefox 沒有）。支援中文、英文、日文、韓文。
  - Chrome 的語音辨識通常會把聲音送到 Google 的伺服器辨識。
- **文字轉語音**：
  - Android 預設用手機內建的 TextToSpeech（`Speaker.kt`），不用網路。
  - 網頁和簡報用瀏覽器的 speechSynthesis。

---

## 四、授權要注意的地方

- **YOLO11n、YOLOE（Ultralytics）是 AGPL-3.0**：
  - 如果要商業販售或不公開原始碼，需要向 Ultralytics 買商業授權，或換成其他授權寬鬆的偵測模型。
- **MobileCLIP-S0（Apple）是 apple-amlr 研究用授權**：
  - 商業使用前要確認授權，或換成 Apache／MIT 授權的 CLIP 模型。
  - 它用在場景辨識、先生／小姐判斷，以及 YOLOE 自訂物品的文字特徵。
- **SenseVoice-Small**：
  - 使用 FunAudioLLM 的模型授權。商業使用前請再確認條款。
- **Breeze2-VITS**：
  - 請依聯發科研究院在 Hugging Face 上的授權條款使用。商業使用前請確認。
- **Gemini 免費版**：
  - 送出的內容 Google 可能用來改進產品。
  - 有隱私需求的店家，可改用付費版（資料不用於訓練）。
- 其他（YuNet MIT、SFace／MediaPipe／YAMNet／Depth Anything／CLAP／CAM++ Apache-2.0、Silero VAD MIT、OpenCC Apache-2.0）都是寬鬆授權，可商用，保留授權聲明即可。

---

## 五、相關檔案

| 用途 | 檔案 |
|------|------|
| 雲端 AI 回覆 | `app/.../Responder.kt`、`web/js/responder.js`、`web/shop-deck.html` |
| 雲端聲音 | `app/.../CloudVoice.kt`、`web/js/cloudvoice.js` |
| 金鑰轉接 | `web/functions/api/ai/[[path]].js` |
| 模型下載／轉換 | `scripts/export_*.py`、`scripts/download_*.py`、`.github/workflows/build.yml` |
| 已驗證的固定模型檔 | `scripts/pinned/` |
