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

## 安裝到手機

1. 用手機瀏覽器打開這個 GitHub 專案頁面 → 右邊（或下方）的 **Releases** → **最新版 APK**
2. 點 `VisionApp.apk` 下載
3. 打開下載的檔案，若提示「不允許安裝不明來源的應用程式」，照提示允許瀏覽器安裝
4. 打開「即時辨識」，允許相機權限

## 雲端編譯流程

每次推送到 `main` 分支，GitHub Actions 會自動：

1. 用 Python 3.11 下載 YOLO11n、YuNet、SFace 並轉成 TFLite（有快取，`scripts/` 沒改就跳過）
2. 用 Gradle 編譯 APK
3. 發佈到 Releases 的「最新版 APK」

整個流程約 5–10 分鐘，可在 **Actions** 分頁看進度。也可以在 Actions 頁面手動按 **Run workflow**。

## 專案結構

```
.github/workflows/build.yml   雲端編譯流程
scripts/export_model.py       模型轉換（YOLO11n → TFLite）
scripts/export_face_models.py 人臉模型轉換（YuNet、SFace → TFLite）
app/src/main/java/com/example/vision/
  MainActivity.kt             相機、統計、按鈕
  Detector.kt                 前處理、推論、後處理（NMS）
  Backend.kt                  4 種硬體設定
  BackendSelector.kt          自動測速、防閃退、記住選擇
  PowerMonitor.kt             耗電、溫度
  FaceDetector.kt             YuNet 人臉偵測
  FaceEmbedder.kt             對齊 + SFace 特徵
  FacePipeline.kt             追蹤、辨識、登記
  FaceDatabase.kt             加密儲存的人臉名單
  OverlayView.kt              畫框和標籤
  Labels.kt                   80 類中文名稱和顏色
```

## 授權注意

- YuNet：MIT；SFace：Apache-2.0（OpenCV Model Zoo），可商用

YOLO11 模型（Ultralytics）採 AGPL-3.0 授權：個人使用沒問題；
若要商業發佈且不公開原始碼，需要購買 Ultralytics 商業授權，或換成其他授權的模型。
