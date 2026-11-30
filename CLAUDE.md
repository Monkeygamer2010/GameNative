# CLAUDE.md

GameNative: Android app (GPL-3.0, Kotlin + Jetpack Compose, MVVM, Hilt, Room) that runs Windows PC games from
Steam/Epic/GOG/Amazon/EA/Ubisoft/Rockstar libraries on the phone with cloud saves. Pluvia (Android Steam client on
JavaSteam) + Winlator runtime: Wine/Proton, Box64/FEX, DXVK/VKD3D, Turnip/Wrapper Vulkan drivers, Gamescope.
Deeper detail: `docs/ARCHITECTURE.md`. This checkout is a fork (`Monkeygamer2010/GameNative`) of
`utkarshdalal/GameNative`. Keep patches small and upstreamable.

## Layout

- `app/src/main/java/app/gamenative/`: GameNative code
  - `ui/PluviaMain.kt`: nav host + `preLaunchApp()` (all pre-launch downloads and checks)
  - `ui/screen/xserver/XServerScreen.kt` (7k lines): boot: `setupWineSystemFiles`, `extractGraphicsDriverFiles`,
    `setupXEnvironment`, `getWineStartCommand` (per-store and per-Steam-mode game command), `extractSteamFiles`
  - `ui/component/dialog/` (`ContainerConfigDialog.kt`, `GeneralTab.kt`): container settings UI
  - `service/`: `SteamService.kt` (JavaSteam: login, PICS, depots, cloud), `epic/ gog/ amazon/ ea/ ubisoft/ rockstar/ store/`
  - `utils/`: `ContainerUtils.kt` (container create/apply/defaults), `SteamUtils.kt` (gbe_fork, steam_api swap),
    `ManifestRepository.kt`/`ManifestInstaller.kt`, `launchdependencies/`, `DebugReportUtils.kt`, `BestConfigService.kt`
  - `gamefixes/`: per-game fixes `STEAM_<appid>.kt` / `GOG_<id>.kt` / `EPIC_<catalogId>.kt`, types in `gamefixes/types/`
  - `PrefManager.kt`: global prefs (DataStore). `SteamBootstrap.kt`: bionic Steam host process
- `app/src/main/java/com/winlator/`: Winlator-derived Java: `container/` (Container JSON model), `contents/`
  (`.wcp` installer), `xenvironment/` (ImageFs, components, **Glibc/BionicProgramLauncherComponent**), `xserver/`, `winhandler/`
- `app/src/main/cpp/`: native sources, mostly **not built by Gradle**. Prebuilt `.so` files live in `app/src/{main,legacy,modern}/jniLibs/`.
  `steambootstrap/steam_bootstrap.c` is intentionally not in git
- `app/src/main/assets/`: bundled box64/fexcore/dxwrapper payloads, component download JSONs, `wincomponents/`
- `manifest.json`: component manifest (Proton/FEX/Box64/DXVK/VKD3D/drivers). Debug builds bundle it, release builds fetch upstream's
- `iq80-leveldb/`, `snappy-java/`: vendored forks via submodules (required). `ubuntufs/`: stub dynamic feature
- `app/src/test/`: about 535 JVM/Robolectric tests

## Build

```sh
git submodule update --init --recursive iq80-leveldb/upstream snappy-java/upstream   # what CI does
printf 'sdk.dir=%s\nPOSTHOG_API_KEY=dummy\nPOSTHOG_HOST=https://us.i.posthog.com\n' "$ANDROID_HOME" > local.properties
./gradlew :app:assembleModernDebug          # Snapdragon/Android 10+ target. legacy = targetSdk 28 + armv7
./gradlew :app:testModernDebugUnitTest      # CI runs test{Legacy,Modern}DebugUnitTest
./gradlew :app:lintKotlin  /  :app:formatKotlin
```

- JDK 17 in CI (Temurin). JDK 21 got as far as Kotlin compile in a cloud VM, with no errors before a 429 aborted it (full build unverified). AGP 8.8.0,
  Gradle 8.12.1, Kotlin 2.1.21, compileSdk 36, NDK 27.3.13750724, CMake 3.22.1 (only snappy-java is compiled natively).
- SDK packages: `platforms;android-36`, `build-tools;35.0.0`, `ndk;27.3.13750724`, `cmake;3.22.1` (Gradle adds platform-tools).
- Needs about 12 GB RAM (Gradle `-Xmx8g` + Kotlin daemon `-Xmx4g`, `gradle.properties`).
- Through a rate-limited proxy, Maven Central may answer 429. Retry with `--no-parallel --max-workers=2`. Even `assembleModernDebug`
  resolves the XR deps (OpenXR loader, Meta Horizon SDK).
- Optional keys (local.properties, `-P`, or env): `POSTHOG_API_KEY`, `POSTHOG_HOST`, `STEAMGRIDDB_API_KEY`,
  `CLOUD_PROJECT_NUMBER`, `REVENUECAT_API_KEY`. `release-signed` needs `app/keystores/keystore.properties`.
- Flavors: `legacy`, `modern`, `legacyXr`, `modernXr`. Build types: `debug`, `release` (debug-signed), `release-signed`, `release-gold`.
- `-PmanifestTests` enables `ManifestIdCorrelationTest` (downloads every manifest entry; slow).
- Nothing here can run the app: no device or GPU. Runtime behaviour must be tested on the phone.

## Fork test builds (this fork only)

- `debug` = side-by-side build: `app.gamenative.fork`, label "GameNative Fork", version name `1.4.1-fork.<sha>`
  (`-Pgamenative.versionNameSuffix`), signed with the committed public key `app/fork-debug.keystore` (pass `gamenative-fork`).
  It is debuggable, so `adb shell run-as app.gamenative.fork ...` works.
- CI: `.github/workflows/fork-test-build.yml` runs on every push to `claude/**` and on manual dispatch. It runs
  `:app:bundleModernDebug`, then bundletool's universal APK, then publishes a GitHub **pre-release** `fork-test-<run>.<attempt>-<sha>` with the APK
  (keeps the newest 10). Manual "Run workflow" only shows once the file is on the default branch.
- Expected to work (unverified on device): bionic containers, Steam login and downloads, local logs. **Likely broken**: glibc
  containers (bundled box64's ELF interpreter is `/data/data/app.gamenative/...`) and the **Gamescope** display server (its
  Xwayland has `/data/user/0/app.gamenative/files/gamescope/...` compiled in for xkbcomp/XKB/tmp). Use X11 if Gamescope fails.
- Server features: debug builds call `https://api.gamenative.app` (`BuildConfig.DEBUG_API_BASE_URL`), but the API is meant
  for official builds (Play Integrity, key attestation, signing cert; `utils/PlayIntegrity.kt`). Expect **best/known configs,
  community configs, Optimize, Get AI help / support chat, compatibility data, shader cache and supporter perks** to fail or be
  refused. Purchases (RevenueCat) are tied to the official package. Analytics are off (no PostHog key means `optOut`). Never bypass the checks.
- Deep links (`gamenative://`, `home://pluvia`, `nxm://`, `app.gamenative://oauth`) are claimed by both installs, so Android may ask
  which app to use. Nexus Mods login may land in the official app.

## Launch path (short)

Play -> `preLaunchApp` (container via `ContainerUtils.getOrCreateContainer`, game fixes, manifest installs,
`LaunchDependencies`, imagefs + Steam archive downloads, `ImageFsInstaller`, cloud sync) -> `MainViewModel.launchApp`
(steam_api / gbe_fork swap) -> `XServerScreen` -> `setupXEnvironment` adds components (SysVShm, X server or Gamescope,
audio, renderer, guest launcher) and runs `wine explorer /desktop=shell,WxH winhandler.exe <game cmd>`.
- glibc container: `box64` runs Wine (libredirect preload, no proot). bionic container: native Wine. ARM64EC Proton uses FEX
  (`HODLL=libwow64fex.dll`) or WOWBox64 for WoW64, and x86_64 Proton runs under Box64.
- Containers: `files/imagefs/home/xuser-<STEAM_550>/` with `.container` JSON. Proton in `files/imagefs_shared/proton/`,
  other contents in `files/contents/<Type>/`.

## Steam modes (per container, `.container` keys)

| UI | Keys | Game started by |
|---|---|---|
| Launch Steam Client **off** | `launchRealSteam=false` | gbe_fork `steamclient_loader_x64.exe` (or game exe with Use Legacy DRM). No real friends/lobbies |
| Launch Steam Client + **Headless** (default type) | `launchRealSteam`, `steamType=headless` | GameNative `steamhost` as `steam.exe` (closed, `steamhost-*.tzst`), `STEAMHOST_*` env |
| Launch Steam Client + **Normal/Light/Ultra Light** | `steamType=normal...` | Valve GUI `steam.exe -silent ... -applaunch <id>` (`steam.tzst`). Type only picks the box64rc |
| **Enable Experimental Bionic Steam** (bionic containers only) | `launchBionicSteam` | game exe directly. `libsteambootstrap.so` host + Android `libsteamclient.so`, Proton `lsteamclient.dll` |

Defaults for new containers come from `PrefManager.launchRealSteam/launchBionicSteam`. Best configs and game fixes can change them.
`allowSteamUpdates` (container JSON) is stored and copied but **never read**: it has no effect in any mode. Valve client
self-updates are blocked separately: `SteamUtils.restoreSteamApi` writes `Steam/steam.cfg` with `BootStrapperInhibitAll=Enable`
when the file is missing (real and bionic Steam modes).
Details and failure hypotheses: `docs/ARCHITECTURE.md` section 5.

## Conventions

- Kotlin style: kotlinter/ktlint `android_studio`, max line 140, trailing commas allowed (`.editorconfig`). Run `:app:formatKotlin`.
- Winlator Java keeps its own style. Do not reformat files you only touch lightly.
- Logging: `Timber` in Kotlin (release keeps INFO+). Winlator Java uses `android.util.Log`.
- Upstream rules (`CONTRIBUTING.md`): scope is core function, stability, compatibility. New features, UI and cosmetic changes need prior
  approval in Discord `#code-changes`. PRs need a recording. Use the PR template headings (`.github/pull_request_template.md`).
- PRs from this fork go to **this fork's `master` only**. Never open anything against upstream.
- Per-game behaviour belongs in `gamefixes/` (keyed by store id), not in launch-path `if`s.
- New Proton builds: add to `manifest.json` **and** `BionicSteamAssetsDependency` maps.

## Gotchas

- `XServerScreen.kt` is near the dex verifier's register limit (see the comment in `SteamInviteState.kt`). Add helpers outside the composable.
- Container env vars are merged **after** global WINEDEBUG and debug-run settings, so a per-container `WINEDEBUG` wins.
- Debug API base: `BuildConfig.DEBUG_API_BASE_URL` (upstream default `http://10.0.2.2:8787`, fork debug sets the public API);
  `adb shell setprop debug.gamenative.api_base <url>` overrides.
- Never hardcode `/data/data/app.gamenative`: use `context.filesDir`, `ImageFs`, `Container.APP_DATA_DIR` or
  `BuildConfig.APPLICATION_ID`. Prebuilt payloads (gamescope, glibc box64/libredirect) still embed the official path.
- Most `.so` files are prebuilt and committed. Changing native code means rebuilding with the scripts in `tools/` or a temporary CMake
  block in `app/build.gradle.kts`, then copying the `.so` into `jniLibs/`.
- Runtime payloads (imagefs, steamhost, gbe_fork, bionic Steam, drivers) come from `downloads.gamenative.app`.
  Their versions are constants in code (`PluviaMain.kt:209-212`, `BionicSteamAssetsDependency.kt`).
- `SteamBootstrap` logs nothing and swallows errors. Its log is `cache/sb_host.log`, which no in-app export includes.
- `app-release-signed.yml` runs on every push to `master` and needs upstream secrets, so it fails on the fork.

## Debugging (user-side, no adb)

- Phone guide: `docs/CAPTURING_LOGS.md`. Game page -> **Options** -> **Help & Info** -> **Export launch logs** shares a local zip
  (`utils/LaunchLogBundle.kt`): launch record (`utils/LaunchDiagnostics.kt`: command lines, exit status/signal, process
  timeline), Wine output tail, container config, last run, Wine debug log, `sb_host.log`, Steam `logs/` and `debug.log` files,
  logcat. Text goes through `utils/LogRedactor.kt`. The session's record lives in `<container>/.gamenative/last_launch/`.

- Settings -> Debug: **Save logcat** (1000 lines, app PID), **Enable Wine Debug Logs** + channel picker ->
  `Android/data/<pkg>/files/wine_logs/wine_debug.log`, **Enable Box86/64 Logs**, crash logs in `crash_logs/`.
- Game menu **Get AI help** = debug run: `WINEDEBUG=warn+seh,+loaddll,+process,+timestamp,+pid,+tid`, full logcat
  capture, report in `files/debug_reports/<appId>_<ts>/` (log.gz, logcat.gz, header.json with container config), shareable.
- Logcat tags: `System.out` (guest stdout/stderr), `BionicProgramLauncherComponent`, `XServerScreen`, `preLaunchApp`, `GameFixes`.
- Never exported: Steam crash dumps (raw memory). adb: `adb exec-out run-as app.gamenative.fork ...` (fork build is debuggable).
- Launch-record extras (`launch_diagnostics`, `local_crash_fingerprint`) are added only to the local run file, never to
  the `game_exited` analytics event. `crash_fingerprint` in the run file must stay as analytics has it: Optimize reads it
  into the outcome reports it sends. Keep it that way.

## Open investigations (fork owner's device: Galaxy S25+, Adreno)

- BO3 (Steam 311210) Media Foundation error: no Media Foundation win component exists (only `wmdecoder`). See the Win components /
  game fixes notes in ARCHITECTURE section 4.
- L4D2 (Steam 550) online with friends under each Steam mode: ARCHITECTURE section 5, "Why heads-up (2)...".
- Normal Steam + Gamescope ends the session about 2 s after Steam's last GPU probe exits: the prebuilt `gamescopereaper`
  (payload >= 20261116.1) does not count `steam.exe`/`steamwebhelper.exe` as guests. See `docs/investigations/l4d2-normal-gamescope.md`.
