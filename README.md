# BoltShot

A lightweight Android app for **Nothing-style screenshot workflows**. When you take a screenshot, BoltShot shows a floating prompt so you can copy to clipboard, delete, save, or share — without digging through your gallery.

**Free and open source** — sideload the APK or build from source. Not on Google Play. Built for Nothing phones and anyone who wants a fast post-screenshot chooser.

> **Unofficial project.** BoltShot is not affiliated with, endorsed by, or sponsored by Nothing Technology Ltd.

---

## What it does

1. Runs a small foreground monitor while enabled.
2. Detects new screenshots via MediaStore.
3. Shows a floating BoltShot stack after a screenshot by default; choose collapsed or expanded appearance, or always-visible mode. The classic prompt is also available.
4. You pick an action — dismiss leaves the screenshot in your gallery.

### Actions

| Action | Behavior |
|--------|----------|
| **Copy & Delete** | Copies a private image URI to clipboard, then deletes the gallery original only after a successful copy |
| **Copy & Save** | Copies to clipboard and keeps the file in your gallery |
| **Share & Delete** | Opens the share sheet; after selection, offers explicit confirmation to delete the gallery original |
| **Share & Save** | Opens the share sheet and keeps the file in your gallery |

The prompt uses a **2×2 grid**: copy actions on one row, share actions on the other. Left = delete variant, right = save variant.

Dismiss (tap outside, if enabled) closes the prompt only.

---

## Install

1. Download the latest **`BoltShot.apk`** from [Releases](https://github.com/lgg/BoltShot/releases/latest) or use the [direct APK download](https://github.com/lgg/BoltShot/releases/latest/download/BoltShot.apk).
2. Install the APK (enable “Install unknown apps” for your browser/files app if prompted).
3. Open **BoltShot** and grant the permissions below.

This fork uses the stable package ID `com.lgg.boltshot`, so it installs alongside the upstream `com.redbolt.screenshot` app. BoltShot updates will keep the same package and permanent Android signing identity.

### Requirements

- Android **8.0+** (API 26)
- Tested on Nothing phones; should work on most modern Android devices

---

## First-time setup

Open BoltShot and turn on what you need:

| Setting | Why |
|---------|-----|
| **Monitor screenshots** | Photo/media access so the app can detect new screenshots |
| **Pop-up prompt** | Show the chooser immediately after capture |
| **Floating prompt** *(recommended)* | Display over other apps — works with Dynamic Island / system UI |
| **Instant delete** *(optional)* | “All files” access lets delete actions skip Android’s delete confirmation |
| **Dismiss system preview** *(optional)* | Unavailable until a preview-specific dismissal can be validated safely |
| **Screenshot stack** *(default)* | Keeps recent screenshots in a small, expandable floating stack |
| **Display mode** | After screenshot by default, or keep the collapsed bubble available while monitoring. Close the widget without losing screenshots; move either B or the expanded handle. |
| **Smart Drop target detection** *(optional)* | Uses Android Accessibility only to inspect focus, bounds, password/sensitive flags, and visible image-node counts. It inspects only identified paste/keyboard control labels, not drafts or message text, and never sends messages. |

**Notifications** may be requested so the monitor can run in the background and as a fallback if the overlay cannot show. COPY and SHARE notification actions launch the prompt directly, independently of overlay permission. Use **Show stack now** in settings or the monitor notification to open the bubble manually. Grant access to **all photos**, not just selected photos on Android 14+. BoltShot detects published, readable MediaStore screenshots; it cannot intercept every OEM screenshot shortcut or read another app's unpublished screenshot. Some system windows and apps intentionally suppress overlays.

After a reboot, the monitor restarts automatically if it was enabled.

---

## Customization

In settings you can adjust:

- **Prompt layout** — copy row on top or share row on top (2×2 preview in settings)
- **Theme** — six Nothing-inspired accent palettes (Bolt Red, Glyph, Mono, Ash, Ember, Frost)
- **Prompt position** — top, center, or bottom
- **Vibrate on prompt**
- **Tap outside to dismiss**
- **Detection delay** — increase if the prompt appears before the screenshot finishes saving
- **Test prompt** — preview placement without taking a screenshot
- **Screenshot stack** — capture-only by default (expanded or collapsed), or always-visible bubble, persisted position, lazy disk thumbnails and a 1–100 item limit (default 10)
- **Stack controls** — independently enable the counter, delete button and swipe-up removal; originals are retained unless auto-delete is explicitly enabled
- **Drop pipeline** — independently toggle and reorder Native Drag, Smart Drop, Gboard Keyboard Paste, Gesture Paste, Input Connection Paste (Android 13+), optional manually selected image-only Keyboard Commit Content, Share Image, and Clipboard Only. Experimental routes remain opt-in. Ambiguous results stop without retrying to avoid duplicate images.

**How to drag:** expand the bubble, then touch and move directly on a screenshot's image (or hold it briefly and move). Release over a destination supporting images. The buttons below the image are separate: COPY, INSERT, and optional remove; scroll using the control strip or arrow controls. Tracked drag detects an eligible editor beneath release; INSERT uses the current input focus. The original safe editor must be revalidated before automatic paste. Native drag uses Android global image URI drag. Android does not distinguish every rejected drag from a cancellation; neither OS acceptance nor a new image-like accessibility node proves that the receiving app attached this screenshot. Smart Drop returns uncertain after an unverified paste, keeps the screenshot and never automatically retries. Clipboard Only always reports “copied,” never “attached.” Telegram and ChatGPT image insertion is still pending successful physical acceptance; a visibly shown control may not be exposed through Accessibility; see [Smart Screenshot Drop notes](docs/smart-screenshot-drop.md).

Typography: **Doto Rounded SemiBold** for headlines and the floating prompt; **Roboto Mono** for settings body text.

---

## Privacy

BoltShot is **local-only**:

- No accounts, analytics SDKs, or cloud uploads
- Screenshots are read from your device’s MediaStore only when detected
- Clipboard and share actions use standard Android APIs
- Preferences are stored on-device

The foreground service shows a persistent notification while monitoring is on so Android keeps the process alive.

---

## Build from source

### Prerequisites

- Android Studio (or JDK 17+ and the Android SDK)
- Android SDK with compile SDK 36

### Commands

```bash
git clone https://github.com/lgg/BoltShot.git
cd BoltShot
./gradlew assembleDebug
```

APK output: `app/build/outputs/apk/debug/app-debug.apk`

Install via ADB:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Fonts

Both fonts are downloaded automatically at build time:

- **[Doto](https://fonts.google.com/specimen/Doto)** (Rounded SemiBold) — dot-matrix display type for headlines and the screenshot prompt ([SIL OFL 1.1](https://openfontlicense.org))
- **[Roboto Mono](https://fonts.google.com/specimen/Roboto+Mono)** — settings body copy ([SIL OFL 1.1](https://openfontlicense.org))

---

## Permissions reference

| Permission | Purpose |
|------------|---------|
| `READ_MEDIA_IMAGES` | Detect new screenshots (Android 13+); allow all photos for continuous monitoring |
| `READ_MEDIA_VISUAL_USER_SELECTED` | Detect and explain limited photo access (Android 14+) |
| `READ_EXTERNAL_STORAGE` | Detect screenshots on older Android versions |
| `SYSTEM_ALERT_WINDOW` | Floating overlay prompt |
| `POST_NOTIFICATIONS` | Monitor notification and prompt fallback |
| `FOREGROUND_SERVICE` / `SPECIAL_USE` | Background screenshot monitoring |
| `MANAGE_EXTERNAL_STORAGE` | Optional silent delete without system confirm |
| `VIBRATE` | Haptic on prompt |
| `RECEIVE_BOOT_COMPLETED` | Restart monitor after reboot |
| `USE_FULL_SCREEN_INTENT` | Prompt fallback when overlay is unavailable |
| Accessibility service | Optional — detects a focused editable target for Smart Drop when separately enabled; preview dismissal is unavailable |

---

## Contributing

Issues and pull requests are welcome. Please keep changes focused and match the existing Kotlin/Compose style.

---

## License

BoltShot is **free and open source software**.

- **App source code:** [MIT License](LICENSE) — use, modify, and redistribute with attribution.
- **Fonts:** [Doto](https://fonts.google.com/specimen/Doto) and [Roboto Mono](https://fonts.google.com/specimen/Roboto+Mono) are under the [SIL Open Font License 1.1](https://openfontlicense.org).
- **Android libraries** (AndroidX, Compose, etc.) are used under their respective licenses.


### Settings and troubleshooting (v1.8)

Settings are organized into **General**, **Widget**, **Insertion**, **Diagnostics**, and **About**.
In Widget, choose the floating appearance and turn off **Show usage hints** once familiar with the stack;
progress and errors remain visible, with completed feedback lasting 3 seconds and errors 10 seconds.

In Insertion, drag the six-dot handle to reorder the eight methods. Disable methods independently.
Native drag needs first enabled priority while the pointer is down, and **Custom Tracked Insert** must be off. INSERT cannot start native drag. If tracked mode is forced, Native Drag is skipped by design, independently of Accessibility readiness.
Input Connection Paste is opt-in. On Android 13+ it invokes the active editor's Paste context action without a visible menu or keyboard switch; explicit INSERT can work without a matching editor node when the captured input session and foreground app still match. A drag needs a verified editor and can establish focus through the field before dispatch. Android selection callbacks can supplement missing surrounding-text offsets. Dispatch has no acknowledgement, so it remains uncertain and does not retry.
An unavailable method advances to the next configured eligible method; an ambiguous paste or native
drop stops to avoid duplicate images. Clipboard and Share are not attachment confirmation.

If Android says accessibility is enabled but BoltShot is not connected, open Android Accessibility,
toggle the BoltShot Smart Drop service off/on, and return. Android owns the service binding.
For a reproducible insertion problem, open **Diagnostics → Start diagnostic capture**, reproduce in the
receiving app (test one method at a time if possible), then return and select **Export sanitized JSON** (or Copy sanitized report). Capture
is limited to five attempts / five minutes and ends on process restart. The report includes structural snapshots before the attempt and after each target method, including popup and IME windows, safe control-label categories, and input-focus metadata. No message text, image pixels,
clipboard payloads or private screenshot URI are exported. Review the report before sharing.
See [Smart Screenshot Drop](docs/smart-screenshot-drop.md) for the method-specific constraints.
