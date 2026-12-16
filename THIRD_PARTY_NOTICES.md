# Third-party notices and implementation provenance

BoltShot continues to include and modify the MIT-licensed source from [Red-Bolt-Design/BoltShot](https://github.com/Red-Bolt-Design/BoltShot); the upstream copyright and license notice remain in [`LICENSE`](LICENSE).

The Smart Screenshot Drop design review consulted these projects for behavior and constraints. No source code, assets, or snippets from these projects were copied into BoltShot:

- [SysAdminDoc/SnapCrop](https://github.com/SysAdminDoc/SnapCrop) — screenshot collection and private-storage patterns; repository README identifies MIT.
- [sidalidev/clipshot](https://github.com/sidalidev/clipshot) — temporary content URI, clipboard grants, and its separate pastecheck receiver app; repository identifies Apache-2.0.
- [MAJ0XTN/floating-bubble-android](https://github.com/MAJ0XTN/floating-bubble-android) — overlay and Accessibility interaction boundaries; repository identifies MIT. BoltShot does not use its root-only key injection or keyboard actions.
- [TelegramMessenger/Telegram-Android](https://github.com/TelegramMessenger/Telegram-Android) — receiving app behavior was considered as an unverified compatibility question; no Telegram source was reused.
- [Android drag-and-drop documentation](https://developer.android.com/develop/ui/views/touch-and-input/drag-drop), [receive rich content](https://developer.android.com/develop/ui/views/receive-rich-content), and [image keyboard documentation](https://developer.android.com/develop/ui/views/touch-and-input/image-keyboard) — public API behavior and capability constraints.
- [AOSP DragState at the issue's referenced commit](https://android.googlesource.com/platform/frameworks/base/+/1b708e68b3cc1eedecd6201286393edbc7a8aa73/services/core/java/com/android/server/wm/DragState.java) — implementation evidence that an unconsumed drag reports a false result and that coordinates are supplied to the source window; this is not treated as a public API guarantee, and no AOSP code was copied.

The new stack, target model, verification policy, storage, and pipeline are original Kotlin/Compose implementations using Android and AndroidX APIs. API limitations and the absence of app-specific device tests are documented in [`docs/smart-screenshot-drop.md`](docs/smart-screenshot-drop.md).
