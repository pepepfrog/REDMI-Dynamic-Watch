# REDMI Dynamic Watch — Phase 1

目標裝置：REDMI Watch 6 Lite（M2565W1）
使用者提供的韌體：Xiaomi HyperOS OS 3.240.213

## 第一階段功能
- 從 Android 文件選擇器匯入 GIF
- 手機端 GIF 動畫預覽
- 播放速度調整（0.1×～2.0×）
- 將動畫取樣並輸出為 410×502 PNG 影格
- 輸出位置：Pictures/REDMI-Dynamic-Watch

## 開啟方式
1. 使用 Android Studio 開啟此資料夾。
2. 等待 Gradle Sync。
3. 使用 Android SDK 35 建置並在 Android 8.0+ 裝置測試。
4. Run app。

## 重要限制
這是第一階段的手機端 GIF 工具，不會直接安裝到手錶，也不會宣稱已能讓手錶播放 GIF。
小米官方對 REDMI Watch 6 Lite 公開的自訂錶盤流程是透過 Mi Fitness 套用照片錶盤；官方文件未公開第三方動畫錶盤格式或安裝 API。第二階段必須先確認手錶端錶盤引擎與同步協定，才可能實現真正的手錶端動畫。

## 已知技術限制
本原型使用 Android `Movie` API 解碼 GIF。不同 GIF 的透明度、延遲時間、色彩與循環行為可能存在差異。影格輸出最多 120 張，每 100ms 取樣一次；這是研究用影格序列，不代表手錶支援該序列格式。

## 手機-only 雲端建置（GitHub Actions）
1. 在 GitHub 建立一個新的 **Private** repository。
2. 將此專案資料夾內的所有內容上傳到 repository 根目錄（包含 `.github` 隱藏資料夾）。
3. 開啟 repository 的 **Actions** 分頁；若 GitHub 詢問是否允許 workflow，選擇允許。
4. 推送到 `main` 時會自動建置；也可在 Actions 中選擇 **Build REDMI Dynamic Watch APK**，按 **Run workflow**。
5. 建置成功後，進入該次 workflow 執行紀錄，在 **Artifacts** 下載 `REDMI-Dynamic-Watch-debug-apk`。
6. 解壓縮 Artifact，取得 `app-debug.apk`，再安裝到 Android 手機。

注意：此 workflow 會在 GitHub 雲端建置，不需要在手機安裝 Android Studio 或完整 Android SDK。第一次建置可能需要數分鐘。這是 debug 測試 APK，不是正式上架簽章版本。
