# Cache Cleaner

Clears the cache of **all apps on a non-rooted phone**. No Shizuku, no root, no PC.

## How it works
1. **System pass (Android 8+)** - `StorageManager.allocateBytes` makes Android trim cached data to free space (fast, partial).
2. **Accessibility pass** - the app's accessibility service opens *Settings -> App info -> Storage* for each app that still
   holds cache and taps **Clear cache**. The service only ever taps a button whose text is exactly "Clear cache"
   (and the "Storage" row leading to it). It never taps "Clear data / Clear storage" and never confirms a dialog.
   Button labels are read from the Settings app's own string resources, so it works in any system language.
3. **Verify** - with Usage access, cache sizes are re-measured and the real freed amount is shown.

## Setup on the phone
1. Install the APK, open the app.
2. Turn on **Accessibility -> Cache Cleaner**.
   Android 13+ (sideloaded APK): if the switch is greyed out, open *App info -> ⋮ -> Allow restricted settings*, then retry.
3. (Recommended) Allow **Usage access** so cache sizes can be shown and verified.
4. Tap **Clean Now** and don't touch the screen while Settings flips through the apps. **Stop** cancels at any time.

Works on Android 5.0+ (API 21) and every CPU type (pure Kotlin, no native code).

Install (India etc.): Play Protect *enhanced fraud protection* blocks every browser/file-manager-installed app that declares an
accessibility service ("App blocked to protect your device" / "App not installed"). Play Store -> profile -> Play Protect ->
gear -> turn OFF "Scan apps with Play Protect", install, turn it back ON.

Install tips: uninstall any older Cache Cleaner first (older builds used a different signing key). If Play Protect says
"blocked", tap *More details -> Install anyway*.

Pure system apps (Settings, SystemUI...) are skipped on purpose. Updated system apps with an icon (Chrome, YouTube, Gmail...)
and all user-installed apps are cleaned. On high-DPI / large-font phones the service scrolls the Settings pages by itself
until it finds "Storage" and "Clear cache".

## Payment apps
GPay / PhonePe / Paytm / bank apps refuse to run while ANY accessibility service is on. So the service is only on while
cleaning: tap Clean Now -> turn Cache Cleaner on -> come back -> it cleans and switches itself off (Android 7+).

## Updates
Every push to GitHub builds a release tagged `v2.0.<run number>`; versionCode/versionName come from the same run number,
so each build is newer than the last and installs over it (same signing key). The app checks GitHub on start and shows an
"Update available" card with a download button. If an install ever says "invalid package", uninstall the old copy once.

## Known limits
- Works with stock-style Settings (Pixel, Samsung, Motorola, OnePlus, Realme/Oppo with a direct "Clear cache" button).
  Phones that hide "Clear cache" behind a "Clear data" pop-up (e.g. MIUI/HyperOS) or ask to confirm are not supported,
  because the app refuses to tap anything that could delete data.
- Roughly 1.5-3 s per app.

Push to GitHub -> Actions builds a signed release APK and publishes it under Releases.
