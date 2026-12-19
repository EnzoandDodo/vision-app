# 即時辨識 VisionApp

Android 手機上即時辨識物體和人臉，全部在手機離線執行。

- 模型：YOLO11n，輸入 320×320，COCO 80 類（中文標籤）
- 重點類別：剪刀、刀（紅）、叉子、湯匙（橘）、貓（綠）、狗（藍）、人（黃）
- 加速：第一次開啟自動實測 4 種硬體設定，選最快的並記住
- 畫面左上角顯示：使用的硬體、FPS、各階段平均耗時、耗電、溫度

## P2 速度最佳化

| 硬體設定 | 模型 | 說明 |
|---|---|---|
| GPU OpenCL | FP16 | 多數手機最快 |
| GPU OpenGL | FP16 | 部分手機 OpenCL 不穩時用 |
| CPU×4 INT8 | 動態 INT8 | 沒有好 GPU 的手機 |
| CPU×2 INT8 | 動態 INT8 | 省電、發熱較少 |

- **自動測速**：每種設定跑 20 次取中位數，選最快的。App 更新後會重測。
- **防閃退**：某個設定讓 App 閃退的話，下次開啟會自動跳過它。
- **GPU 快取**：編譯好的 GPU 程式存起來，第二次開啟更快。
- **按鈕**：「切換硬體」手動輪流切換；「重新測速」重跑一次。
- **耗電量測**：顯示電流（mA）和瓦數，需拔掉充電線才準；並顯示電池溫度和是否過熱降速。

### 模型精度比較（COCO128，輸入 320）

| 模型 | mAP50-95 | 採用 |
|---|---|---|
| 原始 PyTorch | 0.388 | — |
| FP16 | 0.391 | ✅ GPU 用 |
| 動態 INT8 | 0.387 | ✅ CPU 用 |
| 完全 INT8 | 0.355 | ❌ 精度掉太多 |

## P3 人臉辨識

只認得**事先登記、本人同意**的人；其他人一律顯示「陌生人」。不會、也無法查出陌生人是誰。

| 步驟 | 模型 | 授權 |
|---|---|---|
| 人臉偵測 + 5 個特徵點 | YuNet（OpenCV Model Zoo），輸入 320×256 | MIT |
| 對齊到 112×112 標準位置 | 5 點相似轉換 | — |
| 人臉特徵（128 維） | SFace（OpenCV Model Zoo），動態 INT8 | Apache-2.0 |
| 比對 | cosine 相似度 ≥ 0.363（OpenCV 官方門檻）才算同一人 | — |

畫面上的標籤：**綠色＝已登記的人（名字和相似度）**、**紅色＝陌生人**、灰色＝辨識中。

**速度設計**
- 畫面上沒有人就不跑人臉模型
- 追蹤同一張臉：新臉馬上辨識，陌生人每 0.7 秒、認得的人每 2 秒重新確認
- 每幀最多算 2 張臉的特徵

**登記**：按「人臉名單」→「新增」→ 輸入名字、勾選「此人已同意」→ 讓他正對鏡頭、慢慢左右轉頭，
自動收集 5 個角度。可用「翻轉鏡頭」自己登記。點名單中的名字可以刪除，也可以全部刪除。

**隱私**
- 只存 128 個數字的特徵，不存照片
- 用 Android Keystore（AES-256-GCM）加密，只存在這支手機，關閉雲端備份和裝置轉移
- 處理人臉屬於敏感個資，請只登記已同意的人，並遵守當地法規（台灣個資法、GDPR 等）

**驗證**（電腦上和 OpenCV 官方實作比對）：偵測框和特徵點誤差 ≤1 px；對齊結果像素完全相同；
特徵向量 cosine 0.998 以上；不同人之間相似度 ≤0.16（遠低於門檻）。

## P5 追蹤、警報、省電

**畫面**：底部三個按鈕「人臉名單／翻轉鏡頭／設定」。硬體切換、重新測速移到「設定」裡。

**物體追蹤**
- 連續看到 2 幀才顯示（高分數 ≥0.6 馬上顯示），一閃而過的誤判不會出現
- 短暫漏偵測（≤3 幀）保留框，畫面不閃；框的位置平滑，不抖動

**警報**（設定裡可分別開關）
- 陌生人出現：同一張臉要連續 2 次比對都不在名單上才警報，避免一個角度沒拍好就誤報
- 偵測到刀、剪刀
- 方式：紅色橫幅＋震動（預設開）、聲音（預設關）
- 每個物體／每張臉只警報一次；同一種警報 10 秒內不重複
- 陌生人拍照存證：**預設關閉**；開啟後存到這支手機相簿 `Pictures/VisionApp`，不會上傳

**省電、降溫**（相機預覽永遠流暢，只減少 AI 處理次數）
- 閒置降速：5 秒沒看到任何東西 → 每秒 5 幀，看到東西馬上恢復全速
- 省電模式：每秒最多 15 幀
- 手機過熱自動降速：偏熱 → 每秒 10 幀，過熱 → 每秒 4 幀

## P6 背景監看、推播、找東西、寵物個體辨識

**畫面**：底部四個按鈕「名單（人臉／寵物）／找東西／翻轉／設定」。

**背景監看**（設定 →「離開 App 後繼續監看」，預設關閉）
- 辨識改在前景服務（VisionService）裡執行，畫面只負責顯示
- 離開 App、關螢幕都會繼續辨識、警報、推播；狀態列有常駐通知，可以直接按「停止」

**通知**
- 這支手機：背景時發系統通知（前景時用畫面上的紅色橫幅）
- 推播到家人手機（選用，預設關閉）：用 [ntfy](https://ntfy.sh)（免費、開源、可自架）。
  家人安裝 ntfy App、訂閱設定裡的頻道名稱即可。**只傳文字，不傳照片**。
  頻道名稱預設隨機產生，等於密碼，請勿外流；用公開伺服器時訊息會經過 ntfy.sh。

**找東西**
- 自動記住 37 種日常用品（手機、遙控器、杯子、背包、書、剪刀…）最後一次看到的時間、位置和縮圖
- 「開始找」：選一樣東西，畫面上出現時就震動通知
- 位置：機器人到了某個房間，送廣播告訴 App：
  `am broadcast -a com.example.vision.SET_LOCATION --es location "客廳"`；也可以在設定裡手動填
- 縮圖只存在 App 私有資料夾；可以清除全部紀錄
- 限制：只有 COCO 80 類裡的東西；鑰匙、眼鏡、錢包、藥罐要另外訓練

**寵物個體辨識**
- 名單 → 寵物名單 → 新增：輸入名字、選貓或狗，從不同角度收集 8 張
- 特徵模型：Google MediaPipe Image Embedder（mobilenet_v3_small，Apache-2.0，4 MB）
- 只和同物種比較；最像和第二像要差 0.05 以上才認定，否則顯示一般的「貓／狗」
- 驗證（Open Images 496 隻貓狗，同一隻用不同裁切、亮度、翻轉模擬）：門檻 0.6 時
  同一隻認得出 99.8%、不同隻誤認 0.07%。**實際姿勢變化更大，認得出的比例會比較低；
  長得很像的寵物（例如兩隻黑貓）可能分不出來。**

## P7 語音播報、自訂物品、手勢控制

**語音播報**（手機內建文字轉語音，不用網路）
- 家人出現：「爸爸，你好」；登記的寵物出現：「看到咪咪」（同一個 10 分鐘一次）
- 警報、找到東西、手勢的回應也會唸出來；每一項都可在設定裡關閉
- 手機沒有中文語音時，設定裡會提示到「文字轉語音」下載

**自訂物品**（YOLOE-11s，「打字就能找」的開放詞彙模型）
- 「名單 → 自訂物品」從 102 種東西裡挑最多 16 種（預設：鑰匙、眼鏡、錢包、手錶、藥罐）
- 換物品不用重新編譯：模型把「物品的文字特徵」當成第二個輸入，換清單就是換輸入
- 要加詞彙表沒有的東西：在 GitHub 網頁編輯 `scripts/custom_vocab.txt` 加一行，雲端會重新編譯
- 和主模型共用同一張 320 輸入圖；比 YOLO11n 慢約 3 倍（電腦 CPU 23 ms vs 8 ms），所以每 4 幀跑一次
- 自訂物品也能用「找東西」（記住位置、開始找）
- 準確度（Open Images 測試照片，App 用的 TFLite，門檻 0.25）：

  | 物品 | 找到 | 正確率 | | 物品 | 找到 | 正確率 |
  |---|---|---|---|---|---|---|
  | 眼鏡 | 61% | 68% | | 毛巾 | 25% | 82% |
  | 帽子 | 76% | 57% | | 手錶 | 7% | 64% |
  | 枕頭 | 54% | 55% | | 筆 | 8% | 36% |
  | 平板 | 65% | 40% | | 耳機 | 14% | 29% |
  | | | | | 襪子 | 4% | 62% |

  大東西還可以，小東西常常認不出來。英文描述的寫法影響很大（eyeglasses 找到 20%，glasses 找到 61%）。
  鑰匙、錢包、藥罐沒有公開的測試照片，未量測。

**手勢控制**（Google MediaPipe Gesture Recognizer）
- 手勢要比住約半秒才算數；預設只接受登記家人的手勢（避免陌生人用手掌暫停警報）
- 內建 7 種（MediaPipe）：👍 ✋ ✌️ ✊ ☝️ 👎 🤟
- 用 21 個手指關節點自己判斷（不用另外訓練、不會變慢）：👌 OK、🤙 打電話、🤘 搖滾、3、4 根手指（1、2、5 就是 ☝️ ✌️ ✋）
- 揮手：往左／右／上／下（以面對鏡頭的人為準）；有手在畫面上時每幀辨識
- 🤏 捏合連續縮放：拇指＋食指、其他三指收起，比住半秒進入，兩指張開放大、靠近縮小
- 左右手分開：每個手勢的左手、右手可以在「設定 → 設定手勢動作」選不同動作（16 種動作）
- 預設（右手）：👍 唸出看到什麼 · ✋ 暫停警報 · ✌️ 拍照 · ✊ 停止語音 · ☝️ 最近看到的東西 · 🤟 錄影 · 👎 縮放 1×→2×→4× · 👌 回到 1× · 🤙 通知家人 · 🤘 開關語音 · 3 唸時間 · 4 唸電量 · 左右揮 切換鏡頭 · 上揮 放大 · 下揮 縮小；左手 👍 唸時間、✌️ 錄影
- 給機器人：設定裡打開後，每個手勢會送廣播 `com.example.vision.GESTURE`（`gesture`、`person`）

APK 從 35 MB 變成約 83 MB（自訂物品模型 19 MB、手勢模型 8 MB、MediaPipe 函式庫 19 MB）。

## 錄影（影片＋辨識記錄）

- 下方「錄影 → 開始錄影」；畫面上方顯示「● 錄影中 0:12」，按「■ 停止」存檔
- 影片是乾淨的相機畫面（CameraX VideoCapture，720p、4:3、**不錄聲音**），硬體編碼器處理，對辨識速度影響小
- 辨識結果另外寫進同名的 `.log`（每幀的物體、人臉、寵物和框），用錄影器回報的「已錄長度」對齊影片時間
- 「查看錄影」→ 播放：把框和名字疊回影片；「辨識記錄」列出每個人／寵物／東西出現的時間，點一下跳過去
- 存在 App 自己的資料夾（相簿看不到、不上傳、解除安裝一起刪除）；「存到相簿」另存一份影片（沒有框）
- 陌生人只記「陌生人」，和畫面上一樣，不做身分辨識
- 只在畫面開著時錄；離開 App、關螢幕會自動停止並存檔。每段最長 30 分鐘；剩餘空間不到 500 MB 不開始
- 錄影中不能翻轉鏡頭（請先停止）

### 縮放、拍照

- 兩指捏合縮放、點兩下回到 1×；手勢 👎 依序切換 1×→2×→4×→1×
- 縮放在相機硬體裁切：預覽、辨識、錄影、拍照一起放大，框自動對準；感光元件解析度比辨識用的 640×480 高很多，放大後遠處的人臉、小東西更容易認出來
- 拍照（「錄影 → 拍照」或手勢 ✌️）用 ImageCapture 拍高解析度照片，存到相簿 `Pictures/VisionApp`；背景中或手機不支援同時開啟時，改存辨識畫面

## NNAPI 自動偵測（NPU）

啟動時的自動測速多了兩個選項，和 CPU、GPU 一起比：

| 設定 | 模型 | 說明 |
|---|---|---|
| NNAPI FP16 | yolo11n_float16 | 驅動可能交給 GPU、DSP 或 NPU |
| NNAPI INT8 | yolo11n_full_int8（運算全部 INT8） | NPU 最喜歡的格式；精度較低（COCO128 mAP 0.364，FP16 0.391） |

- 測速順序：CPU → GPU → NNAPI。CPU 的結果一定正確，當作比對基準
- **防算錯**：每個 GPU / NNAPI 設定都用同一張相機畫面跑一次，框的位置要和 CPU 一致
  （平均差 < 0.04；電腦上實測正常的差 0.004～0.02，算錯的差 0.07 以上），否則不採用並記入黑名單
- **防閃退**：沿用原本的機制，驅動讓 App 閃退的設定下次跳過
- **不划算不選**：NNAPI INT8 要比其他設定快 30% 以上、NNAPI FP16 要快 10% 以上才會被選上
- Android 9 以前不測 NNAPI；App 更新後會重新測速
- 設定 →「顯示與硬體」可以看到每個設定的速度、是否算錯、目前用哪一個；「切換硬體」也能手動選 NNAPI

## 檢查更新（不用上架商店）

- App 開啟時（最多每 3 小時一次）或在設定按「檢查更新」，會查公開 repo `EnzoandDodo/vision-app-releases` 的最新版
- 有新版：顯示更新說明（`app/release-notes.txt`）→ 下載 → 交給系統安裝程式，按「安裝」即可，設定和名單會保留
- 第一次更新時 Android 會要求允許 VisionApp「安裝 App」
- 程式碼仍在私人 repo；公開 repo 只放 APK 和更新說明，只保留最近 3 版
- 版本號 = 100 + 第幾次雲端編譯，每次都會變大
- 每一版都用固定金鑰簽章（GitHub Secrets：`SIGNING_KEYSTORE_B64`、`SIGNING_PASSWORD`），系統才允許覆蓋安裝；
  發佈到公開 repo 需要 `RELEASES_TOKEN`（只能寫入 vision-app-releases 的存取碼）。沒設定時照樣編譯，只是不發佈

## 網頁版（PWA，給 iPhone／iPad／電腦）

`web/` 是同一套功能的網頁版，部署在 Cloudflare Pages。用 Safari／Chrome 打開網址，
iPhone 按「分享 → 加入主畫面」就像 App 一樣全螢幕開啟。辨識全部在裝置上進行，畫面不上傳。

- 模型：ONNX Runtime Web 跑 YOLO11n、YuNet、SFace、YOLOE（`scripts/export_web_models.py` 產生，
  權重存成 FP16 再轉回 FP32 計算，每個都和原本結果比對過）；MediaPipe 跑手勢和寵物特徵（和 App 同一個模型）
- 硬體：第一次開啟自動測速 WebGPU 和 CPU（WebAssembly 多執行緒），GPU 結果要和 CPU 一致才採用。
  不用 WebGL：ONNX Runtime 的 WebGL 後端算 YOLO11 的注意力層結果不對（實測）
- 功能開關：物體、人臉、寵物、自訂物品、手勢、找東西記錄都可以單獨關；關掉的不下載也不執行。
  第一次測速太慢會建議關閉比較重的功能；使用中連續 5 秒低於 3 fps，上方會提示關閉最耗時的那一個
- 資料：名單（只有特徵數字）用 AES-256-GCM 加密存在瀏覽器的 IndexedDB，金鑰不可匯出；錄影、照片也只存在瀏覽器裡，
  要存到相簿按「匯出」（手機上是「分享 → 儲存影片」）
- 離線：全部功能都開時第一次下載約 100 MB（模型 57 MB＋執行環境 43 MB；關掉的功能不下載），之後沒網路也能開
- 縮放：相機支援就用相機的縮放，不支援（例如 iPhone Safari）就裁切畫面（數位縮放）
- 做不到的（設定裡顯示原因）：背景監看（瀏覽器在背景會停相機）、手勢廣播給機器人程式、
  iPhone 震動、部分瀏覽器的電量、App 內下載更新（網頁每次開啟自動是最新版）
- 錄影最長 10 分鐘（整段影片先放在記憶體）

部署：CI 編好 APK 後會執行 `web/tools/build.mjs` 產生 `web/dist/`，再用 `wrangler pages deploy` 部署到專案 `vision-app-pwa`。
需要 GitHub Secrets：`CLOUDFLARE_API_TOKEN`（權限：Account → Cloudflare Pages → Edit）和 `CLOUDFLARE_ACCOUNT_ID`；沒設定就只編譯不部署。
Cloudflare Pages 單檔上限 25 MiB，ONNX Runtime 的 wasm（29 MB）會切成兩塊，在瀏覽器裡接回來。

本機測試：`cd web && npm ci && node tools/build.mjs && node tools/serve.mjs`（需要先跑過 `scripts/export_web_models.py`）

## 安裝到手機

1. 用手機瀏覽器打開這個 GitHub 專案頁面 → 右邊（或下方）的 **Releases** → **最新版 APK**
2. 點 `VisionApp.apk` 下載
3. 打開下載的檔案，若提示「不允許安裝不明來源的應用程式」，照提示允許瀏覽器安裝
4. 打開「即時辨識」，允許相機權限

## 雲端編譯流程

每次推送到 `main` 分支，GitHub Actions 會自動：

1. 用 Python 3.11 下載 YOLO11n、YuNet、SFace、寵物特徵、YOLOE、手勢模型並轉成 TFLite（有快取，`scripts/` 沒改就跳過）
2. 用 Gradle 編譯 APK
3. 發佈到 Releases 的「最新版 APK」
4. 網頁版：產生 `web/dist/`，有設定 Cloudflare 的 Secrets 就部署到 Cloudflare Pages

整個流程約 5–10 分鐘，可在 **Actions** 分頁看進度。也可以在 Actions 頁面手動按 **Run workflow**。

## 專案結構

```
.github/workflows/build.yml   雲端編譯流程
scripts/export_model.py       模型轉換（YOLO11n → TFLite）
scripts/export_gl_model.py    YOLO11n 的 OpenGL 版（直接用 TensorFlow 重建，只用 OpenGL 支援的運算）
scripts/pinned/                已驗證的 TFLite 模型（YOLO11n、自訂物品 YOLOE；GPU 相容，CI 直接使用，以 SHA-256 檢查）
scripts/tflite_check.py       檢查模型：沒有 batch≠1 的運算（手機 GPU 只接受 batch=1）、OpenGL 版只用 OpenGL 有的運算
scripts/export_face_models.py 人臉模型轉換（YuNet、SFace → TFLite）
scripts/export_custom_model.py 自訂物品模型（YOLOE-11s → 兩個輸入的 TFLite）＋詞彙特徵
scripts/custom_vocab.txt      自訂物品詞彙表（中文|英文）
scripts/download_gesture_model.py 手勢模型
scripts/export_web_models.py  網頁版用的 ONNX 模型（FP16 權重，驗證後放到 web/models/）
web/                          網頁版（PWA）：index.html、js/（app、engine、detector、face、pet、gesture、recorder…）、
                              sw.js（離線快取）、_headers（COOP/COEP）、tools/build.mjs（產生 dist/）
app/src/main/java/com/example/vision/
  MainActivity.kt             相機、統計、按鈕
  Detector.kt                 前處理、推論、後處理（NMS）
  Backend.kt                  6 種硬體設定（CPU、GPU、NNAPI）
  BackendSelector.kt          自動測速、防閃退、防算錯、記住選擇
  PowerMonitor.kt             耗電、溫度
  FaceDetector.kt             YuNet 人臉偵測
  FaceEmbedder.kt             對齊 + SFace 特徵
  FacePipeline.kt             追蹤、辨識、登記
  FaceDatabase.kt             加密儲存的人臉名單
  ObjectTracker.kt            物體追蹤、平滑
  AlertManager.kt             警報、拍照存證
  PowerGovernor.kt            省電、過熱降速
  Settings.kt                 設定
  VisionService.kt            背景服務：相機、常駐通知、位置廣播
  VisionEngine.kt             所有辨識流程（從 MainActivity 移出）
  Notifier.kt                 系統通知、ntfy 推播
  ObjectMemory.kt             找東西
  PetPipeline.kt              寵物個體辨識
  OverlayView.kt              畫框和標籤
  Recording.kt                錄影的辨識記錄（.log）、錄影檔管理、存到相簿
  PlayerActivity.kt           回放錄影＋疊框、辨識記錄時間表
  Labels.kt                   80 類中文名稱和顏色
  CustomVocab.kt              自訂物品詞彙表、使用者的選擇
  GestureActions.kt           手勢 → 動作的對應（左右手、可設定）
  CustomDetector.kt           自訂物品偵測（YOLOE）
  GestureControl.kt           手勢辨識
  Speaker.kt                  語音播報
```

## 授權注意

- YuNet：MIT；SFace：Apache-2.0（OpenCV Model Zoo），可商用
- MediaPipe Image Embedder（寵物）、Gesture Recognizer（手勢）：Apache-2.0，可商用
- YOLOE（自訂物品）：AGPL-3.0，同 YOLO11

YOLO11 模型（Ultralytics）採 AGPL-3.0 授權：個人使用沒問題；
若要商業發佈且不公開原始碼，需要購買 Ultralytics 商業授權，或換成其他授權的模型。
