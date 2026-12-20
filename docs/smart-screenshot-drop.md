# Smart Screenshot Drop

## What it does

BoltShot keeps copied screenshots in a compact floating stack. The stack opens to a thumbnail row, supports up to 100 items (10 by default), and stores originals and thumbnails in private app storage. Thumbnails load as they become visible. When the stack limit is reached, the oldest thumbnail leaves the stack and its original is retained in bounded private storage. The total managed original storage is capped at 512 MiB; under storage pressure, the oldest retained originals are removed. A thumbnail is removed after verified insertion, manual deletion, or overflow. Its original stays at the same private path unless **Auto-delete after verified insertion** is enabled, so outstanding Android URI grants remain readable. Clearing the stack removes originals and retained copies.

The counter, delete cross and swipe-up removal are separate settings and default to on. The stack can be collapsed to a small bubble, expanded, and moved by its handle; its position is saved across overlay restarts.

## Drop pipeline

The default order enables Android Native Drag and Smart Drop. Keyboard Insert and Clipboard Only are off. Methods can be reordered, switched independently and reset to defaults. A method that cannot run returns `UNSUPPORTED`; only definite `FAILED` or `UNSUPPORTED` outcomes may advance to another method. `UNCERTAIN`, `CANCELLED`, `SUCCESS` and `COPIED` are terminal. This prevents a second insertion after an outcome that might already have attached the image.

Native drag uses Android global drag-and-drop with an image MIME type, a private `FileProvider` URI and URI read grants. Android's drag-ended result is not proof that the app attached the image. Accessibility drag cancellation events also do not distinguish a cancelled gesture from every rejected drop. BoltShot therefore retains the screenshot and skips automatic Smart Paste when native drag is rejected or ambiguous. A separate, explicitly selectable custom-tracking gesture can outline a detected target and run Smart Drop on release; it is not represented as native drag.

Smart Drop is optional and requires enabling **BoltShot Smart Drop target detection** in Android Accessibility settings. BoltShot examines visible node bounds, focus/editable/password/sensitive flags, and image-like node counts. It does not read node text, screenshots, messages, credentials, or clipboard contents. Before pasting, it revalidates the package, bounds, focus, editability and password flag, and refuses a selected text range. After the paste action, a bounded 1.2-second check looks for an increase in visible image-like accessibility nodes. A successful accessibility action alone is not enough. A distinct new node is useful diagnostic evidence, but it does not identify the attachment or prove the image was accepted. Generic verification therefore stays uncertain even when the image-node count increases; preserve the screenshot until the user removes it or a validated receiver-specific verifier confirms attachment.

Clipboard Only places the image URI on Android's clipboard and ends with `COPIED`; the user can paste manually. It does not count as an attachment. Keyboard Insert is visibly unavailable because this app does not ship an image-capable IME; enabling it returns `UNSUPPORTED` without side effects.

Diagnostics keep at most 100 records for 7 days: method, outcome, short reason, duration, target package and whether a fallback ran. Screenshot pixels, message text, clipboard contents and credentials are not logged. The user can clear the diagnostics.

## Privacy and permissions

Screenshots are copied into private app storage and remain on-device. The overlay needs Android's display-over-other-apps permission. Smart Drop's Accessibility service is separate from the existing screenshot-preview service, opt-in, and can be disabled in Android settings at any time. When it is disabled or revoked, BoltShot handles the missing service as unsupported and keeps the screenshot. Password and accessibility-sensitive nodes are excluded. The app never sends a message automatically.

## Validation status

GitHub Actions runs JVM tests, release lint and an unsigned release build on a GitHub-hosted Linux runner. These checks cover pipeline ordering and outcomes, every method-enable combination, settings persistence, stack limits and storage behavior. They do not prove that third-party apps accept image drops.

No physical-device tests have been run for ChatGPT Android, Telegram Android, Android 15/HyperOS, keyboard state, rotations, background reliability or app-specific media previews. Those scenarios require owner acceptance on a device. Do not treat system-level drag acceptance or a clipboard copy as proof of attachment. See the linked GitHub issue for the outstanding device matrix.

## Recovering an expired release candidate

BoltShot has its own permanent Android release key, established before the first stable release. Actions environment `android-signing-cloud` holds the write-only `ANDROID_SIGNING_BUNDLE` secret (PKCS#12, alias `release`, random password) and public `ANDROID_SIGNING_CERT_SHA256` variable. The release workflow independently pins the certificate in version-controlled workflow source and rejects any mismatch, missing secret, or debug-signed APK. Never generate a replacement for a normal release or overwrite these settings. Existing installations of this signed fork can update using the same stable package and signing certificate. A debug-signed installation may need to be removed before installing the first stable release.

The public certificate SHA-256 fingerprint is `79c01cbe0bf8eb7488ce4937211b26d26b066ca048c332b7e8925670190b9b01`. A protected owner-profile recovery bundle was created under `%LOCALAPPDATA%\LGG\AndroidSigningCloud\boltshot`; keep an encrypted offline backup of this folder. If the cloud secret is ever removed, restore the original bundle, not a new key. Never paste the bundle into an issue, commit it, upload it as an artifact, or use the tracked debug keystore. GitHub Secrets cannot be read back.

Once signing is configured, if the original successful PR CI artifact is still retained, run **Android stable release** on `main`. If it has expired, run **Android CI** manually on `main` once; after it passes, run **Android stable release** on `main` within one day. The release workflow accepts only a successful CI artifact from the exact merged candidate (or a manual CI run on its exact main commit). It does not rebuild during publication. The release stays stable, latest, and uses the fixed names `BoltShot.apk` and `BoltShot.zip`.
