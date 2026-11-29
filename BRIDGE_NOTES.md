# Built-in WS bridge (branch `feat/ws-bridge`)

Nagram fork with the tg-ws-proxy functionality built in as a module — no
separate proxy app, no manual `tg://proxy` tap. Based on the tg-ws-proxy
principle, implemented as a Nagram module (not a literal port of the app).

## Principle

Telegram traffic to DCs over raw TCP is RST/blocked by DPI on some mobile
networks. The fix is a 1:1 transparent bridge: a local MTProto proxy runs
on 127.0.0.1:1443, Nagram connects to it as its own MTProto proxy, and the
proxy relays MTProto bytes over WSS (looks like normal HTTPS) to the DC
gateway (`zws1-1.web.telegram.org` for normal traffic,
`kws<dc>-1.web.telegram.org` for media) or via Cloudflare. MTProto itself
is unchanged. The bridging is done by the proven Rust cdylib
(`libtgwsproxy.so`, same core as the standalone tg-ws-proxy app); this
branch only wires it into Nagram.

## What was added

- **Native library** (reused, not modified): `libtgwsproxy.so` (arm64-v8a
  2.0 MB + armeabi-v7a 1.3 MB, prebuilt Nov 2026) copied into
  `TMessagesProj/src/main/jniLibs/<abi>/`. Verified exports: `StartProxy`,
  `StopProxy`, `SetPoolSize`, `SetCfProxyCacheDir`, `SetCfProxyConfig`,
  `SetSecret`, `GetSecretWithPrefix`, `GetStats`, `FreeString`.
- **`tw/nekomimi/nekogram/utils/TgWsBridge.kt`** — JNA binding to the
  `.so`, secret persistence (32 hex chars, generated once, stored in
  `SharedPreferences("tgwsbridge")`), native start/stop, and
  auto-configuration of Nagram's own proxy (MTProto entry
  `127.0.0.1:1443`, secret `dd…` from `GetSecretWithPrefix()`, added via
  `SharedConfig.addProxy()` + `setCurrentProxy()`). On stop, the proxy is
  disabled only if the current proxy is the bridge one — a user-configured
  proxy is never clobbered.
- **`tw/nekomimi/nekogram/utils/TgWsBridgeService.kt`** — foreground
  service: own notification channel/id (102), PARTIAL_WAKE_LOCK (30 min
  timeout, refreshed every 25 min), `START_REDELIVER_INTENT`, port
  precheck, restart on kill. Notification has a Stop action.
- **`tw/nekomimi/nekogram/utils/TgWsBridgeBootReceiver.kt`** — restarts
  the bridge after a device reboot when the toggle is on.
- **Settings toggle**: `NekoConfig.wsBridgeEnabled` (default OFF) + a row
  in NekoX General settings, Connection section (next to "Use system
  DNS"). On: start service + auto-configure proxy. Off: stop service +
  disable proxy if it is the bridge one. Also auto-starts on app start
  (`ApplicationLoader.postInitApplication`) when the toggle is on.
- **Fork rename** (BRANDING.md): app name `Nagram` → `TGBridge`
  (`strings_nekox.xml`), new distinct launcher icon (deep-teal rounded
  square, white paper plane + bridge arc; adaptive icon + legacy PNGs),
  main manifest icon switched to it, Nagram alternate-icon activity-aliases
  and their `LauncherIcon` enum entries removed.

## Files changed

New:
- `TMessagesProj/src/main/jniLibs/arm64-v8a/libtgwsproxy.so`
- `TMessagesProj/src/main/jniLibs/armeabi-v7a/libtgwsproxy.so`
- `TMessagesProj/src/main/java/tw/nekomimi/nekogram/utils/TgWsBridge.kt`
- `TMessagesProj/src/main/java/tw/nekomimi/nekogram/utils/TgWsBridgeService.kt`
- `TMessagesProj/src/main/java/tw/nekomimi/nekogram/utils/TgWsBridgeBootReceiver.kt`
- `TMessagesProj/src/main/res/drawable/ic_launcher_tgbridge_foreground.xml`
- `TMessagesProj/src/main/res/values/ic_launcher_tgbridge_background.xml`
- `TMessagesProj/src/main/res/mipmap-anydpi-v26/ic_launcher_tgbridge.xml`
- `TMessagesProj/src/main/res/mipmap-anydpi-v26/ic_launcher_tgbridge_round.xml`
- `TMessagesProj/src/main/res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher_tgbridge{,_round}.png`

Modified (see `PATCHES.md` for the exact diffs):
- `TMessagesProj/build.gradle` (JNA 5.14.0 AAR)
- `TMessagesProj/proguard-rules.pro` (JNA keep rules)
- `TMessagesProj/src/main/AndroidManifest.xml` (icon, alias removal, service + receiver)
- `TMessagesProj/src/main/java/tw/nekomimi/nekogram/NekoConfig.java` (toggle ConfigItem)
- `TMessagesProj/src/main/java/tw/nekomimi/nekogram/settings/NekoGeneralSettingsActivity.java` (row + callback)
- `TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java` (app-start sync)
- `TMessagesProj/src/main/java/org/telegram/ui/LauncherIconController.java` (DEFAULT icon, variants removed)
- `TMessagesProj/src/main/res/values/strings_neko.xml` (bridge strings)
- `TMessagesProj/src/main/res/values/strings_nekox.xml` (app name → TGBridge)

Unchanged on purpose: the Rust core and the `.so` (not rewritten), the
native signature handling (see below).

## CI — secret the user must provide

`.github/workflows/release.yml` builds with `./gradlew
TMessagesProj:assembleRelease` and needs the `LOCAL_PROPERTIES` secret
(base64 `local.properties`) containing:
- `TELEGRAM_APP_ID` and `TELEGRAM_APP_HASH` — apply at
  https://my.telegram.org (BRANDING.md: a fork must NOT use Nagram's API
  credentials)
- `KEYSTORE_PASS`, `ALIAS_NAME`, `ALIAS_PASS` — for the release keystore
  (`TMessagesProj/release.keystore` in the repo is Nagram's; use your own
  keystore or the existing one — only you hold its passwords)
- plus `SENTRY_AUTH_TOKEN` (already used by the workflow; leave as-is)

The workflow triggers on push to `main` and on `workflow_dispatch`. This
branch does not auto-build on push; run it from Actions →
"Release Build" → Run workflow → select branch `feat/ws-bridge`.

No extra secret is needed for the bridge itself.

## Verified / known facts

- JNA version matches the tg-ws-proxy app: `net.java.dev.jna:jna:5.14.0@aar`.
- The prebuilt `.so` (Nov 2026) does **not** export `SetFixedIpRange`
  (present in `src/lib.rs` but absent from the `.so` symbol table). The
  module therefore never calls it; the Rust default (empty fixed-IP range
  = resolve via DoH) is what we want. Do not add a call to it unless the
  `.so` is rebuilt from current source.
- Default port is 1443 (README + `StartProxy` call). The user's tg-ws-proxy
  app screenshot showed 1442 — that is their configured port, not the
  default; the module uses the default 1443.
- Native signature check: searched `TMessagesProj/jni/` + Java. The cert
  fingerprint is only a getter (`AndroidUtilities`) passed to native init
  and included as `"data"` in a JSON payload (`ConnectionsManager.cpp:3202`).
  No comparison against a hardcoded official hash, no rejection path.
  NekoX/Nagram already ship with third-party signatures. No change made.
- `SharedConfig.addProxy()` dedupes by proxy settings, so re-enabling the
  bridge reuses the existing entry instead of duplicating it.
- The bridge proxy entry stays in the proxy list when the toggle is turned
  off (only disabled); re-enabling reuses it.
- Application ID (`xyz.nextalone.nagram`) and package name were NOT changed
  (BRANDING.md requires a distinct app name + icon, which is done; changing
  the package is a bigger, riskier rename — say the word if you want it).
- Strings are English (matching `strings_neko.xml`); Chinese translations
  can be added to `values-zh-rCN/strings_neko.xml` later.

## Not verified (needs a real build / device test)

- Kotlin does not compile-check in this sandbox (no Android SDK/NDK here);
  the first CI run on `feat/ws-bridge` is the compile check.
- Whether the `TgWsBridgeService` foreground start works from
  `ApplicationLoader.postInitApplication` on the user's Android version
  (it is wrapped in try/catch; the toggle + boot receiver are the main
  paths).
- End-to-end: toggle on → bridge starts → Nagram connects through it.
  The proxy entry, secret (`dd…`), and port are all derived from the same
  native core the standalone app uses, so the risk is in the wiring, not
  the bridging.
