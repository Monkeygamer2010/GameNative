package app.gamenative.utils

import java.util.Locale

/**
 * The app's view of the gamescope session reaper, for `processes.log`. `gamescopereaper` is prebuilt (GameNative/gamescope,
 * shipped in the gamescope payload) and logs only its final "No guest process left", so the app applies the reaper's
 * guest rule to the processes it samples and writes each step as a line. The rule is reconstructed from payloads
 * 20261116.1 to 20261121.1 (docs/investigations/l4d2-normal-gamescope.md). SessionTreeStamp, which can restart the
 * reaper's grace period, is not modelled.
 */
internal class GamescopeReaperView(private val startedAtMs: Long, private val out: (String) -> Unit) {

    /** One process from /proc: `stat` ids and `comm`, and the first two `cmdline` entries (the reaper reads only those). */
    class Proc(val pid: Int, val ppid: Int, val pgid: Int, val sid: Int, val comm: String, val argv0: String, val argv1: String)

    private class Tracked(var proc: Proc, var guestImage: String?, val firstSeenMs: Long)

    private val tracked = LinkedHashMap<Int, Tracked>()
    private var armed = false
    private var graceStartedAtMs = 0L
    private var graceExpired = false
    private var lastGuest: String? = null

    /** [resolveBare] finds a bare image name (no path) in that process's working directory, as the reaper does. */
    fun onSample(nowMs: Long, procs: List<Proc>, resolveBare: (Proc, String) -> String?) {
        val present = HashSet<Int>(procs.size * 2)
        for (p in procs) {
            present.add(p.pid)
            val t = tracked[p.pid]
            if (t == null) {
                val guest = guestImage(p, resolveBare)
                tracked[p.pid] = Tracked(p, guest, nowMs)
                emit(nowMs, "start pid=${p.pid} ppid=${p.ppid} pgid=${p.pgid} sid=${p.sid} comm=${p.comm} ${describe(p, guest)}")
            } else if (t.proc.argv0 != p.argv0 || t.proc.argv1 != p.argv1) {
                t.proc = p
                val was = t.guestImage
                t.guestImage = guestImage(p, resolveBare)
                if (was != null && t.guestImage == null) lastGuest = "${basename(was)} pid ${p.pid} (exec'd away)"
                emit(nowMs, "exec pid=${p.pid} comm=${p.comm} ${describe(p, t.guestImage)}")
            } else {
                t.proc = p
            }
        }
        val gone = tracked.keys.filter { it !in present }
        for (pid in gone) {
            val t = tracked.remove(pid) ?: continue
            emit(nowMs, "exit pid=$pid comm=${t.proc.comm} lived=${seconds(nowMs - t.firstSeenMs)}")
            t.guestImage?.let { lastGuest = "${basename(it)} pid $pid" }
        }

        val guests = tracked.entries.filter { it.value.guestImage != null }
        if (guests.isNotEmpty()) {
            if (!armed) {
                armed = true
                val first = guests.minBy { it.value.firstSeenMs }
                emit(nowMs, "reaper-view: armed by ${basename(first.value.guestImage!!)} (pid ${first.key})")
            } else if (graceStartedAtMs > 0) {
                val newest = guests.maxBy { it.value.firstSeenMs }
                emit(
                    nowMs,
                    "reaper-view: guest running again: ${basename(newest.value.guestImage!!)} (pid ${newest.key}) after " +
                        "${seconds(nowMs - graceStartedAtMs)} without one" + if (graceExpired) " (too late: grace had expired)" else "",
                )
            }
            graceStartedAtMs = 0L
            graceExpired = false
        } else if (armed) {
            if (graceStartedAtMs == 0L) {
                graceStartedAtMs = nowMs
                val last = lastGuest ?: "unknown"
                emit(nowMs, "reaper-view: no guest running (last: $last); the reaper's ${seconds(GRACE_MS)} grace starts")
            } else if (!graceExpired && nowMs - graceStartedAtMs >= GRACE_MS) {
                graceExpired = true
                val without = seconds(nowMs - graceStartedAtMs)
                emit(nowMs, "reaper-view: grace expired: no guest for $without; the reaper ends the session about now")
            }
        }
    }

    /** Processes still running when the session's record is written. */
    fun finish(nowMs: Long) {
        val running = tracked.values.joinToString("") { "\n  pid=${it.proc.pid} comm=${it.proc.comm}" }
        emit(nowMs, "end: ${tracked.size} process(es) still running$running")
    }

    private fun describe(p: Proc, guest: String?): String =
        "guest=${if (guest != null) "yes" else "no"} argv0=${quote(p.argv0)} argv1=${quote(p.argv1)}"

    private fun emit(nowMs: Long, text: String) = out(String.format(Locale.US, "+%.3f %s", (nowMs - startedAtMs) / 1000.0, text))

    companion object {
        /** No guest for this long ends the session (the reaper polls every 250 ms meanwhile). */
        const val GRACE_MS = 2000L

        /** Images the reaper never counts as guests (payload 20261116.1 and later). */
        val EXCLUDED_IMAGES = setOf(
            "gn-activate.exe", "winhandler.exe", "steam.exe", "steamwebhelper.exe", "steamhost32.exe", "eastub.exe",
        )

        private const val MAX_ARG_CHARS = 300

        /** The image ([Proc.argv0] first, then [Proc.argv1]) that makes [p] a guest, or null. */
        fun guestImage(p: Proc, resolveBare: (Proc, String) -> String?): String? =
            listOf(p.argv0, p.argv1).firstOrNull { image -> isGuestImage(image) { resolveBare(p, it) } }

        /**
         * The reaper's `IsGuestImage`: an `.exe` outside any `windows` directory that is not on [EXCLUDED_IMAGES]. A path
         * counts as it is; a bare name only if it is found in the process's working directory ([resolveBare]).
         */
        fun isGuestImage(image: String, resolveBare: (String) -> String?): Boolean {
            if (isUnderWindowsDirectory(image)) return false
            val base = basename(image)
            if (base.length < 5 || !base.endsWith(".exe", ignoreCase = true)) return false
            if (base.lowercase(Locale.ROOT) in EXCLUDED_IMAGES) return false
            if (image.contains('/') || image.contains('\\')) return true
            val resolved = resolveBare(image) ?: return false
            return !isUnderWindowsDirectory(resolved)
        }

        private fun isUnderWindowsDirectory(path: String): Boolean {
            val lower = path.lowercase(Locale.ROOT)
            return lower.contains("windows\\") || lower.contains("windows/")
        }

        fun basename(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')

        private fun quote(arg: String): String = "\"" + arg.take(MAX_ARG_CHARS).replace("\"", "\\\"") + "\""

        private fun seconds(ms: Long): String = String.format(Locale.US, "%.2fs", ms / 1000.0)
    }
}
