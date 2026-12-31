# AutoClick Android Project Rules

## Environment & Build Strategy
- Project root: `.`
- Before checking installed tools, read `.env.local` (if present). Do NOT scan the filesystem for JDK, Gradle, or Android SDK.
- If `.env.local` is missing or reports a missing required tool, tell the user to run `bash scripts/check-env.sh` instead of probing.
- Builds happen on **GitHub Actions** (`.github/workflows/release.yml`), not locally, unless `.env.local` shows `LOCAL_ANDROID_SDK=found`.
- Never commit `.env.local`, `*.jks`, or `*.keystore`.

## Locked Stack (2026)
- Language: Kotlin (Android Views + XML + Material 3; NO Jetpack Compose for overlays or MainActivity — Views avoid Compose LifecycleOwner/overlay issues and keep the APK tiny).
- Build: Android Gradle Plugin `9.0.1` (or newer compatible `9.x`) + Gradle `9.1.0+` + JDK `17+`. AGP 9.x includes built-in Kotlin support; do not apply the legacy standalone Kotlin Gradle plugin unless explicitly required.
- SDK levels: `minSdk = 26`, `compileSdk = 36`, `targetSdk = 36`.
- Package ID: `com.auto.autoclick` (change before v0.1.0 if desired).
- Minimal dependencies only: AndroidX Core/AppCompat, Material, Kotlin Coroutines. Do NOT add third-party NTP libraries or unrequested frameworks.

## Locked Architecture
- **Two UI surfaces only (nothing extra until asked):**
  1. **Static Window (`MainActivity`)**: Shows live status + buttons for required permissions (Accessibility Service, plus optional battery optimization exemption / notification permission) with a short note explaining Android 13+ "Restricted Settings" for sideloaded APKs (`App info -> 3 dots -> Allow restricted settings`), and two compact launcher rows with `Active` badges acting as Open/Close toggles (disabled until Accessibility Service is active):
     - `Basic AutoClick` (`Single | Repeat timer`) -> `OverlayKind.BASIC`
     - `Split Voucher` (`T1 -> T2 -> T3 split-screen`) -> `OverlayKind.SPLIT`
  2. **Modular Floating Overlays (inside `AccessibilityService`)**: Use `TYPE_ACCESSIBILITY_OVERLAY` (no `SYSTEM_ALERT_WINDOW` permission and no foreground-service overlay restrictions needed).
     - `OverlayKind` enum (`BASIC`, `SPLIT`) defines pluggable overlay panel modes so future scenarios can plug in as separate `BaseOverlayController` subclasses + layouts without modifying existing modes.
     - `AutoClickAccessibilityService` implements `OverlayHost` and enforces **only ONE active floating overlay at a time**: switching stops any armed/running loop, hides the old panel and all its markers, and launches the new controller.
     - Shared components are centralized (no duplication): `NtpTimeClient`, `TargetMarkerOverlay` (keeping locked/armed/running markers `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE`), `BaseOverlayController` (collapsed 1-line pill, drag header, `MaxHeightScrollView` capped to `~40%` display height, dynamic `FLAG_NOT_FOCUSABLE` soft-keyboard handling, live SNTP clock + Sync, 4-box `HH : mm : ss . SSS` start time + timezone badge + countdown, collapsible `Tools` drawer with Node Inspector + clock-aligned empirical UI Checkout Probe with `Offset (ms)` (`0–999`, default `500`) and `Runs` (`1–20`, default `3`) scheduled per run at the earliest upcoming `wholeSecond + offsetMs` >= `1200ms` ahead via `delay()` + `~25ms` yield/spin wakeup on `SystemClock.elapsedRealtime()`, measuring `tShell` (`"Buat Pesanan"` appearing with initial price state `Rp0`/`memuat`/`blank`/`already_priced`) and `tPrice` (non-zero bottom-bar `^Rp\s?[\d.]+$` with `"memuat"` absent), `root.refresh()`-safe package-scoped polling for `com.shopee.id` / `com.shopee.lite.id`, Safety Back only when `tShell` was detected (timeout logs `TIMEOUT` and stops without Back), collapsed pill status `PRB i/N @:ss.SSS` -> `PRB i/N SHELL` -> `PRB i/N PRICE` -> `PRB i/N BACK`, an inline dark-tinted monospace readout table inside Tools (updated live after each run, no nested ScrollView: top summary `Med Rp0:<ms> API:<ms> ±<jitter>ms <RpPrice>`, header `#  Clk     Rp0     Price   ΔRp0`, 1-line-per-run `ss.SSS` rows with `SpannableString` color coding — red `TIMEOUT` rows, amber `Rp0!` when `offsetMs > 0` and `tShellSntp < ceil(schedSntp / 1000) * 1000`, green `Rp0` when at/after the whole second), and compact `Copy Probe Log` copying the full verbose SNTP `HH:mm:ss.SSS` log with `drift`, `initialState`, `api`, `total`, boundary delta vs upcoming whole second, and summary (`offsetMs`, `runs`, `target`, Median Shell/API/Total, Jitter, Fixed Delay); no `Apply Lead` or `Est. Lead`), and shared XML `<include>` partials.
     - Separate `SharedPreferences` namespaces keep mode configs isolated (`autoclick_basic_prefs` for Basic vs `autoclick_split_prefs` for Split: target time, intervals, pin coordinates, etc.), while shared probe settings (`probe_offset_ms`, `probe_runs`, with legacy read fallback from `probe_sample_count`) live in `autoclick_prefs`.
     - **`BasicOverlayController` (`overlay_basic.xml`)**: Header (`AutoClick`), `Single | Repeat` toggle ONLY (no Split tab), `Interval (ms)` / `Duration (ms)` for Repeat, single target crosshair row + `Set Target`, plus optional `TargetSlot.PROBE` pin in Tools (falling back to the main Target pin if unset; no Apply button). Auto-collapses on `Set Target`, `Set Pin`, `Start` probe, and `Arm / Start`.
     - **`SplitOverlayController` (`overlay_split.xml`)**: Header (`Split Voucher`), 3 labeled target pins (`T1 Claim`, `T2 Enter`, `T3 Order`) with `Show/Hide Pins` toggle, reusing `T2` directly for the UI Checkout Probe and `Apply Fixed Delay` (`medianTotal + jitter + 100ms` without touching T1's start time), auto-collapse on `Set T1/T2/T3`, `Start` probe, and `Arm / Start`:
       - **T1 default mode (`Until claimed`)**: At armed internet time anchored to `SystemClock.elapsedRealtime()`, spam-taps T1 at `T1 int (ms)` (default `150`, minimum `80`, waiting for stroke completion so gestures never overlap) while polling `getWindows()` scoped to `com.shopee.id` (excluding our own overlay package) strictly inside a bounding box centered on T1 (`±150px` horizontal, `±100px` vertical). Stops immediately when any visible node in that box matches an editable claimed keyword (default `"Pakai,Diklaim,Terklaim"`, comma-separated, trimmed, case-insensitive). Includes `T1 max (ms)` (default `5000`); on timeout stops safely with `T1:FAIL` and does NOT jump to T2 unless optional `T2 on timeout` (default OFF) is enabled.
       - **T1 secondary mode (`Fixed count`)**: Taps 1–15 times (default `5`) at `T1 int (ms)` for non-text hotspots like `hotspot_reminder`.
       - **T1 -> T2 -> T3**: Preserved `T1 -> T2` handoff delay (default `350 ms`) and `T2 -> T3` trigger (`Wait Text` scoped to `com.shopee.lite.id` matching `text + isEnabled + isVisibleToUser` without requiring `isClickable`, `"memuat"` check, `Wait price` bottom-bar anchor `^Rp\s?[\d.]+$`, optional `Max Rp` 2-check abort, `Post-detect`, `Timeout`, or `Fixed Delay`).
       - **Collapsed pill status flow**: `T1:<count>` -> `HND` -> `T2` -> `W:T3` -> `PRICE` -> `DONE` (or `T1:FAIL` / `ABORT` / `TIMEOUT`).
- **Timing Engine (`NtpTimeClient.kt`)**: Raw UDP SNTP (port 123) against `time.google.com` with `pool.ntp.org` fallback. Take 3-5 samples, keep the lowest round-trip time sample, compute offset with `((T2 - T1) + (T3 - T4)) / 2`, and anchor to `SystemClock.elapsedRealtime()`. Never rely on `System.currentTimeMillis()` during countdown/click execution.
- **Overlay Gotchas**:
  - Keep `FLAG_KEEP_SCREEN_ON` set on the active overlay window (`BaseOverlayController`) across expanded, collapsed pill, Armed, Running, and Probe states (no WakeLock or extra manifest permissions); removing the overlay on dismiss/stop immediately restores normal screen timeout.
  - Toggle `FLAG_NOT_FOCUSABLE` dynamically: keep it ON when idle so touches/back pass to underlying apps; turn it OFF only while an `EditText` inside the panel has focus so the soft keyboard opens.
  - Switch the target crosshair marker to `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE` while clicking runs so `dispatchGesture()` taps pass through to the app underneath.
  - Use raw display coordinates consistently between crosshair placement and `dispatchGesture()`.
  - Guard against overlapping gestures (clamp or wait for stroke completion / minimum stroke duration).

## Working Rules
- Implement ONLY the phase requested. Do not add profiles, multi-target scripts, randomization, or extra screens until asked.
- Keep edits concise and update `README.md` only when requested or in the final release phase.
