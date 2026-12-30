# Smart Screenshot Drop

## What it does

BoltShot keeps copied screenshots in a compact floating stack. The stack opens to a thumbnail row, supports up to 100 items (10 by default), and stores originals and thumbnails in private app storage. Thumbnails load as they become visible. When the stack limit is reached, the oldest thumbnail leaves the stack and its original is retained in bounded private storage. The managed image storage budget is 512 MiB (originals and thumbnails). Under pressure, only retained, inactive originals whose 24-hour URI grace period has elapsed may be pruned. If this cannot free enough space, the capture fails safely and its gallery original remains. The durable index is updated atomically with the original source URI; replay after a crash between index commit and detector-ledger update is idempotent. Settings clear and limit changes are serialized with screenshot capture. Missing thumbnails are regenerated only for still-indexed items, and orphan thumbnail files are pruned on the next copy. A corrupt index is never silently overwritten. A thumbnail is removed after verified insertion, manual deletion, or overflow. Its original stays at the same private path by default. Even with **Auto-delete after verified insertion**, an exported URI remains protected during the grace period; the explicit clear action warns that all outstanding private URIs become invalid. Clearing the stack removes originals and retained copies.

**Floating Prompt** is independent of Android's display-over-other-apps permission. Enable asks Android only when permission is absent; on returning with permission, the app enables the overlay. Disabling hides it and preserves the permission and private stack. **After screenshot** (default for a missing preference) shows the widget on capture, with a choice of expanded thumbnails or compact B. **Always visible** creates a compact bubble when monitoring starts; explicit existing choices are preserved. Tap B to open, move B or the expanded handle to reposition, and use the distinct widget × to hide without deleting items. A closed widget can reopen on a new capture or **Show stack now**, not merely on a service sync or process restart. The independent capture appearance choice also applies when a closed always-visible widget is reopened by a new screenshot. Monitoring observes concrete and aggregate MediaStore volumes and reconciliation; grant all photos on Android 14+.

The counter, thumbnail delete cross and swipe-up removal remain separate settings. Position and stack contents persist.

## Drop pipeline

Each method can be enabled/disabled, reordered and reset separately: Native Image Drag, Smart Drop, Keyboard Paste (Gboard), Gesture Paste, Keyboard Commit Content (optional BoltShot IME), Share Image and Clipboard Only. Native and Smart Drop are enabled by default; other methods are opt-in. The priority list is respected: true native drag requires the live thumbnail gesture, so it can start only when first in the enabled order and native gesture mode is selected. If Android refuses to start, tracked drag may run; native cannot start after release or via INSERT. Rejection/cancellation after native start is ambiguous, so no automatic second paste. Tracked mode uses the same foreground-window guard for highlighting and the release hit, never selecting an editor behind the keyboard or an obscuring system window. The detector supports Automatic (input focus then hit testing), Input Focus and Hit Testing; INSERT uses input focus. No blind insertion or retries after an uncertain dispatch.

Smart Drop uses a fresh window/editor match, unique stable ID or overlapping bounds, selection safety, and clipboard image URI then ACTION_PASTE. Explicit missing paste capability permits fallback before any insertion dispatch, while changed targets, unknown generic selection or timeouts prevent retries. An unknown selection is not assumed safe, even in Telegram/ChatGPT: an actual collapsed selection or a hint-only empty editor is required. If the receiver does not expose a safe caret, COPY/manual paste remains available. No credential fields or sensitive nodes are used.

Keyboard Paste attempts a unique, visible Gboard image/screenshot clipboard chip in the focused editor's IME window. A newly identifiable chip (not an unchanged existing image chip or generic content event) is required; observable clipboard metadata must still match. If the accessible control cannot be uniquely identified, use another configured method or manual paste. Gesture Paste focuses a verified editor, requests long press (native accessibility long click or a bounded touch gesture), and activates a unique localized Paste context-menu control, after revalidating focus and selection. There is no blind menu-coordinate tap. Both are experimental because receiving UI and accessibility trees vary across app versions and devices.

Keyboard Commit Content uses the separately enabled, manually selected **BoltShot Image Keyboard**, not Gboard's private connection. It is an image-only utility IME with a keyboard switch action; it does not type or collect text. Enable it in system keyboard settings and select it explicitly, then use the stack drag/INSERT while it is visible. The current editor must advertise the MIME type. Standard InputConnection.commitContent() uses a temporary URI read grant; the app never changes the selected keyboard automatically. Share Image requests the standard Android share chooser and retains the stack; reports SHARE_STARTED, not verified attachment; recipient selection and actual attachment remain unverified. Clipboard Only is terminal COPIED.

Only verified attachment is SUCCESS. A dispatched action or generic new image node is not proof; a 1.2-second bounded verification retains screenshots for uncertain outcomes. No automatic message send, blind repeat paste, or deletion on uncertainty. The screenshot and temporary read URI remain protected.

Diagnostics keep at most 100 records for 7 days: method, outcome, short reason, duration, target package and whether a fallback ran. Screenshot pixels, message text, clipboard contents and credentials are not logged. The user can clear the diagnostics. Storage errors never alter insertion results. Notification COPY/SHARE buttons launch their private prompt activity directly (Android 12+ compatible without notification trampolines). Concurrent prompts have independent activity-result state. Legacy Copy & Delete and sharing use independent private copies; a share chooser selection does not imply completed sharing. Share & Delete now asks for explicit gallery deletion confirmation. Android 10 uses the platform's per-file consent and retries the delete only after approval; Android 8–9 require explicitly granted legacy write permission for instant deletion. Automatic system-preview dismissal is unavailable until a device-validated preview-only mechanism exists, rather than issuing a delayed global Back into an arbitrary app.

## Privacy and permissions

Screenshots are copied into private app storage and remain on-device. The overlay needs Android's display-over-other-apps permission. Smart Drop's Accessibility service is separate from the existing screenshot-preview service, opt-in, and can be disabled in Android settings at any time. When it is disabled or revoked, BoltShot handles the missing service as unsupported and keeps the screenshot. Password and accessibility-sensitive nodes are excluded. The app never sends a message automatically.

## Validation status

GitHub Actions runs JVM tests, release lint, APK builds and an Android 15 cross-package drag smoke test on a GitHub-hosted Linux runner. The device test requires a persistent empty bubble before capture, publishes a pending MediaStore PNG, and injects real long-press and direct-motion drags into the overlay. A separate receiver APK must open the private URI through Android's temporary drag grant and verify the actual bitmap pixels for both drops. The smoke also requires real native rejection, actual app switch off/on with system overlay permission retained, real clipboard paste into an accepting and rejecting rich editor, a full tracked thumbnail gesture and off-target cancellation, real optional IME commitContent, both capture-only appearance modes with durable close/reopen, and private-stack clear without deleting the gallery original. The image must remain in the stack after OS-only acceptance. These checks do not prove acceptance by arbitrary third-party apps.

The owner confirmed that manual Gboard image-chip insertion in ChatGPT and manual image paste in Telegram work. Automated insertion through those apps still requires physical-device acceptance; Mobile MCP was unreachable during the v1.7 follow-up. Those scenarios require owner acceptance on a device. Do not treat system-level drag acceptance or a clipboard copy as proof of attachment. See the linked GitHub issue for the outstanding device matrix.

## Recovering an expired release candidate

BoltShot has its own permanent Android release key, established before the first stable release. Actions environment `android-signing-cloud` holds the write-only `ANDROID_SIGNING_BUNDLE` secret (PKCS#12, alias `release`, random password) and public `ANDROID_SIGNING_CERT_SHA256` variable. The release workflow independently pins the certificate in version-controlled workflow source and rejects any mismatch, missing secret, or debug-signed APK. Never generate a replacement for a normal release or overwrite these settings. Existing installations of this signed fork can update using the same stable package and signing certificate. A debug-signed installation may need to be removed before installing the first stable release.

The public certificate SHA-256 fingerprint is `79c01cbe0bf8eb7488ce4937211b26d26b066ca048c332b7e8925670190b9b01`. A protected owner-profile recovery bundle was created under `%LOCALAPPDATA%\LGG\AndroidSigningCloud\boltshot`; keep an encrypted offline backup of this folder. If the cloud secret is ever removed, restore the original bundle, not a new key. Never paste the bundle into an issue, commit it, upload it as an artifact, or use the tracked debug keystore. GitHub Secrets cannot be read back.

Once signing is configured, if the original successful PR CI artifact is still retained, run **Android stable release** on `main`. If it has expired, run **Android CI** manually on `main` once; after it passes, run **Android stable release** on `main` within one day. The release workflow accepts only a successful CI artifact from the exact merged candidate (or a manual CI run on its exact main commit). It does not rebuild during publication. The release stays stable, latest, and uses the fixed names `BoltShot.apk` and `BoltShot.zip`.


## v1.8 generic route and diagnostic behavior

The release point and window evidence survive strict editor lookup failure. A foreground application
with unresolved input is recorded and independently rechecked; a drag lacking evidenced destination
never opens Share or writes a clipboard-only fallback. Explicit INSERT can execute independently
configured Share/Clipboard without accessibility. Password or sensitive branches, known selections,
and changes to the original target are not safe automatic-paste destinations. Null caret metadata
is not itself a selection. Smart Paste skips a missing caret/empty-editor signal before dispatch;
keyboard and gesture routes can establish an input caret with a single revalidated tap and check
their own prerequisites. The optional BoltShot keyboard checks the current input connection and
advertised MIME. Gesture Paste checks the actual context menu and avoids selected text; a menu
which cannot be safely resolved remains a manual clipboard outcome. Gboard suggestions require an
identified fresh image chip; unchanged legacy suggestions without evidence of replacement are not
clicked. This is intentionally not an app-specific adapter and does not guarantee attachment in an
arbitrary receiver. A generic image-node increase or a dispatched action remains UNCERTAIN.

Diagnostics records request ID, enabled/disabled methods, result and fallback, foreground window,
release coordinates, actual service lifecycle and a bounded opt-in window/node snapshot. Structural
capture is limited to five user attempts in five minutes, at most 12 windows and 220 nodes per
snapshot. Sensitive branches are redacted; labels, text, hint contents, selected text, unique IDs,
private URIs, and image pixels are not serialized. Reports are local and excluded from backup; use
the system document chooser to export, or explicit Copy. No automatic uploads. Logs retain up to
100 events for seven days within the report size limit. Android connection and system permission are
separate states. Disable/re-enable the service in Android settings if it is enabled but unbound.
Physical Telegram/ChatGPT/Gboard behavior remains a separate acceptance exercise in #11.

An explicitly selected and visible BoltShot Image Keyboard can also handle a deliberate INSERT
without a strict accessibility node: it owns the actual input connection and checks the editor
package, current selection and MIME before committing. This does not authorize an unresolved drag.
During sequential fallback, an unchanged clip written earlier in the same attempt is reused, along
with its pre-write keyboard baseline; a genuinely new suggestion is not misclassified as stale
simply because Smart Paste prepared the clipboard first.
