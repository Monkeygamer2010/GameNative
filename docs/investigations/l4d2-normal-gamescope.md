# L4D2, Steam Type = Normal, display server = Gamescope: the session ends while Steam starts

Status: **root cause identified from the shipped binaries**. Every on-device symptom in the reports is consistent with it.
It has not been confirmed with the new reaper-view log on a device yet (section 6).
Code read at fork commit `e9a206f1`/`8e6ca205` (base `f8f8182`, upstream 1.4.1).
Binary analysis of `gamescopereaper` from the payloads on `downloads.gamenative.app` used NDK 27 `llvm-objdump`/`llvm-nm`.
The binaries are not stripped.

## 1. Summary

The Gamescope session reaper shipped since payload **20261116.1** (first in **1.4.1-prerelease**, 2026-11-18) ends a
session when, after it has seen at least one "guest" process, no guest has been running for **2 seconds**.

A **guest** is any process in `/proc` whose `cmdline` `argv[0]` or `argv[1]` names a `.exe` that:
- is not under a `windows\` (or `windows/`) directory, and
- is not one of `gn-activate.exe`, `winhandler.exe`, **`steam.exe`**, **`steamwebhelper.exe`**, `steamhost32.exe` or `eastub.exe`.

In Normal mode, Valve's client (`steam.exe`) and its CEF (`steamwebhelper.exe`) never count. The first processes that do
count are Steam's four GPU probes (`gldriverquery(64).exe`, `vulkandriverquery(64).exe` under `Steam\bin`). When the last
probe, the 32-bit `vulkandriverquery.exe`, exits, nothing counts until `left4dead2.exe` starts. That takes Steam more than
2 s, so the reaper logs `No guest process left. Ending session.`, SIGKILLs everything it parented and exits. gamescope then
logs `Primary child shut down!` and exits normally (status 0). The app ends the session as `guest_terminated`.

X11 has no reaper. Headless runs no probes: `steamhost` is `steam.exe` and `steamhost32.exe`, both excluded, and the first
counted process is the game launcher or the game itself.

## 2. Launch chain: Gamescope vs X11

| Step | X11 | Gamescope | Where |
|---|---|---|---|
| Display choice | `SessionDisplay.X11` | `SessionDisplay.GAMESCOPE`, decided once per session from `bootToContainer`, `resolveDisplayX11(container)` (bionic + `displayServer=gamescope`) and pending pre-install steps | `XServerScreen.kt:747-759`, `:6386`, `Container.java:349` |
| Display component | `XServerComponent` (Java X server) | `GamescopeServerComponent`: wayland input injector + command queue. It does **not** start gamescope | `XServerScreen.kt:4813-4816`, `display/GamescopeServerComponent.java` |
| Launcher mode | `setGamescopeModeOverride(false)` | `setGamescopeModeOverride(true)` | `XServerScreen.kt:4647` |
| Guest env | bionic env | plus `applyGamescopeEnv`: `LD_PRELOAD …/libgndrm_shim.so`, gamescope `lib/` first in `LD_LIBRARY_PATH`, `PATH=<payload>/bin:…` (gamescope `execvp`s `gamescopereaper`), `XDG_RUNTIME_DIR`, `XKB_CONFIG_ROOT`, `WLR_XWAYLAND=<payload>/bin/Xwayland`, `VK_ICD_FILENAMES=<payload>/…/adrenotools_gamescope.aarch64.json`, `GNDRM_*` | `BionicProgramLauncherComponent.java:577-665` |
| Guest command | `<wine>/wine explorer /desktop=shell,WxH winhandler.exe <game cmd>` | `<payload>/bin/gamescope --backend drm --expose-wayland [--hdr-enabled] [--reshade-effect …] <scaler> <geometry> -- <the same wine command>` | `BionicProgramLauncherComponent.java:687-722` (`getFinalCommand`, `wrapWithGamescope`) |
| Exec | `ProcessHelper.exec` (modern builds prefix `/system/bin/linker64 `) | same | `BionicProgramLauncherComponent.java:563`, `ProcessHelper.java:309` |
| Normal Steam game cmd | `"C:\Program Files (x86)\Steam\steam.exe" -silent -vgui -tcp -nobigpicture -nofriendsui -nochatui -nointro -applaunch 550` | same | `XServerScreen.kt` `getWineStartCommand` (Normal branch) |

Start order under Gamescope (from the shipped `bin/gamescope`, not built here):

1. The app starts `gamescope`, which brings up wlroots and Xwayland.
2. In `LaunchNestedChildren`, gamescope unsets `ENABLE_VKBASALT`, `SDL_VIDEODRIVER` and `SDL_VIDEO_DRIVER`, sets
   `ENABLE_GAMESCOPE_WSI=1`, and spawns `gamescopereaper [--respawn] -- <wine command>` (`SpawnProcessInWatchdog`).
   It records the reaper pid (`SetSessionReaper`) and starts the `gamescope-wait` thread.
3. That thread blocks in `WaitForChild(reaper)`. When the reaper exits it logs **`[gamescope] launch: Primary child shut
   down!`** and calls `ShutdownGamescope()`.

So in gamescope's terms the **primary child is `gamescopereaper`**. The reaper's own primary child is the `wine explorer
/desktop=shell …` process, which stays alive for the whole session.

gamescope also sends the reaper `SIGUSR1` (`KickSessionReaper`) on X window map and destroy and from Xwayland dispatch.
This only makes the reaper re-check sooner.

`gamescopereaper` and `gamescope` are **prebuilt**, in `gamescope-gamenative-<ver>.tzst` (`display/GamescopePayload.kt`,
current `20261121.1`). They are not built from source here and there is no submodule. Per commit ce378f01 they come from
**GameNative/gamescope** (PR #19 at `62bb92c` for 20261030.1; the gn-activate payload references GameNative/gamescope#38).
That repository is outside this session's access, so the logic below is reconstructed from disassembly. The binary carries
`../src/Apps/gamescopereaper.cpp` and `Process.cpp` symbols.

## 3. How "No guest process left" is decided (payload 20261121.1)

Reconstructed from `GamescopeReaperProcess` (0xdcec), `IsGuestProcessRunning` (0x1c788), `IsGuestProcess` (0x1c4b8),
`IsGuestImage` (0x1c5bc), `IsUnderWindowsDirectory` (0x1f628), `ResolveBareImage` (0x1f6b4) and `SessionTreeStamp`
(0x1c860):

```
spawn primary child (the wine command); become PR_SET_CHILD_SUBREAPER; SIGCHLD/SIGUSR1 -> write to a wake pipe
guestSeen = false; grace = false
loop:
  reap with waitpid(-1, WNOHANG); primary child reaped -> END; ECHILD -> END
  if IsGuestProcessRunning():           # any pid in /proc (own uid), not only descendants
      guestSeen = true; grace = false;   wait <= 10 s (pipe/poll)        # "10 s heartbeat"
  elif not guestSeen:                    wait 500 ms                      # no time limit before the first guest
  else:
      stamp = SessionTreeStamp(primary)  # FNV-style hash of the sorted pids whose ppid chain reaches the primary child
      if not grace or stamp changed:     grace = true; graceStart = now  # (re)start the 2 s grace
      elif now - graceStart >= 2 s:      log "No guest process left. Ending session."; END
      wait 250 ms
END: KillAllChildren(getpid(), SIGKILL); return 0       # SIGTERM path only for "Parent of gamescopereaper was killed"

IsGuestProcess(pid)  = IsGuestImage(argv[0]) || IsGuestImage(argv[1])      # /proc/<pid>/cmdline
IsGuestImage(image)  = false if image contains "windows\" or "windows/" (any case)
                       false unless basename ends in ".exe" (and is at least 5 chars)
                       false if basename is gn-activate.exe, winhandler.exe, steam.exe,
                             steamwebhelper.exe, steamhost32.exe or eastub.exe   (case-insensitive)
                       true if image has a '/' or '\'
                       bare name: resolve in /proc/<pid>/cwd (exact, then case-insensitive scan);
                                  true if found and not under a windows directory
```

Upstream gamescope (Debian `3.16.24+ds-2`, `src/Apps/gamescopereaper.cpp:131-170`, `src/Utils/Process.cpp:158-171`) has none of this:
- It waits in a blocking `waitpid(-1)` until the **primary child** exits (or there are no children left).
- Then it sends SIGTERM to all children and waits for them.
- It has no guest scan, no grace period, no name list and no wake pipe.

The user's summary "waits for all children" is not quite right: upstream returns as soon as the primary child dies. The
GameNative fork needs the guest scan because its primary child, `wine explorer /desktop=shell`, never exits on its own.

Wine facts this depends on, checked in WineHQ wine-11.0 (GameNative/proton-wine was not checked):
- `dlls/ntdll/unix/process.c` `spawn_process` **double-forks**. The intermediate child `_exit`s, so every Wine-spawned
  process is reparented to the nearest subreaper, the reaper itself.
- The grandchild calls `setsid()` when the process group differs, or the console handle is ALLOC, ALLOC_NO_WINDOW or NULL.
- `argv` is `[preloader, wineloader, <CommandLine>]`. The preloader drops `argv[0]` (`loader/preloader.c:1373-1394`), or
  `preloader_exec` runs `execv(argv[1], argv + 1)` without one (`dlls/ntdll/unix/loader.c:504-535`).
- So `/proc/<pid>/cmdline` is `[wineloader, "C:\…\x.exe", args…]`, which is why the reaper checks `argv[1]`.

Consequences:
- **Reparenting and sessions do not change which processes count**, because the scan is `/proc`-wide.
- They do mean `SessionTreeStamp(primary)` sees almost nothing: Wine children hang off the reaper, not off the primary child.
  So the 2 s grace is in practice not extended by Steam or CEF activity.
- **Thread names** (`comm=CrGpuMain`) do not matter: only `cmdline` is read.

## 4. Which processes count (rule in section 3)

| Process | Typical path (cmdline) | Counted? | Why |
|---|---|---|---|
| wineboot, start, services, winedevice, plugplay, svchost, rpcss, conhost | `C:\windows\system32\…` | no | under `windows\` |
| explorer (the primary child) | `explorer /desktop=shell,…` (bare, no `.exe`) or `C:\windows\explorer.exe` | no | no `.exe`, or under `windows\` |
| winhandler.exe | prefix path | no | excluded by name |
| tabtip.exe | Wine builtin in `C:\windows\system32` | no (path **unverified**) | under `windows\` |
| steam.exe (Normal, 32-bit Valve client) | `C:\Program Files (x86)\Steam\steam.exe` | **no** | excluded by name |
| steamwebhelper.exe (CEF, renamed threads) | `…\Steam\bin\cef\cef.win7x64\steamwebhelper.exe` | **no** | excluded by name. `comm` is not used |
| gldriverquery.exe, gldriverquery64.exe, vulkandriverquery.exe, vulkandriverquery64.exe | `…\Steam\bin\…` (exact dir **unverified**) | **yes** | `.exe` outside `windows\`, not excluded |
| conhost.exe of the probe | `C:\windows\system32\conhost.exe` | no | under `windows\` |
| Headless steam.exe (steamhost), steamhost32.exe | `…\Steam\steam.exe`, `…\steamhost32.exe` | no | excluded by name |
| x86launcher.exe (Headless) | `…\Steam\bin\x86launcher.exe` (**unverified** path) | yes | `.exe` outside `windows\` |
| left4dead2.exe | `…\Steam\steamapps\common\Left 4 Dead 2\left4dead2.exe` | yes | `.exe` outside `windows\` |
| gn-activate.exe | `Z:\data\user\0\…\gamescope\bin\gn-activate.exe` | no | excluded by name |

Check against the timing facts:
- **Normal + Gamescope.** The probes arm the reaper (`guestSeen`). The 32-bit `vulkandriverquery.exe` is the last probe and
  lives about 0.3 s (fires 2.40-2.46 s after it starts, 2.12-2.15 s after it loads the driver). The reaper then waits 2.0 s
  with up to 250 ms of polling slack and fires. That is time-locked to the probe, not to Steam's launch step, and it fits all
  three measured runs. The steamwebhelper line printed after the reaper message fits too: CEF does not count and is SIGKILLed.
- **Normal + X11.** There is no reaper. `left4dead2.exe` appears in the same second as the last pre-launch cloud-sync step.
- **Headless + Gamescope.** No probes run. The first counted process is the game, or its launcher. The 22-minute session ended
  through the app (`Parent of gamescopereaper was killed. Killing children.` is the reaper's SIGTERM handler, sent when the
  app stops gamescope).
- **No "Guest program terminated with status: N" line.** gamescope exits normally after `ShutdownGamescope()`. The app logged
  only non-zero statuses (`XServerScreen.kt:4890-4900`) until the exit-diagnostics PR.

## 5. gn-activate.exe

`bin/gn-activate.exe` (payload, from GameNative/gamenative-drm#69, added in 548c647c on 2026-11-16) sets the Win32 foreground
window and then watches for later windows. Without it, input under `explorer /desktop=shell` has no foreground window to land on.

- **Who starts it:** the app, not gamescope. `armGamescopeWindowHelper` (`XServerScreen.kt:4317-4352`, armed at `:4952`)
  starts it on every guest start, once the guest's wineserver is up and 8 s have passed
  (`bionic.execShellCommand("wine Z:\…\gn-activate.exe --watch")`, `:4346`). It runs with the plain shell environment:
  no gamescope env and never gamescope-wrapped (`BionicProgramLauncherComponent.execShellCommand`).
- **Under the reaper?** No. It is a child of the app process, not of the reaper.
- **Can it end the session?** No. It is excluded from the guest set by name, and it is not in the primary child's subtree, so
  it does not move `SessionTreeStamp`. It has no path to end the session.
- The 01:01 run's `+3.10 s` start is "8 s after wineserver". In the 11:55 and 12:03 runs it started before the exported window.

## 6. History (1.2.x to 1.4.1)

| When | Version | Change | Evidence |
|---|---|---|---|
| 2026-09-12, 2026-10-06 | 1.2.1, 1.3.0 | No Gamescope; every session is X11 | `app/build.gradle.kts` bumps (`e06a8e0d`, `7074d14d`) |
| 2026-10-22 | 1.4.0 | Gamescope display server added (#2220, `f5e3fcae`) as the **default for new containers** (`DEFAULT_DISPLAY_SERVER = gamescope`). The reaper in payload 20261023.3 is upstream-style: no guest scan, no "No guest process left" | reaper binary 20261023.3; `Container.java` at `f5e3fcae` |
| 2026-10-23 | #2230 (`f69f1c34`) | The Gamescope default is limited to **Adreno** (`Container.defaultDisplayServer`); other GPUs default to X11. Existing containers keep their value | commit message |
| between 10-23 and 10-29 | 1.4.0 payload bumps | Guest scan + 2 s grace added (`IsGuestImage`: Windows-dir rule and `.exe` only, **no name exclusions**, `/proc` polled every 250 ms) | reaper 20261029.3 |
| 2026-10-30 | payload 20261030.1 (#2282, `ce378f01`) | "event-driven session reaper, bare-name launcher handoffs": fixes Control (Epic) closing about 2 s after launch, the same failure class | commit message; reaper 20261030.1 |
| 10-31 to 11-10 | payloads to 20261110.2 | Still no name exclusions, so `steam.exe` counted and held a Normal-mode session open | reapers 20261103.7, 20261105.4, 20261110.2 |
| 2026-11-16 | payload 20261116.1 (#2393, `548c647c`), first in **1.4.1-prerelease** (2026-11-18) | **Name exclusions appear**: gn-activate, winhandler, steam, steamwebhelper, steamhost32, eastub. gn-activate is added in the same PR | reaper 20261116.1. Rationale not in this repo's messages (likely GameNative/gamescope#38) |
| 2026-11-20 | `387889a0` (#2479) | gn-activate starts only after the guest's wineserver is up, re-armed per guest start | commit |
| 2026-11-22 | payload 20261121.1 (#2484, `0a2a0ca6`), 1.4.1 (2026-11-25) | Same reaper rule as 20261116.1 | reaper 20261121.1 |

Display-server default: **Gamescope on Adreno** at API 29 or newer. `ContainerUtils.setContainerDefaults` puts
`Container.defaultDisplayServer(isAdreno, sdk)` into `DefaultVersion.DISPLAY_SERVER` at startup. New containers and an unset
global Display Server preference use it; the static `X11` initializer only applies until then. Known/best configs can also
set `displayServer` (`ContainerUtils.kt:716`, `SuggestionConfigKeys.kt:42`). So on the S25+ (Adreno 830) any container created
since 1.4.0 runs on Gamescope unless someone changed it.

So "Normal mode worked in an earlier version" fits two windows: any version before 1.4.0 (X11 only), and 1.4.0 builds with
payloads up to 20261110.2, where `steam.exe` counted as a guest. A container made before 1.4.0 stayed on X11 after the update,
so it would keep working. (These dates come from upstream history fetched after the first draft, which had said the default
was still X11.)

## 7. Hypotheses, ranked

1. **(a) The reaper counts only some processes: confirmed.**
   - For: the rule in section 3, with steam.exe and steamwebhelper.exe explicitly excluded. Steam's probes are counted.
     The 2 s grace matches the time lock in all three runs. A Wine process (steamwebhelper) outlives the decision, and only
     the SIGKILL ends it.
   - Against: none found.
   - Small unknown: whether `IsGuestProcessRunning` actually saw the probes. It must have, or the reaper would never have
     armed, since nothing else counts before the game.
2. **(b) A time limit for the first guest: refuted.** Before the first guest the reaper re-checks every 500 ms forever. The
   only timer is the 2 s grace, which runs after a guest has been seen.
3. **(c) gn-activate: refuted** (section 5).
4. **(d) A recent reaper change: confirmed as the trigger.** The name exclusions in payload 20261116.1 turned Normal-mode Steam
   from a guest into a non-guest. The guest scan itself dates from about 10-29.

Unknowns and the log line that settles each (all from the logging PRs):

| Unknown | Settled by |
|---|---|
| The probes are what armed the reaper | `processes.log`: `guest+` for `vulkandriverquery.exe` and `reaper-view: armed by …` |
| The last counted process before the end | `reaper-view: no guest running (last: vulkandriverquery.exe pid …)`, then `reaper-view: grace expired` about 2 s before gamescope's `No guest process left` in `gamescope.log` |
| The exact `cmdline` layout of Wine processes on this build (`argv[0]`/`argv[1]`) | the `argv0=`/`argv1=` fields of each `start` line in `processes.log` |
| How the session ended | `launch_info.json` `exit_initiator=gamescope_reaper`, and the new `Guest program terminated with status: 0` line |
| Whether Steam flags can skip or shorten the probe-to-game gap | the Extra Steam launch arguments field (PR "Extra Steam launch arguments") |

## 8. What a real fix needs

It has to be made in the reaper, in **GameNative/gamescope**, then the payload rebuilt, `GamescopePayload.VERSION` bumped and
the archive uploaded. Options, smallest first:
- Exclude Steam's helper probes from the guest set: `gldriverquery.exe`, `gldriverquery64.exe`, `vulkandriverquery.exe`,
  `vulkandriverquery64.exe`, and probably `steamerrorreporter*.exe` and `steamservice.exe`. Then a Normal-mode session arms
  only on the game. On game exit the session ends 2 s later, as Headless does.
- Or do not arm on processes under Steam's own `bin\`.
- Or, while a non-steamhost `steam.exe` is alive and no game has been seen, keep waiting.

There is no small, safe app-side fix: the app cannot change the prebuilt rule. Keeping a decoy "guest" alive would be
speculative. The app-side workaround runs Valve-client sessions (Normal, Light, Ultra Light) on X11:
`GamescopeSettings.VALVE_STEAM_CLIENT_USES_X11`, branch `claude/normal-steam-gamescope-workaround`. Turn it off once a fixed
payload ships.
