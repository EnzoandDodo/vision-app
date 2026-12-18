# 即時辨識 VisionApp（P1 原型）

Android 手機上即時辨識物體，全部在手機離線執行。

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

## 安裝到手機

1. 用手機瀏覽器打開這個 GitHub 專案頁面 → 右邊（或下方）的 **Releases** → **最新版 APK**
2. 點 `VisionApp.apk` 下載
3. 打開下載的檔案，若提示「不允許安裝不明來源的應用程式」，照提示允許瀏覽器安裝
4. 打開「即時辨識」，允許相機權限

## 雲端編譯流程

每次推送到 `main` 分支，GitHub Actions 會自動：

1. 用 Python 3.11 下載 YOLO11n 並轉成 TFLite（有快取，`scripts/` 沒改就跳過）
2. 用 Gradle 編譯 APK
3. 發佈到 Releases 的「最新版 APK」

整個流程約 5–10 分鐘，可在 **Actions** 分頁看進度。也可以在 Actions 頁面手動按 **Run workflow**。

## 專案結構

```
.github/workflows/build.yml   雲端編譯流程
scripts/export_model.py       模型轉換（YOLO11n → TFLite）
app/src/main/java/com/example/vision/
  MainActivity.kt             相機、統計、按鈕
  Detector.kt                 前處理、推論、後處理（NMS）
  Backend.kt                  4 種硬體設定
  BackendSelector.kt          自動測速、防閃退、記住選擇
  PowerMonitor.kt             耗電、溫度
  OverlayView.kt              畫框和標籤
  Labels.kt                   80 類中文名稱和顏色
```

## 授權注意

YOLO11 模型（Ultralytics）採 AGPL-3.0 授權：個人使用沒問題；
若要商業發佈且不公開原始碼，需要購買 Ultralytics 商業授權，或換成其他授權的模型。
