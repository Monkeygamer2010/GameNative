# GameNative architecture notes

Deep-dive companion to the root `CLAUDE.md`. Written from a read of the source at
`f8f8182` (2026-11-26, version 1.4.1 / versionCode 28). Paths are relative to the repo
root; `XServerScreen.kt` means
`app/src/main/java/app/gamenative/ui/screen/xserver/XServerScreen.kt`. Line numbers
drift. Search for the quoted symbol if one has moved.

Marked **unverified** = inferred from code or naming but not confirmed (no device, no
GPU, and several runtime pieces are closed binaries downloaded at runtime).

---

## 1. Repository map

| Path | What it is |
|---|---|
| `app/` | The only application module (`namespace`/`applicationId` `app.gamenative`). |
| `app/src/main/java/app/gamenative/` | GameNative's own Kotlin code: Compose UI, services, stores, utils. About 300k lines. |
| `app/src/main/java/com/winlator/` | Winlator-derived Java/Kotlin: X server, container model, contents manager, guest launchers, input controls, audio servers. About 45k lines. |
| `app/src/main/cpp/` | Native sources. Most are **not built by Gradle**; their `.so` files are committed prebuilt in `jniLibs` (see `app/build.gradle.kts:378-424`, all commented out). `steambootstrap/steam_bootstrap.c` is gitignored ("withheld out of respect for Valve", `.gitignore`). Submodules `extras/adrenotools` and `lsfg-vk-android` are not initialized by CI. |
| `app/src/main/jniLibs/` | Prebuilt arm64 libs for every flavor: `libsteambootstrap.so`, `libevshim.so`, `libgnoverlay.so`, `libgndownload.so`, pulseaudio, fossilize, lsfg, kgsl shim, DNS shim, and others. |
| `app/src/{legacy,modern}/jniLibs/` | Per-flavor prebuilt Winlator natives (`libwinlator.so`, `libvortekrenderer.so`, `libvirglrenderer.so`, hook libs, patchelf). `legacy` also ships armeabi-v7a proot. |
| `app/src/main/assets/` (100 MB) | Bundled payloads: box64/wowbox64/fexcore `.tzst`, dxwrapper, input-control profiles, `redirect.tzst`, pulseaudio, steampipe, wine debug channel list, component download JSONs. |
| `app/src/{legacy,modern}/assets/` | Flavor-specific assets (for example the modern `libredirect-bionic-wx.so`). |
| `app/src/main/windows/` | Windows-side helper sources. |
| `app/src/test/` | ~535 JVM/Robolectric unit tests. `androidTest/` has ~10 instrumented tests. `sharedTest/`, `testModern/` hold support code and resources. |
| `app/schemas/` | Room schema JSONs (`room { schemaDirectory }`). |
| `ubuntufs/` | Empty-ish dynamic-feature module (manifest only). Kept for Play feature delivery; `SplitCompat.install` is called in `preLaunchApp`. |
| `iq80-leveldb/`, `snappy-java/` | Vendored forks, built from git submodules `*/upstream` (HTML5 save sync). `snappy-java/upstream/android/CMakeLists.txt` is the **only** native code Gradle builds (`app/build.gradle.kts:49-54`). |
| `manifest.json` | Component manifest (Proton, FEX, Box64, WOWBox64, DXVK, VKD3D, drivers). Debug builds bundle it; release builds fetch upstream's copy (section 4). |
| `keyvalues/` | Steam `appinfo` keyvalue dumps for a few games (test/reference data). |
| `tools/` | Build scripts for out-of-tree natives (comet, fossilize, gn-download, DNS shim, XR payload) and `bundletool-all-1.17.2.jar` used by CI. |
| `docs/` | Store API specs (`EPIC/GOG/AMAZON_API_SPEC.json`), `posthog-recipes.md`, this file. |
| `.github/workflows/` | CI (section 7). |

Package guide for `app/gamenative/`:

- `ui/`: Compose. `PluviaMain.kt` (navigation host plus `preLaunchApp`), `screen/` (library, settings, login, support, xserver, xr), `component/` (dialogs including the container config dialog, QuickMenu, invite overlay), `model/` (ViewModels).
- `service/`: `SteamService` (JavaSteam, about 6k lines), `epic/`, `gog/`, `amazon/`, `ea/`, `ubisoft/`, `rockstar/`, `store/` (store adapters), `download/`, cloud sync.
- `utils/`: container helpers (`ContainerUtils.kt`), manifest handling, Steam helpers (`SteamUtils.kt`, `SteamTokenLogin.kt`), launch dependencies, debug reports, best config.
- `gamefixes/`: per-game fixes keyed `STEAM_<appid>.kt`, `GOG_<id>.kt`, `EPIC_<catalogId>.kt`, with reusable types in `gamefixes/types/`.
- `display/`: Gamescope integration (`GamescopeServerComponent.java`, `GamescopePayload.kt`).
- `html5/`: WebView runtime for HTML5/Electron/RPG Maker games (bypasses Wine).
- `optimize/`: server-driven config tuning. `powercontrol/`: CPU/GPU governors and process pinning. `api/`: GameNative backend clients.
- `PrefManager.kt`: DataStore-backed global prefs. Winlator code also has its own SharedPreferences (`WinlatorPrefManager`, for example `enable_box86_64_logs`).

---

## 2. Launch path: tapping Play to a running Wine process

```
Library app screen (ui/screen/library/appscreen/*AppScreen.kt)
  -> PluviaMain.preLaunchApp()                        ui/PluviaMain.kt:2567
       container = ContainerUtils.getOrCreateContainer(appId)  (appId like "STEAM_550")
       GameFixesRegistry.applyFor()                   may flip launch flags
       OptimizeController.beforeLaunch()              server-driven change (section 8)
       ImageFSLegacyMigrator, executable check
       BestConfigService.resolveMissingManifestInstallRequests -> ManifestInstaller   :2882
       LaunchDependencies().ensureLaunchDependencies()                               :2909
       downloads: imagefs_{bionic,gamenative}.txz, patches, Steam archives           :2935-3086
       ImageFsInstaller.installIfNeededFuture()                                      :3108
       containerManager.activateContainer()  (symlink home/xuser -> xuser-<id>)      :3131
       "already playing elsewhere" check, cloud save sync (Steam/GOG/Epic/EA/Rockstar/Ubisoft)
  -> onSuccess = MainViewModel.launchApp()            ui/model/MainViewModel.kt:637
       Steam only: restoreSteamApi (real/bionic Steam) | replaceSteamApi (legacy DRM)
                   | replaceSteamclientDll (gbe_fork)                         :725-733
       emits MainUiEvent.LaunchApp -> navigate PluviaScreen.XServer
  -> XServerScreen composable (PluviaMain.kt:2414)
       WineInfo.fromIdentifier(container.wineVersion); imageFs.setWinePath   XServerScreen.kt:2518
       setupWineSystemFiles()  -> applyGeneralPatches, extractDXWrapperFiles,
                                  extractWinComponentFiles, extractSteamFiles :6125
       extractGraphicsDriverFiles()                                          :6773
       setupXEnvironment()                                                   :4513
         env (WINEDEBUG, SDL, DXVK...), launcher choice (glibc|bionic)       :4624
         getWineStartCommand() -> "wine explorer /desktop=shell,WxH winhandler.exe <cmd>"  :5098
         XEnvironment components (see below), startEnvironmentComponents()
```

Notes:

- The guest command is always `wine explorer /desktop=shell,<screen> winhandler.exe <game cmd>`
  (`XServerScreen.kt:4699`). `winhandler.exe` is Winlator's in-prefix helper. It talks to
  `com/winlator/winhandler/WinHandler.java` over UDP for process listing, killing, gamepad state.
- **Pre-install steps** (`utils/PreInstallSteps.kt`, `utils/preInstallSteps/`) such as redist
  installers, GOG scripts and Ubisoft Connect run as separate guest executions chained before the game
  (`chainPreInstallSteps`, `XServerScreen.kt` near 4840).
- `setPreUnpack` runs right before the guest starts: FEX code caches, Steamless unpack, the
  headless CEG pass, and Fossilize shader prep (`XServerScreen.kt:4760-4790`).

### XEnvironment components (`com/winlator/xenvironment/`)

`XEnvironment` is a list of `EnvironmentComponent`s started in order. The ones `setupXEnvironment` adds:

| Component | Role |
|---|---|
| `SysVSharedMemoryComponent` | SysV shm emulation over a unix socket (`libandroid-sysvshm.so` is preloaded). |
| `XServerComponent` (X11 session) **or** `GamescopeServerComponent` (`app/gamenative/display/`) | Java X server (`com/winlator/xserver/`, rendered by `com/winlator/renderer/`), or a Gamescope payload (`gamescope-gamenative-<ver>.tzst`) with XWayland. Chosen per container `displayServer`. |
| `NetworkInfoUpdateComponent` | Feeds network state to Wine. |
| `SteamClientComponent` | Winlator SteamPipe server. **Only when neither real nor bionic Steam is on** (`XServerScreen.kt:4818`). |
| `ALSAServerComponent` / `PulseAudioComponent` / `MicrophoneComponent` | Audio per `audioDriver`. |
| `VirGLRendererComponent` / `VortekRendererComponent` | GL/Vulkan forwarding renderers for those driver types. |
| `GlibcProgramLauncherComponent` **or** `BionicProgramLauncherComponent` | Starts the guest (below). |
| `WineRequestComponent` | Handles requests from Wine (for example opening URLs in the Android browser). |

### Container variants and launchers

`Container.containerVariant` is `glibc` or `bionic` (also an `html5` variant that routes to the WebView runtime).

- **glibc** (`GlibcProgramLauncherComponent.java`): imagefs `imagefs_gamenative.txz` plus
  `imagefs_patches_gamenative.tzst`. It runs `<imagefs>/usr/local/bin/box64 <guest cmd>`
  **directly**, with `libredirect.so` plus `libandroid-sysvshm.so` in `LD_PRELOAD` and `BOX64_RCFILE=/etc/config.box64rc`.
  The Winlator base class `GuestProgramLauncherComponent` still contains the old proot path (`libproot.so`),
  but the glibc subclass overrides `execGuestProgram` and does not use it. (The heads-up said "Box64 + proot".
  The current code shows no proot on this path.)
- **bionic** (`BionicProgramLauncherComponent.java`): imagefs `imagefs_bionic.txz`, Wine built for Android
  bionic libc. `getFinalCommand` (`:687`) is the key branch:
  - ARM64EC Proton (`wineInfo.isArm64EC()`): runs `wine` natively. x86-64 code is translated in-process by
    FEX's `libarm64ecfex.dll`. 32-bit WoW64 code goes through `HODLL=libwow64fex.dll` when the container emulator is
    `fexcore`, otherwise `HODLL=wowbox64.dll` (Box64's WoW64 DLL).
  - x86_64 Proton: runs `<bindir>/box64 wine ...`.
  - `LD_PRELOAD`: `libandroid-sysvshm.so`, `libevshim.so` (controller shm), `libgamenative_dns_v4mapped.so`,
    and the flavor's libredirect (`BuildConfig.PRELOAD_BIONIC_SO`: legacy `libredirect-bionic.so`, modern
    `libredirect-bionic-wx.so`; a "Disable libredirect" container option swaps in a minimal variant).
  - Gamescope sessions wrap the command (`wrapWithGamescope`).
  - FEX/WOWBox64 DLLs are applied into `system32` by `extractEmulatorsDlls` (`:870`) from installed contents or bundled assets.
- The container config UI shows separate 64-bit and 32-bit emulator pickers (`ContainerConfigDialog.kt:768-792`).
  The container JSON stores a single `emulator` field (`Container.java:137`). How the two pickers map onto it was not traced (**unverified**).

### Store integrations (where each game's command comes from)

`getWineStartCommand` (`XServerScreen.kt:5098`) branches on `GameSource` (from the container id prefix):

- **Steam**: see section 5. Install and library data come from `SteamService` (JavaSteam, `io.github.joshuatam:javasteam` snapshot).
- **GOG**: `GOGService.getGogWineStartCommand`, plus optional `GogGalaxyService` (comet, `libcomet.so`, `tools/build-comet.sh`).
- **Epic**: `EpicService`/`EpicGameLauncher` (Legendary-style auth/args), EOS overlay (`EpicOverlayManager`), `EpicSdkRestoreDependency`.
- **Amazon**: `service/amazon/`.
- **EA / Ubisoft / Rockstar** (also as Steam-owned titles): `service/store/StoreAdapter.kt` + `StoreGames`, helper archives (`EaHelperArchive`, `UbisoftHelperDeployment`, `RockstarHelperDeployment`), LSX/Demux servers (`EaLsxServer`, `UbisoftDemuxClient`). Under headless/bionic Steam, Rockstar/Ubisoft titles get stand-in launchers (`XServerScreen.kt:5508-5580`).
- **Custom games**: `A:` drive mapped to the game folder, `CustomGameScanner`.

### DRM handling (Steam)

- **SteamStub**: Steamless (`z:\Steamless\Steamless.CLI.exe`) unpacks executables when `needsUnpacking`/`unpackFiles`
  is set and neither real nor bionic Steam is on (`unpackExecutableFile`, `XServerScreen.kt:5897`).
- **gbe_fork / ColdClientLoader** (default): `experimental-drm-20261029.tzst` = gbe_fork 2026-09-27 experimental
  steamclient + ColdClientLoader + StubDRM64 (`PluviaMain.kt:211`, `SteamUtils.replaceSteamclientDll`).
  The app requests an encrypted app ticket from JavaSteam at launch (`XServerScreen.kt:4995`).
- **Use Legacy DRM**: replaces `steam_api(64).dll` in the game folder (`SteamUtils.replaceSteamApi`) and runs the exe directly.
- **CEG** (headless only): `runSteamHostCegPass` (`XServerScreen.kt:4412`) runs steamhost once with
  `STEAMHOST_CEG_ONLY=1` for games with custom executables.
- **Real/bionic Steam**: `SteamUtils.restoreSteamApi` puts the original DLLs back. Valve's client handles DRM.
  Bionic additionally extracts `steamclient-dlls-20260619.tzst` ("genuine Valve steamclient.dll for SteamStub").

---

## 3. ImageFS, containers, where things live on device

All paths are under the app's internal storage `/data/data/app.gamenative/files` unless noted.

| Path | Content |
|---|---|
| `imagefs/` | Root filesystem (`ImageFs.java`). `.img_version` gates reinstalls (`ImageFsInstaller.LATEST_VERSION = 31`). `opt/<proton>` symlinks into `imagefs_shared/proton`. |
| `imagefs/home/xuser-<containerId>/` | One container (Wine prefix `.wine/`, config JSON `.container`). `home/xuser` is a symlink to the active one (`ContainerManager.activateContainer`). Container ids look like `STEAM_550`, `GOG_<id>`, `EPIC_<n>`. |
| `imagefs_shared/proton/<verName>-<verCode>/` | Installed Wine/Proton contents (`ContentsManager.getContentTypeDir`). |
| `contents/<Type>/<verName>-<verCode>/` | Other installed contents (FEXCore, Box64, WOWBox64, DXVK, VKD3D, Turnip...). Each has `profile.json`. |
| `contents/adrenotools/<driverId>/` | Installed GPU drivers (`AdrenotoolsManager`). |
| `assets/dxwrapper/` | Cached raw `.tzst` DXVK/VKD3D builds (`ManifestInstaller.installTzstToCache`). |
| `files/*.tzst`, `*.txz` | Downloaded runtime archives (imagefs, `steam.tzst`, `steamhost-*.tzst`, `experimental-drm-*.tzst`, bionic Steam assets). Checked with `SteamService.isFileInstallable`. |
| `gamepad_shm/` | Controller shared memory written by `WinHandler` and read by `libevshim.so` in the guest. |
| `cache/sb_host.log`, `cache/sb_host_ready` | Bionic Steam host log and status (section 5). |
| External `Android/data/app.gamenative/files/` | `crash_logs/`, `wine_logs/`, `debug_reports/` (section 6). |

---

## 4. Components: packaging, versioning, download, install

### Component manifest (`manifest.json`)

`{ version, updatedAt, items: { driver[], dxvk[], proton[], fexcore[], box64[], wowbox64[], vkd3d[] } }`.
Each entry is `{ id, name, url, variant?, arch? }` (`utils/ManifestModels.kt`). At this commit: 120 drivers, 22 DXVK,
13 Proton, 8 FEX, 1 Box64, 2 WOWBox64, 7 VKD3D. URLs point at `https://downloads.gamenative.app/...`.

- `ManifestRepository.loadManifest` (`utils/ManifestRepository.kt`): **debug builds read the bundled copy**
  (`copyDebugManifest` task, `app/build.gradle.kts:35`). Release builds fetch
  `https://raw.githubusercontent.com/utkarshdalal/GameNative/refs/heads/master/manifest.json` (upstream, not the fork), cache it in
  `PrefManager.componentManifestJson`, and refresh daily.
- `ManifestInstaller` downloads and installs an entry: drivers go through `AdrenotoolsManager.installDriver` (zip),
  `.tzst` DXVK/VKD3D go to the cache dir, everything else (`.wcp`) goes through `ContentsManager`.
- `BestConfigService.resolveMissingManifestInstallRequests` installs whatever a container's config references
  but is missing, at launch (`PluviaMain.kt:2882`).
- Adding a Proton build also needs `BionicSteamAssetsDependency` maps updated for bionic Steam (section 5). The code comment there says "Add an entry when a Proton is added".

### `.wcp` packages (`com/winlator/contents/`)

A `.wcp` is a tar (XZ or Zstd, both tried, `ContentsManager.extraContentFile:166`) with `profile.json`:
`type` (Wine, Proton, Turnip, Vortek, Wrapper, VirGL, DXVK, VKD3D, Box64, WOWBox64, FEXCore), `versionName`, `versionCode`,
`description`, `files[] {source, target}` (targets use `${libdir}`, `${system32}`, `${syswow64}`, `${bindir}`... templates),
and for Wine/Proton `wine { binPath, libPath, prefixPack }`. Installs are checked against per-type "trusted file" lists
(`ContentsManager.java:28-46`). The entry name used in container config is `<type>-<verName>-<verCode>`
(`getEntryName`). For example, Proton `proton-11.0-2-arm64ec-13`.

A Proton's `prefixPack.tzst|txz` seeds new Wine prefixes (`ContainerManager.java:266`).
Wine/Proton builds are produced in **GameNative/proton-wine** (separate repo, not checked here).

### Bundled vs downloaded

- Bundled in APK assets: several box64/wowbox64/fexcore builds, `dxwrapper/`, `redirect.tzst`, input DLL archives,
  `pulseaudio-gamenative-*.tzst`, `wincomponents/wincomponents.json`.
- Downloaded on first launch: imagefs, `extras.tzst` (modern flavor), Windows components
  (`assets/wincomponents_download.json` -> `downloads.gamenative.app/wincomponents/*.tzst`), container files
  (`container_files_download.json`), graphics drivers (`graphics_driver_download.json`), Steam archives.
- Download helper: `SteamService.fetchFileWithFallback` (`service/SteamService.kt:2437`). The primary host is
  `downloads.gamenative.app`, the fallback an R2 bucket.

### GPU drivers

Bionic containers use the **Wrapper** Vulkan ICD (`libvulkan_wrapper.so`, `wrapper_icd.aarch64.json`) with an
adrenotools-loaded driver (Turnip for Adreno). Glibc containers use Turnip/Zink/VirGL/Vortek per `graphicsDriver`
(`extractGraphicsDriverFiles`, `XServerScreen.kt:6773`). `TU_DEBUG=nolrz` is added automatically for "gen8" drivers
(`XServerScreen.kt:4737-4741`). OpenGL goes through Mesa Zink (`GALLIUM_DRIVER=zink`). New containers on Adreno 85x
default to `Rutabaga-26.10.10` (commit 38e7181). DXVK and VKD3D env comes from `com/winlator/core/DXVKHelper.java`.

### Windows runtime pieces (where Media Foundation / codecs / redists plug in)

Relevant to heads-up (1), Black Ops 3 failing with a Media Feature Pack / Media Foundation error. **Not investigated.** Code that would be involved:

- **Win components** (`Container.wincomponents` string, `Container.DEFAULT_WINCOMPONENTS`,
  `assets/wincomponents/wincomponents.json`). Each id maps to a set of DLLs, downloaded as
  `wincomponents/<id>.tzst` and switched native/builtin in the registry by `WineUtils.setWinComponentRegistryKeys`
  (`com/winlator/core/WineUtils.java:264`), applied in `extractWinComponentFiles` (`XServerScreen.kt:6672`).
  The only media-related component is `wmdecoder` (`wmvcore, wmasf, wmadmod, wmvdecod`). **No Media Foundation
  component exists** (no `mfplat`/`mf`/`mfreadwrite` id). A new component would go in `wincomponents.json`,
  `wincomponents_download.json`, the server bucket, and the container dialog (`ContainerConfigDialog.kt:173`).
- **Proton's builtin Media Foundation** (mfplat, mfreadwrite, winegstreamer) lives in the Proton build (proton-wine repo).
  GStreamer plugins: `GST_PLUGIN_PATH=<imagefs>/usr/lib/gstreamer-1.0` (`BionicProgramLauncherComponent.java:357`).
  Container option `gstreamerWorkaround` sets Proton `MEDIACONV_*` env (`Container.MEDIACONV_ENV_VARS`).
- **Per-game fixes**: `gamefixes/` (`GameFixesRegistry.applyFor`, keyed `STEAM_<appid>`). Types include `RegistryKeyFix`,
  `WineEnvVarFix` (for example `WINEDLLOVERRIDES`), `RedistDllExtractFix`, `PrefixFileFix`, `LaunchArgFix`.
  `EPIC_7f6bb22e...kt:283` already manipulates `mf`/`mfplat` overrides, which makes it a precedent. There is no `STEAM_311210` (BO3) fix today.
- **Redistributables**: Steam `_CommonRedist` installers run as pre-install steps (`installRedistributables`,
  `XServerScreen.kt:5861`, `utils/RedistComponents.kt`, `RedistInstallerExtractor.kt`, `SteamRedistDepots.kt`);
  GOG/Epic equivalents are in `GogRedistDependencies.kt` and `EpicRedistPrereqs.kt`.
- **Community/"best" configs** (server): `BestConfigService`, `CommunityConfigService`, keys in `api/SuggestionConfigKeys.kt`.

---

## 5. Steam client options

### The settings

Per-container. UI: container config dialog, General tab (`ui/component/dialog/GeneralTab.kt:462-512`).

| UI | JSON key / Java | Values |
|---|---|---|
| "Launch Steam Client" | `launchRealSteam` / `Container.isLaunchRealSteam()` | off (default) / on |
| "Steam Type" (only shown when the above is on) | `steamType` / `getSteamType()` | `headless` (default), `normal`, `light`, `ultralight` (`Container.java:86-89`) |
| "Enable Experimental Bionic Steam" (**only shown for bionic containers**) | `launchBionicSteam` / `isLaunchBionicSteam()` | off (default) / on |

- The UI makes the two toggles mutually exclusive: enabling one clears the other (`GeneralTab.kt:467-470, 506-510`).
  `isLaunchHeadlessSteam()` = `launchRealSteam && steamType == headless` (`Container.java:448`).
- **Stored** in the container's `.container` JSON (`Container.java:843-890`, `imagefs/home/xuser-<id>/.container`).
  **Defaults for new containers** come from global prefs `launch_real_steam` / `launch_bionic_steam`
  (`PrefManager.kt:651-671`, DataStore) via `ContainerUtils.getDefaultContainerData` (`ContainerUtils.kt:152`).
  These are written when you save the *default* container config in Settings (`setDefaultContainerData`, `ContainerUtils.kt:230`).
  `steamType` has no global pref. It defaults to `headless` (`ContainerData.kt:40`, `DefaultVersion.STEAM_TYPE`).
- Also changed by: game fixes (`gamefixes/types/BionicSteamClientFix.kt` forces bionic Steam on for Steam apps
  4320000 and 3602270), server best configs / support suggestions (keys `launchRealSteam`, `launchBionicSteam`,
  `steamType` in `ContainerUtils.kt:713-715`), XR builds (force headless, `ContainerUtils.kt:1333`), and temporary
  intent overrides (`IntentLaunchManager`).

**Is "bionic Steam" the same as the experimental toggle?** Yes, verified. `isLaunchBionicSteam()` is only set by
the "Enable Experimental Bionic Steam" switch (`R.string.launch_bionic_steam`), a game fix, or a server config.
Do not confuse it with the **bionic container variant** (`Container.BIONIC`) or `BionicProgramLauncherComponent`,
which launches *every* game in a bionic container whatever the Steam mode. Bionic Steam requires a bionic
container: the UI hides the switch otherwise, and `BionicSteamClientFix` skips non-bionic containers.

### Mode A: no Steam client (Launch Steam Client off, bionic Steam off)

- Command: `winhandler.exe "C:\Program Files (x86)\Steam\steamclient_loader_x64.exe"` (gbe_fork ColdClientLoader).
  `SteamUtils.writeColdClientIni` points it at the game exe. With **Use Legacy DRM** (or a `.bat`), the game exe is run directly
  with `steam_api` replaced (`XServerScreen.kt:5612-5634`).
- Provides: gbe_fork's emulated Steamworks (`steam_settings/`, `configs.main.ini` with `disable_lan_only=1` online,
  `offline=1` in Steam Offline Mode, `SteamUtils.kt:1382-1392`). Achievements are tracked by the app
  (`AchievementWatcher` watching gbe save dirs, `XServerScreen.kt:5079`). JavaSteam reports "playing"
  (`SteamService.notifyRunningProcesses`, `MainViewModel.kt:1166`) and fetches the encrypted app ticket. Cloud saves go through `SteamAutoCloud`.
  `PROTON_DISABLE_LSTEAMCLIENT=1`; Winlator `SteamClientComponent` started.
- Does **not** provide real friends, lobbies, invites, rich presence to friends, the Steam overlay, or the Quick Menu
  Invite tab (`SteamInviteState.createIfAvailable` returns null, `ui/component/SteamInviteState.kt:115-121`).

### Mode B: Launch Steam Client + Headless (`steamhost`)

- Downloads `steamhost-20261119.tzst` ("Valve client tree build 1788652215 + headless steam.exe",
  `PluviaMain.kt:209`) and extracts it into the prefix's `Program Files (x86)/Steam`, once per archive version
  (`.gamenative_headless` marker, `extractSteamFiles`, `XServerScreen.kt:7139`).
- Command: plain `steam.exe`, which is GameNative's **steamhost** (closed binary, not in this repo). It is configured by env
  (`XServerScreen.kt:5546-5600`): `STEAMHOST_ACCOUNT`, `STEAMHOST_TOKEN` (refresh token sealed with
  `SteamHostAuth.seal`), `STEAMHOST_STEAMID64`, `STEAMHOST_APPID`, `STEAMHOST_GAME_CMD/DIR/INSTALL_DIR`,
  `STEAMHOST_LAUNCH_OPTION`, `STEAMHOST_OFFLINE`, `STEAMHOST_STEAMINPUT`, `PROTON_DISABLE_LSTEAMCLIENT=1`,
  `PROTON_LIMIT_ADDRESS_SPACE=1`. Steamhost logs on, then starts the game itself.
- Progress: steamhost writes one word to `Steam/steamhost_status` (`starting/logon/connecting/retry/waiting/launching/launched`
  or `failed <reason>`), mirrored onto the boot splash by `SteamHostStatusWatch.kt`. Failures map to
  "connection / refused / other" messages.
- Provides: Valve's real Windows steamclient (Steamworks IPC, DRM/CEG, tickets, multiplayer).
  Achievements come via `SteamHostAchievementPoller`. The Quick Menu Invite tab talks to a command server
  (`SteamOverlayClient`: abstract socket `gamenative-steam-overlay`, else TCP `127.0.0.1:57349`; commands
  `PING/SELF/LIST/INVITE/ACCEPT/RPJOIN/POLL/ACH`). Which endpoint steamhost serves is **unverified**.
  Cloud saves for Rockstar/Ubisoft titles are synced by the app (`PluviaMain.kt:3534-3600`).

### Mode C: Launch Steam Client + Normal / Light / Ultra Light (Valve GUI client)

- Downloads `steam.tzst` (full Valve client, version not pinned in code) and `steam-token.tzst` (`PluviaMain.kt:3067-3086`).
  `extractSteamFiles` replaces a headless or bionic `steam.exe` with the real tree.
- Login: `SteamTokenLogin.setupSteamFiles()` (`utils/SteamTokenLogin.kt`, called at `XServerScreen.kt:4965`) writes
  `config/config.vdf`, `loginusers.vdf`, `local.vdf`. The refresh token is encrypted by running `steam-token.exe` under Wine.
- Command: `steam.exe -silent -vgui -tcp -nobigpicture -nofriendsui -nochatui -nointro -applaunch <appid>` (`XServerScreen.kt:5542-5545`).
- `steamType` normal/light/ultralight only selects `/etc/config.box64rc` (`default/lightsteam/ultralightsteam.box64rc`,
  `GuestProgramLauncherComponent.java:332-343`). That affects **Box64 only**. On an ARM64EC Proton container with
  FEX as emulator it should make no difference (**unverified**).

### Mode D: Enable Experimental Bionic Steam

Two halves, Android side and Wine side.

- **Launch dependencies** (`utils/launchdependencies/BionicSteamAssetsDependency.kt`), all downloaded into `files/`:
  `steam.exe` or `steam-proton11.exe` (Wine-side helper, picked per Proton id), `steamclient-dlls-20260619.tzst`, `cacert.pem`,
  `lsteamclient-<arch>-proton<N>.tzst` (not needed for Proton 11.0-2 builds, whose `.wcp` bundles lsteamclient; the
  user's `proton-11.0-2-arm64ec-13` is in that set), and `steam-androidarm64-20260709.tzst`, which provides Valve's Android
  `libsteamclient.so` extracted to `imagefs/usr/lib/` (version marker `.bionic_steam_version`).
- **Every boot** (`extractSteamFiles`): stale `config.vdf/loginusers.vdf/local.vdf` deleted; steamclient DLLs extracted;
  helper copied as `Steam/steam.exe`; Proton's `lsteamclient.dll` copied into `system32`/`syswow64`; registry
  `HKCU\Software\Valve\Steam\ActiveProcess` (`ActiveUser`, `SteamClientDll(64)`, `Universe`) written.
- **Android side** (`BionicProgramLauncherComponent.addRealSteamEnvVars` `:940` and `bootstrapNativeSteamClient` `:1005`,
  called at `:466`): env `WINESTEAMCLIENTPATH(64)=<Steam>/linux{32,64}/steamclient.so`, `_STEAM_SETENV_MANAGER=1`,
  `STEAM_BASE_FOLDER`, `SteamOS=1` (so `IsOverlayEnabled()` returns true for invite UIs), `Steam3Master=127.0.0.1:57343`,
  `SteamClientService=127.0.0.1:57344`, `SteamGameId/SteamAppId`, `SteamUser`, `STEAMID`. Then
  `SteamBootstrap.start()` stores config and `prepareApp(appId)` (`SteamBootstrap.kt:121`) spawns
  `nativeLibraryDir/libsteambootstrap.so <appId> <libsteamclient.so> <readyFile>` as a **separate process**. It passes `HOME`,
  `Steam3Master`, `SteamClientService`, `SB_ACCOUNT`, `SB_REFRESH_TOKEN`, `SB_STEAMID64`, then waits up to 60 s for
  `cache/sb_host_ready` to read `READY`/`FAILED:<reason>`/`CLOSED`. Output is appended to `cache/sb_host.log`.
  The javadoc saying the .so is "loaded into the Android process via JNI" is stale: the current code spawns a host process.
  `prepareApp` is described as pre-warming PICS and the encrypted ticket ("otherwise stalls at Validating Subscriptions").
- **Game command**: the game exe directly, from `C:\Program Files (x86)\Steam\steamapps\common\<dir>\` (`XServerScreen.kt:5508-5541`).
  Steamworks calls go game -> `steam_api` -> `steamclient.dll` -> Proton `lsteamclient.dll` -> unix side -> IPC to the
  host process. That chain is inferred from env names and comments (**unverified**, the bootstrap source is withheld).
- Provides: the Quick Menu Invite tab and friend joins via the host's command socket (`SteamOverlayClient.kt` docs:
  "the app's only route to the friends list, to sending a game invite..."), achievements (`ACH` poll).
- Exit: `SteamBootstrap.stop()` sends SIGTERM to the host (`XServerScreen.kt:5775`). When bionic Steam is off, its assets are
  removed from the prefix (`cleanupBionicSteamAssets`).

### Why heads-up (2) might behave the way it does (Left 4 Dead 2, app 550; hypotheses, **unverified**, need logs)

1. **Headless: online works, friends' games not listed.** Online works because steamhost runs Valve's real client.
   L4D2's "join a friend's game" list depends on the client knowing friends' persona and game/lobby info
   (ISteamFriends / matchmaking). Steamhost has no friends UI, and whether it requests friend persona/game data is decided
   inside the closed binary. Check: during a headless session, open the Quick Menu Invite tab. If the friend shows as
   playing L4D2 and joinable, the client has the data and the issue is game-side. If the list is empty or shows
   the friend without a game, steamhost lacks friend presence. Also try an invite from the friend's PC and accept it in the
   Quick Menu. `WorkshopManager.kt:2661` has L4D2-specific addon handling (not online related, but touches the same game folder).
2. **Normal: "Launching game...", black screen, crash.** "Launching game..." is the generic `BootProgress.Phase.LAUNCH` text
   (`utils/BootProgress.kt:49`) shown right before `steam.exe` starts. It does not mean Steam got as far as launching L4D2. At
   boot the GUI client runs its bootstrapper (version/self-update check), logs in from the prepared `config.vdf`/`local.vdf`,
   and starts `steamwebhelper.exe` (Chromium/CEF, multi-process, heavy JIT) before `-applaunch`. Likely failure points:
   steamwebhelper/CEF under FEX on ARM64EC, a self-update of the `steam.tzst` tree, a rejected token leaving a hidden
   (`-silent`) login window, or the Steam window not showing under Gamescope. `-vgui` may be ignored by current clients
   (as far as I know). Needed: logcat plus Wine log, and `Steam/logs/*.txt` from the prefix (bootstrap, webhelper, connection logs).
   The Light/Ultra Light types will not help on FEX (box64rc only).
3. **Experimental bionic: offline works, cannot connect online.** The game runs directly, so offline works whether or not
   the host is healthy. Online needs: the host process `READY` (check `sb_host_ready`/`sb_host.log`), a successful CM
   logon with the app's refresh token (`SB_REFRESH_TOKEN`; whether a token minted for the app's JavaSteam login is
   accepted by this client logon is unknown), `cacert.pem` for the client's HTTPS, ticket pre-warm (`prepareApp`), and then
   the game's own auth-session tickets / Steam networking (SDR) through the bridge. Note `SteamBootstrap` **logs nothing to
   logcat** and swallows all errors (`SteamBootstrap.kt`). The only evidence is `cache/sb_host.log`, which no in-app export
   includes (section 6).

---

## 6. Logging and log export

| What | Where | How to get it |
|---|---|---|
| App logcat (Timber) | logcat. Debug builds plant `Timber.DebugTree`; release builds plant `ReleaseTree` (INFO+ only, `ReleaseTree.kt`). Android `Log.d` calls from Winlator code are not filtered. | Settings -> Debug -> **Save logcat**: last 1000 lines for the app PID (`CrashHandler.getAppLogs`, `SettingsGroupDebug.kt:114-127`). |
| Guest stdout/stderr | logcat tag `System.out` (`ProcessHelper.java` `createDebugThread`: each line when `PRINT_DEBUG`, only for processes started while a debug callback is registered; the `ProcessOutput` variant is never called). When **Enable Wine Debug Logs** or **Enable Box86/64 Logs** is on it goes to `wine_logs/wine_debug.log` instead (`ProcessHelper.setEchoOutputToLogcat`); a **Get AI help** run writes `debug_run_<appId>.log` and keeps the logcat copy. | Settings -> Debug -> **View game debug log** -> Save. |
| Crash reports | `crash_logs/pluvia_crash_*.txt` with recent logcat (`CrashHandler.kt`). | Settings -> Debug -> View crash log -> Save. |
| **Get AI help** debug run | Forces `WINEDEBUG=warn+seh,+loaddll,+process,+timestamp,+pid,+tid`, `DXVK_LOG_LEVEL=info`, `VKD3D_DEBUG=warn`, writes `wine_logs/debug_run_<appId>.log`, captures full `logcat -v threadtime` (after `logcat -c`). On exit packs `debug_reports/<appId>_<ts>/` with `header.json` (device, GPU, app version, full container JSON, perf), `log.gz` (head 1 MB + tail 7 MB), `logcat.gz`, `perf.json`, `cpu_profile.json`, `exit_trace.txt` (`DebugReportUtils.kt`). | Game menu "Get AI help" (`option_ai_debug_run`). The report can be shared through the Android share sheet (FileProvider, `PluviaMain.kt:1795-1822`) or uploaded to support/AI (`SupportViewModel.sendLogs`, relay server). |
| Bionic Steam host | `cache/sb_host.log` (internal). | **Export launch logs** (`bionic_steam/`). adb: `run-as <pkg> cat cache/sb_host.log`. |
| Headless steamhost | `Steam/steamhost_status` in the prefix. Valve client logs in `Steam/logs/`. | **Export launch logs** (`steam/`). |
| Launch record | `<container>/.gamenative/last_launch/` (`launch_info.json`, `guest_output_tail.txt`, `container_config.json`), written at session exit by `LaunchLogBundle.recordSession`. | **Export launch logs** zip (`LaunchLogBundle.export`), see `docs/CAPTURING_LOGS.md`. |

Verbosity controls:

- `WINEDEBUG`: default `-all`. With "Enable Wine Debug Logs" it becomes `+` plus each channel picked in "Select Wine Debug Channels"
  (`PrefManager.wineDebugChannels`, list in `assets/wine_debug_channels.json`) (`XServerScreen.kt:4581-4601`).
  **Container env vars are merged after this** (`envVars.putAll(container.envVars)`, `:4716`), so a per-container
  `WINEDEBUG` (or `DXVK_LOG_LEVEL`, `VKD3D_DEBUG`, `TU_DEBUG`, `FEX_*`, `BOX64_LOG`) wins, even over a debug run.
- Diagnostics mode adds `WRAPPER_DIAG=1`, `WRAPPER_LOG_LEVEL=info`, `WINEDEBUG=+vulkan`.
- Box64 logs: `enable_box86_64_logs` (Winlator prefs). The bionic launcher reads it with default `true`
  (`BionicProgramLauncherComponent.java:285`) while the settings UI defaults to `false`.
- Useful logcat tags: `System.out` (guest output), `ProcessHelper`, `BionicProgramLauncherComponent`, `GlibcProgramLauncherComponent`,
  `XServerScreen`, `preLaunchApp`, `GameFixes`, `ContentsManager`, `Extraction`, `SteamTokenLogin`, `achievements`,
  `EVSHIM_HOST`, `PowerManager`, `installRedist`, `GameNativeApi`, `SteamInviteState`.
- Logged env vars go through `EnvVarRedaction`. Caution when sharing logs: `SteamTokenLogin` debug-logs the
  obfuscated token (`SteamTokenLogin.kt:98-99`, debug builds only).

---

## 7. Build, CI, tests

- **Toolchain**: AGP 8.8.0, Gradle wrapper 8.12.1, Kotlin 2.1.21, KSP, Hilt 2.55, Room 2.8.4, Compose BOM 2025.01.01
  (`gradle/libs.versions.toml`). `compileSdk 36` (AGP warns it was tested up to 35), Java/Kotlin target 17, NDK
  `27.3.13750724`, CMake `3.22.1` (snappy only). Gradle JVM `-Xmx8192m`, Kotlin daemon `-Xmx4g` (`gradle.properties`),
  configuration cache on.
- **JDK**: CI uses Temurin 17. In a cloud VM with OpenJDK 21.0.13, `:app:assembleModernDebug` got through configuration, most
  dependency resolution, resources, KSP (Hilt/Room) and dexing of dependencies, and was inside `compileModernDebugKotlin` with no
  compiler errors when it aborted. Maven Central returned HTTP 429 (rate limit via the VM's proxy) for
  `openxr_loader_for_android` and the Meta Horizon SDK. A full JDK 21 build is therefore **not verified**. Nothing
  so far suggests JDK 17 is required. Use 17 to match CI if in doubt.
- **`assembleModernDebug` also resolves `modernXr` dependencies** (task `generateModernXrDebugFeatureTransitiveDeps`, which is likely
  triggered by the `ubuntufs` dynamic feature declaring all four flavors; **unverified** why). A non-XR debug build therefore
  still needs `org.khronos.openxr:openxr_loader_for_android` and `com.meta.horizon.platform.sdk:*` to download.
- **Flavors** (dimension `androidApi`): `legacy` (targetSdk 28, arm64-v8a + armeabi-v7a), `modern` (minSdk 29,
  targetSdk 36, arm64 only), and `legacyXr`, `modernXr` (Meta Quest). **Build types**: `debug`, `release`
  (minified, debug-signed), `release-signed`, `release-gold` (`.gold` suffix). For an S25+ use `modernDebug`.
- **Submodules**: `iq80-leveldb/upstream` and `snappy-java/upstream` are required. The other two (`adrenotools`, `lsfg-vk-android`)
  are not needed for the Gradle build.
- **local.properties / Gradle properties / env** (all optional for a debug build): `sdk.dir`, `POSTHOG_API_KEY`,
  `POSTHOG_HOST`, `STEAMGRIDDB_API_KEY`, `CLOUD_PROJECT_NUMBER` (Play Integrity), `REVENUECAT_API_KEY` (has a built-in
  default), `META_APP_ID`, `PRODUCT_SKU` (XR). Signing for `release-signed` reads `app/keystores/keystore.properties`.
- **Tasks**: `:app:assembleModernDebug`, `:app:testModernDebugUnitTest` (CI runs `test{Legacy,Modern}DebugUnitTest`),
  `:app:lintKotlin` / `:app:formatKotlin` (kotlinter, `.run/` configs), `-PmanifestTests` enables
  `ManifestIdCorrelationTest` (downloads every manifest entry).
- **CI** (`.github/workflows/`): `pluvia-pr-check.yml` runs unit tests for Legacy and Modern on PRs to `master` (dummy PostHog creds for
  forks). `app-release-signed.yml` runs on push to `master` and needs keystore/PostHog/SteamGridDB secrets (it will fail on this fork).
  `adhoc-signed-build.yml` is gated to `github.actor == 'utkarshdalal'`. `tagged-release.yml` runs on `v*` tags (secrets).
  `issues-contributors-only.yml` auto-closes issues from non-contributors. None of them produces an unsigned/debug
  APK for a fork. A fork build workflow is still to do.
- **SDK packages actually needed** (as installed in this VM): `platforms;android-36`, `build-tools;35.0.0`,
  `ndk;27.3.13750724`, `cmake;3.22.1`. Gradle auto-installed `platform-tools`.

---

## 8. Server and telemetry dependencies

| Feature | Endpoint / SDK | Notes |
|---|---|---|
| Analytics | PostHog (`POSTHOG_API_KEY/HOST`), `PluviaApp.kt:155-179` | No key: `optOut = true` (nothing recorded or sent). The SDK itself does not reject a blank key. "Usage Analytics" toggle (`PrefManager.usageAnalyticsEnabled`) gates optional events. |
| Purchases ("member"/Pro, Gold) | RevenueCat `com.revenuecat.purchases` | Default public key baked in (`app/build.gradle.kts:85`), tied to the official package (**unverified**). |
| Backend | `https://api.gamenative.app` (`api/GameNativeApi.kt`): best config, compat, device/GPU stats, shader cache, Optimize, account, supporters, code maps, update check | Debug builds use `BuildConfig.DEBUG_API_BASE_URL` (upstream default `http://10.0.2.2:8787`, which a phone cannot reach; the fork's debug build type sets the public API) unless `adb shell setprop debug.gamenative.api_base <url>`. POSTs carry a Play Integrity token; some calls add key attestation (`KeyAttestationHelper`) and the signing-certificate hash. `utils/PlayIntegrity.kt` says the API serves official builds only. Do not try to bypass it. |
| Support chat, AI help, debug-report upload | `https://relay.gamenative.app` (`api/SupportApi.kt`, `DebugReportApi.kt`) | Discord linking. "Hide AI features" pref hides AI debug offers. |
| Optimize | `optimize/` (`OptimizeController.beforeLaunch`, `OptimizeApi`) | Server decides the next config change and the app judges the session at exit. Member feature. |
| FEX code maps | `FexCodeMaps`, upload pref `fex_code_cache_enabled` (default on) | Uploads translated-code maps. |
| Downloads | `downloads.gamenative.app`, R2 fallback | All runtime payloads. |
| Component manifest | raw.githubusercontent.com upstream `master` | Release builds only. |
| SteamGridDB | `STEAMGRIDDB_API_KEY` | Custom-game art. Optional. |
| Nexus Mods | OAuth (`app.gamenative://oauth`), API | Mod import. |
| Stores | Steam (JavaSteam), Epic, GOG, Amazon, EA, Ubisoft, Rockstar OAuth activities in the manifest | |

---

## 9. Fork vs upstream

- When this was written the clone was shallow (50 commits, `git rev-parse --is-shallow-repository` = true). All 50 are upstream squash merges (`(#NNNN)`)
  by upstream authors, and the fork's `master` on GitHub is at the same commit `f8f8182` (2026-11-26). No fork-only commits or PRs
  are visible.
- **Upstream (`utkarshdalal/GameNative`) could not be queried from this session.** Its GitHub access is limited to
  this fork. Whether upstream has moved past `f8f8182` is **unverified**.

---

## 10. Side-by-side debug build

Done on branch `claude/fork-side-by-side-build`:

1. **Application ID / label / signing**: the `debug` build type has `applicationIdSuffix = ".fork"`, the manifest label
   placeholder `${appLabel}` = "GameNative Fork" (default `@string/app_name`, so every locale is covered), a
   `versionNameSuffix` from `-Pgamenative.versionNameSuffix`, and the committed `forkDebug` signing config
   (`app/fork-debug.keystore`, PKCS12, alias `fork`, cert SHA-256 `547d7d9d...a863ea`). `namespace` stays `app.gamenative`,
   so `R`/`BuildConfig`, activity class names and `IconSwitcher` (`ComponentName(context, className)`) are unaffected.
2. **FileProvider**: already `${applicationId}.fileprovider`; callers use `context.packageName`/`BuildConfig.APPLICATION_ID`.
3. **Controllers**: `BionicProgramLauncherComponent` now sets `EVSHIM_BASE_PATH=<filesDir>` (`libevshim.so` fell back to
   `/data/data/app.gamenative/files`, where `WinHandler` does not write in a renamed build), and builds the legacy
   `imagefs/tmp/gamepad*.mem` paths from `ImageFs`. The same bug affects upstream's `release-gold` (`.gold`) build.
4. **Other Java/Kotlin hardcodes**: `Container.APP_DATA_DIR`/`STORAGE_DRIVE_PATH` (from `BuildConfig.APPLICATION_ID`) for
   `MEDIACONV_*` and the default `E:` drive; `WineUtils` E: repair; `PerfSampler`; `DXVKHelper` uses `imageFs.cache_path`.
5. **API**: `GameNativeApi` debug default is `BuildConfig.DEBUG_API_BASE_URL` (upstream: `http://10.0.2.2:8787`; fork
   debug: `https://api.gamenative.app`). PostHog opts out when no key is set.

Still embedded in prebuilt payloads (not fixable without rebuilding them; **unverified on device**):

- Bundled glibc `box64` (`assets/box86_64/box64-*.tzst`): ELF interpreter `/data/data/app.gamenative/files/imagefs/usr/lib/ld-linux-aarch64.so.1`,
  so glibc containers probably cannot start. `redirect.tzst`'s glibc `libredirect.so` also contains `app.gamenative`.
- Gamescope payload (`gamescope-gamenative-20261121.1.tzst`): `Xwayland` has `/data/user/0/app.gamenative/files/gamescope/{bin,share/X11/xkb,tmp/xkb,share/fonts}`
  compiled in (xkbcomp, keymaps, fonts). `XKB_CONFIG_ROOT` only covers libxkbcommon, so Xwayland's keymap compile likely
  fails and the Gamescope display server with it.
- `libredirect-bionic*.so` writes `/data/data/app.gamenative/cache/ffp_stats.%d` (Faster external loading stats only).
- The bionic imagefs (`imagefs_bionic.txz`, scanned 2026-11-27) contains no package path. `libkgslshim.so` (XR only) matches by substring.

Not changed (by design):

- URL schemes `home://pluvia`, `gamenative://run`, `gamenative://discord-linked`, `nxm://`, `app.gamenative://oauth`
  (`AndroidManifest.xml`) are claimed by both installs. Provider-registered redirect URIs cannot change.
- Server-gated features (section 8) and the release manifest URL (upstream `master`). `UpdateChecker` may offer the official update.
- Storage: a second app ID means a second imagefs, containers, downloads and Steam login.
