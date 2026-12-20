# Rokid AI Assistant v1.2.0

Release date: 2026-12-20

## English

### Highlights

- Added optional pre-generation difficulty routing (Fast / Balanced / Quality model slots across providers) via Gemini and OpenAI structured JSON classification, plus experimental TypeSafe Jev and self-hosted Laya backends, with a 3.5 s timeout budget and primary-model fallback.
- Added local routing metrics recording in Room with automatic 60-day retention and CSV export.
- Added configurable glasses text display (font size, system/monospace typeface, safe viewport bounds) with a live phone preview backed by glasses-reported `DISPLAY_METRICS`, lossless Compose `TextMeasurer` pagination, and SPP camera capability detection.
- Prepared dual phone distribution flavors (`github` sideloaded APK with Rokid CXR SDK 1.2.2 for 16 KB page-size devices, and `play` Google Play build over Bluetooth SPP), along with first-launch onboarding, in-app AI content reporting, offline demo mode, and expanded log redaction.
- Established the Apache-2.0 reference release: removed the legacy `:app` monolith module, added SPDX license headers, `CONTRIBUTING.md` with DCO sign-off, Architecture Decision Records (ADRs 0001–0009), and full English documentation alongside Traditional Chinese translations.
- Standardized AI/STT provider API contracts, ensured errors are never saved or spoken as answers, upgraded Robolectric 4.17 on SDK 36, and expanded unit test and SonarCloud coverage gates.

### Validation

- 1,722 unit tests pass across the `common` (98), `glasses-app` (199), and `phone-app` (1,425 `github` flavor; 1,393 `play` flavor) modules.
- Android lint and JaCoCo coverage verification pass with no unbaselined errors.
- Signed release APKs build and verify successfully for both `phone-app` (`github` flavor) and `glasses-app`.

### Assets

- `rokid-phone-v1.2.0.apk` — modular phone application (`github` flavor, `com.example.rokidphone`).
- `rokid-glasses-v1.2.0.apk` — Rokid glasses application (`com.example.rokidglasses`).
- `SHA256SUMS.txt` — checksums for all APK assets.

## 中文（繁體）

### 更新重點

- 新增選用的生成前難度自動選模路由（支援跨服務商設定 Fast／Balanced／Quality 三檔模型），支援以現有 Gemini 與 OpenAI 金鑰進行結構化 JSON 分類（另保留實驗性 TypeSafe Jev 與自架 Laya 後端），具備 3.5 秒逾時上限與主模型自動備援機制。
- 新增本機選模指標（Routing Metrics）Room 資料庫紀錄，支援 60 天自動保留清理與 CSV 匯出。
- 新增可自訂眼鏡文字顯示設定（字體大小、系統／等寬字型、安全顯示區域範圍與位置），搭配眼鏡端回報 `DISPLAY_METRICS` 的手機即時預覽、無損 Compose `TextMeasurer` 分頁，以及 SPP 相機能力自動偵測。
- 建立手機端雙發行風味架構（`github` 側載版包含支援 16 KB 頁面大小的 Rokid CXR SDK 1.2.2；`play` Google Play 版採用純藍牙 SPP 連線），並加入首次啟動導覽提示、App 內 AI 內容回報、離線展示模式與更完整的日誌去識別化。
- 完成 Apache-2.0 參考架構版本整理：移除舊版整合式 `:app` 模組、補齊 SPDX 授權標頭與 `CONTRIBUTING.md`（DCO 簽署規範）、發布架構決策紀錄（ADR 0001–0009），並提供完整的英文與繁體中文雙語技術文件。
- 統一各家 AI／STT 服務商 API 契約、確保錯誤訊息絕不被儲存為回答或由 TTS 朗讀、升級 Robolectric 4.17（SDK 36），並大幅擴充單元測試與 SonarCloud 覆蓋率品質門檻。

### 驗證結果

- `common`（98）、`glasses-app`（199）與 `phone-app`（`github` 版 1,425；`play` 版 1,393）模組共 1,722 項單元測試全部通過。
- Android lint 與 JaCoCo 測試覆蓋率檢查皆通過，無未列入基準的錯誤。
- `phone-app`（`github` 版）與 `glasses-app` 皆成功建置並通過已簽署 Release APK 驗證。

### 下載檔案

- `rokid-phone-v1.2.0.apk` — 模組化手機端應用程式（`github` 版，`com.example.rokidphone`）。
- `rokid-glasses-v1.2.0.apk` — Rokid 眼鏡端應用程式（`com.example.rokidglasses`）。
- `SHA256SUMS.txt` — 所有 APK 的校驗碼。

## Compatibility / 相容性

- Minimum Android version / 最低 Android 版本：Android 9 (API 28)
- Release signing certificate SHA-256: `7C:A3:A3:F7:BA:C7:48:3C:0D:16:BB:9E:1E:BD:B6:57:F0:94:CE:77:94:83:DD:BC:7F:E3:64:32:46:01:E3:0B`
