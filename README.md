# GOLD TRADING PRO — Android APK project

Android-only, demo/signal-only M5 scanner UI with an embedded price chart, Android signal notifications, and a 1% risk-budget calculator. It does **not** place orders.

## Important market-data limitation
The starter app reads Yahoo Finance `GC=F` (COMEX gold futures) as a **proxy**, not the broker's MetaQuotes/MT5 `XAUUSD` symbol. The Android MT5 app does not expose the desktop MetaTrader5 Python API. Do not treat proxy signals as executable XAUUSD trades. The app blocks signals when the feed is more than 10 minutes old. A real broker feed needs a broker-supported API/bridge or an approved data service.

## Build APK with GitHub Actions
1. Create a GitHub repository and upload the contents of this folder.
2. Open the repository's **Actions** tab.
3. Run **Build Android APK** (or push to `main`).
4. Open the completed workflow run and download the `gold-trading-pro-debug-apk` artifact.
5. Extract the ZIP on your Android phone, tap the APK, and allow installation from that source if Android asks.

## Build locally with Android Studio
Open this folder as an Android Studio project, allow Gradle sync, then choose **Build > Build Bundle(s) / APK(s) > Build APK(s)**. The debug APK is under `app/build/outputs/apk/debug/`.

## App features
- Dark mobile dashboard and M5 close-price line chart.
- EMA 9/21, RSI 14, ATR 14 and BUY/SELL/WAIT scanner.
- Notification on a newly detected non-WAIT signal (requires notification permission).
- Editable demo balance and risk percentage capped at 1%; displays risk budget only.
- Manual execution only. No broker credentials, no order placement, no lot-size calculation.
