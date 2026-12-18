# 即時辨識 VisionApp（P1 原型）

Android 手機上即時辨識物體，全部在手機離線執行。

- 模型：YOLO11n，輸入 320×320，COCO 80 類（中文標籤）
- 重點類別：剪刀、刀（紅）、叉子、湯匙（橘）、貓（綠）、狗（藍）、人（黃）
- 加速：優先用手機 GPU（FP16 模型），不支援時改用 CPU 4 執行緒（INT8 模型）
- 畫面左上角顯示：使用的硬體、FPS、各階段耗時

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
  MainActivity.kt             相機、FPS 統計
  Detector.kt                 前處理、推論、後處理（NMS）
  OverlayView.kt              畫框和標籤
  Labels.kt                   80 類中文名稱和顏色
```

## 授權注意

YOLO11 模型（Ultralytics）採 AGPL-3.0 授權：個人使用沒問題；
若要商業發佈且不公開原始碼，需要購買 Ultralytics 商業授權，或換成其他授權的模型。
