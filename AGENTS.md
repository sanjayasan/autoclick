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
  1. **Static Window (`MainActivity`)**: Shows live status + buttons for required permissions (Accessibility Service, plus optional battery optimization exemption / notification permission) with a short note explaining Android 13+ "Restricted Settings" for sideloaded APKs (`App info -> 3 dots -> Allow restricted settings`), and a button to launch/close the floating window.
  2. **Floating Window (Overlay inside `AccessibilityService`)**: Use `TYPE_ACCESSIBILITY_OVERLAY` (no `SYSTEM_ALERT_WINDOW` permission and no foreground-service overlay restrictions needed). Must include:
     - Live timer synced to **internet time** (SNTP), NOT device wall clock.
     - Input: 4-box target start time (`HH : mm : ss . SSS` in local timezone, clearly shown with timezone badge + countdown line).
     - Segmented mode toggle: `Single | Repeat` (showing Interval ms and Duration ms in Repeat mode).
     - Drag handle to move + collapse/expand button.
     - Button to place/lock the autoclick target crosshair.
     - Collapsible `Tools` drawer (collapsed by default) containing the split-screen Node Inspector and Network Probe.
- **Timing Engine (`NtpTimeClient.kt`)**: Raw UDP SNTP (port 123) against `time.google.com` with `pool.ntp.org` fallback. Take 3-5 samples, keep the lowest round-trip time sample, compute offset with `((T2 - T1) + (T3 - T4)) / 2`, and anchor to `SystemClock.elapsedRealtime()`. Never rely on `System.currentTimeMillis()` during countdown/click execution.
- **Overlay Gotchas**:
  - Toggle `FLAG_NOT_FOCUSABLE` dynamically: keep it ON when idle so touches/back pass to underlying apps; turn it OFF only while an `EditText` inside the panel has focus so the soft keyboard opens.
  - Switch the target crosshair marker to `FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE` while clicking runs so `dispatchGesture()` taps pass through to the app underneath.
  - Use raw display coordinates consistently between crosshair placement and `dispatchGesture()`.
  - Guard against overlapping gestures (clamp or wait for stroke completion / minimum stroke duration).

## Working Rules
- Implement ONLY the phase requested. Do not add profiles, multi-target scripts, randomization, or extra screens until asked.
- Keep edits concise and update `README.md` only when requested or in the final release phase.
