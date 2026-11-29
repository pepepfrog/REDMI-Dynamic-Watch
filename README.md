REDMI Dynamic Watch

REDMI Watch 6 Lite（M2565W1）用 GIF 影格匯出工具。

目前版本：v1.2.0

本專案可在 Android 手機匯入 GIF、預覽動畫、調整畫面構圖，並輸出適合照片錶盤使用的 PNG 圖片。

«注意：目前輸出的是 PNG 靜態圖片／影格，不代表手錶支援 GIF 動畫錶盤。»

v1.2.0 功能

- GIF 匯入與動畫預覽
- 顯示來源尺寸、總幀數、動畫長度
- 填滿畫面、完整顯示、自訂裁切
- 自訂縮放、水平位置、垂直位置
- 單張 PNG 匯出
- 批次 PNG 匯出
- 原始幀、15、24、30、60 FPS
- 固定輸出尺寸：410 × 502
- 批次匯出上限：1,200 張

使用方式

1. 開啟 REDMI Dynamic Watch。
2. 點選「匯入 GIF」。
3. 選擇手機中的 GIF。
4. 選擇畫面構圖模式。
5. 需要時調整縮放及位置。
6. 點選「匯出目前畫格 PNG」或「批次匯出 PNG」。

輸出位置

"Pictures/REDMI-Dynamic-Watch"

建置環境

項目| 版本
Android Gradle Plugin| 8.7.3
Kotlin| 2.0.21
Gradle| 8.9
JDK| 17
compileSdk| 35
targetSdk| 35
minSdk| 26
GIF 解碼套件| 1.2.32

主要依賴：

- "androidx.activity:activity-ktx:1.9.3"
- "pl.droidsonroids.gif:android-gif-drawable:1.2.32"

GitHub Actions 建置 APK

1. 開啟 repository 的 Actions。
2. 選擇 Build REDMI Dynamic Watch APK。
3. 點選 Run workflow。
4. 等待建置成功。
5. 在 Artifacts 下載 "REDMI-Dynamic-Watch-debug-apk"。
6. 解壓縮取得 "app-debug.apk" 並安裝。

推送到 main 分支也會自動觸發建置。

目前產生的是 Debug 測試 APK，不是正式商店簽章版本。Artifact 預設保留 14 天。

手錶相容性與限制

- 目標裝置：REDMI Watch 6 Lite（M2565W1）。
- 透過官方 Mi Fitness（小米運動健康）連線。
- PNG 可用於照片錶盤。
- 目前沒有完成直接在手錶播放 GIF 的功能。
- 真正的動畫錶盤仍需研究手錶錶盤格式、同步流程及韌體協定。

v1.2.0 測試紀錄

- GIF 匯入與播放：通過
- 三種構圖模式：通過
- 單張 PNG 匯出：通過
- 批次 PNG 匯出：通過
- 15／24／30／60 FPS：通過
- 預覽與匯出圖片一致：通過

版本紀錄

v1.2.0

- 整合 GIF 解碼與預覽。
- 新增來源資訊。
- 新增三種畫面構圖模式。
- 新增多種 FPS 批次匯出。
- 維持 410 × 502 PNG 輸出。

v1.1.0

- GIF 匯入與播放控制。
- 時間軸控制。
- 單張及批次 PNG 匯出。
