# Capturing logs on the phone

How to get a useful log bundle out of the **GameNative Fork** test build (`app.gamenative.fork`) when a game fails to
start or crashes. Everything stays on the phone until you share the file yourself; nothing is uploaded. Labels below
are the app's English UI text.

## 1. Before the run: turn on more logging (optional but recommended)

**Whole app, Wine output to a file**

1. On the Library screen, tap the **Menu** button (three lines, top right) and then **Settings**.
2. Scroll to the **Debug** section.
3. Tap **Select Wine Debug Channels** and tick the channels you want. For a crash at start, `seh`, `loaddll`,
   `process` and `module` are a good set. Add `mfplat` for Media Foundation problems.
4. Turn on **Enable Wine Debug Logs**. Wine output now goes to a log file instead of the app log, so the app log
   keeps the launch steps.
5. Only if the game runs through Box64: turn on **Enable Box86/64 Logs**.

**One game only (overrides the app-wide setting)**

1. Open the game's page and tap the **Options** (gear) button.
2. Under **Quick Actions** tap **Edit container**, then open the **Environment** tab.
3. Tap the add button (circle with a plus), and set **Name** `WINEDEBUG`. A good **Value** for crashes is
   `warn+seh,+loaddll,+process,+timestamp,+pid,+tid`. Tap **Ok**.
4. Optionally add `DXVK_LOG_LEVEL` = `info` the same way.
5. Tap **Save**.

A variable set here wins over the app-wide **Debug** switches. Remove it afterwards: verbose Wine logging slows games down.

**Seeing the launch steps:** Settings, then **Interface**, then turn on **Detailed launch progress**. The loading screen then shows each
step, with timings and a real progress bar.

## 2. Reproduce the failure

1. Close the game if it is running. Then tap **Play** (or **Options**, then **Open container**) and let it fail.
2. When you are back on the game's page, **export straight away** (step 3). Each new launch replaces the previous
   launch record, and the app log only covers the app's current run, so export before you relaunch or force-close the app.

## 3. Export and share

1. On the game's page tap **Options** (gear).
2. Under **Help & Info** tap **Export launch logs**.
3. Android's share sheet opens with `<Game>_launch_logs_<date>-<time>.zip`. Choose where it goes: save it to Files or
   Drive, or send it straight to a chat.

**Export last run metrics** (same section) shares only the run summary (`last_run.json`). The launch log zip already
contains it.

## 4. What is in the zip

| File | What it holds |
|---|---|
| `README.txt` | When and from which build it was exported, and which files were present or missing. |
| `launch_info.json` | The last launch: guest command lines (pre-install steps first, the game last), working dirs, **exit status and signal** of the top Wine process, **who ended it** (`exit_initiator`: `app` with its `stop_reason` when you or the app quit it; `gamescope_reaper` when Gamescope's reaper ended it, either 2 s after the game quit or, for the Normal Steam bug, before the game started (`processes.log` tells which); `guest_exited` when the game or Wine ended by itself; `unknown`. The `Guest program terminated` line in logcat can be written before the reaper's line is read, so `launch_info.json` is the reference), how long after the start it exited, every Wine process seen (first/last seen, peak memory) and the **first one that went away**, Steam mode, Wine version, display server (`display_server` as set, `session_display` as used), the gamescope command line and payload, the game's environment variables (`guest_env`, credentials masked), last Wine and Steam error lines. |
| `gamescope.log` | Gamescope sessions only: everything gamescope, its session reaper, Xwayland, the DRM/Vulkan shims and `gn-activate` printed, each line with its time since launch (`+12.345`). The reaper's `No guest process left. Ending session.` is here. |
| `processes.log` | Every process of the session as the app saw it: start (pid, parent, process group, session, name, first two command-line entries), command-line changes and exit. `guest=yes` marks what the Gamescope reaper counts as a game, and `reaper-view:` lines say when it would arm, start its 2 s grace and end the session. Sampled every 250 ms for 3 minutes after the game starts, then every 2 s. |
| `logcat_session.txt` | The app's own log from the start of the session (just before the game is launched), plus the 500 lines before it, up to 2 MB. Covers the launch even when the game ran for a long time. |
| `guest_output_tail.txt` | The last ~256 KB of everything Wine, FEX/Box64, Gamescope and the game wrote to stdout/stderr during the launch. |
| `container_config.json` | The container settings used for that launch. |
| `last_run.json` | The run report: exit reason, session length, FPS, memory/thermal data, crash fingerprint, plus `local_crash_fingerprint` (built from the exit status and error lines when no crash pattern matched; local only), container config, device. |
| `wine/wine_debug.log.tail.txt` | Last 2 MB of the Wine debug log, if **Enable Wine Debug Logs** was on. The file is shared by all games, so check its time. |
| `wine/debug_run_log.tail.txt` | The newest **Get AI help** debug-run log for this game, if one exists. |
| `wine/wrapper_diag.txt` | Output of a **Diagnostic Run**, if one exists. |
| `bionic_steam/sb_host.log.tail.txt`, `sb_host_ready.txt` | Log and last status of the bionic Steam host (**Enable Experimental Bionic Steam**). |
| `steam/logs/*.tail.txt` | Valve Steam client logs from the container (`Steam/logs/`: bootstrap, connection, `cef_log.txt`, `webhelper.txt`, `stderr.txt` and others), each cut to its last 1 MB. |
| `steam/**/debug.log.tail.txt` | Chromium `debug.log` files the Steam web helper left in the Steam folder. |
| `steam/steamhost_status.txt`, `steamhost_ceg_result.txt` | The headless Steam host's last stage (`logon`, `launching`, `failed ...`). |
| `steam/dumps_list.txt` | Names, sizes and times of Steam crash dumps. The dumps themselves are **not** included: they contain raw memory. |
| `logcat.txt` | The app's own log (last 4000 lines at export time). Wine output appears under the tag `System.out` unless **Enable Wine Debug Logs** or **Enable Box86/64 Logs** was on (then it is only in the Wine log). |

Masked everywhere: tokens and passwords (key/value pairs, VDF entries, JWTs), the signed-in account name, persona name,
SteamID and account ID, e-mail addresses and public IP addresses. Masking is pattern-based, so skim a file before
posting it publicly.

## 5. Fallback: adb (computer needed)

The fork build is debuggable, so `run-as` can read its private files. Replace `STEAM_550` with the game's container
(`STEAM_<appid>`, `GOG_<id>`, ...). Use `exec-out` for binary-safe output.

```sh
PKG=app.gamenative.fork
adb logcat --pid="$(adb shell pidof $PKG)" > logcat.txt
adb exec-out run-as $PKG cat cache/sb_host.log > sb_host.log
adb exec-out run-as $PKG ls -R files/imagefs/home/xuser-STEAM_550/.gamenative/last_launch
adb exec-out run-as $PKG sh -c 'cd "files/imagefs/home/xuser-STEAM_550/.wine/drive_c/Program Files (x86)/Steam" && tar cf - logs dumps 2>/dev/null' > steam_logs.tar
adb pull /sdcard/Android/data/$PKG/files/wine_logs/   # may be refused on newer Android; then:
adb exec-out run-as $PKG cat /sdcard/Android/data/$PKG/files/wine_logs/wine_debug.log > wine_debug.log
```

`steam_logs.tar` from adb is **not** redacted and contains the dumps.

## Known limits of the fork build

- **Gamescope** display server: the downloaded Gamescope payload has the official app's path compiled in, so it may fail
  to start in the fork. If a launch dies at once with Gamescope, try **Edit container**, then **Graphics**, then **Display Server**:
  **X11**, and note it in the report. (Unverified.)
- **glibc** containers probably do not start in the fork (bundled box64 has the official app's path as its loader).
- Server features (known configs, Optimize, **Get AI help**, support chat, compatibility data) may be refused for fork builds.
