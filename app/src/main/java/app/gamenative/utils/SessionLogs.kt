package app.gamenative.utils

import android.system.Os
import com.winlator.core.ProcessHelper
import java.io.File
import java.io.Writer
import java.util.Locale
import java.util.concurrent.TimeUnit
import timber.log.Timber

/**
 * Logs a session writes while it runs, into the container's `.gamenative/last_launch/` (see [LaunchLogBundle]), so they
 * survive the app being killed and cover the launch phase:
 * - `gamescope.log`: gamescope, its session reaper, Xwayland, the DRM and Vulkan shims and gn-activate, timed from launch;
 * - `processes.log`: every process of the session as the app sampled /proc, with [GamescopeReaperView]'s lines;
 * - `logcat_session.txt`: the app's own logcat from launch (plus a short backlog), up to [LOGCAT_CAP_BYTES].
 * The files stay in the app's private storage; only the user's own export reads them, through [LogRedactor].
 */
object SessionLogs {

    const val GAMESCOPE_LOG = "gamescope.log"
    const val PROCESSES_LOG = "processes.log"
    const val LOGCAT_SESSION = "logcat_session.txt"

    /** Fast sampling right after a guest starts, where the gamescope reaper's 250 ms polls and 2 s grace matter. */
    const val FAST_SAMPLE_INTERVAL_MS = 250L
    const val FAST_WINDOW_MS = 3 * 60 * 1000L

    private const val GAMESCOPE_CAP_BYTES = 2L * 1024 * 1024
    private const val PROCESSES_CAP_BYTES = 1L * 1024 * 1024
    const val LOGCAT_CAP_BYTES = 2L * 1024 * 1024
    private const val LOGCAT_BACKLOG_LINES = 500

    private class CappedLog(private val writer: Writer, private val cap: Long) {
        private var written = 0L
        private var full = false

        /** [keep] lines are written even past the cap: the few that say how a session ended. */
        fun line(text: String, keep: Boolean = false) {
            if (full && !keep) return
            written += text.length + 1
            if (!full && written > cap) {
                full = true
                writer.write("--- cut: this log stops at ${cap / 1024} KB; only the session-end lines follow ---\n")
                if (!keep) return
            }
            writer.write(text)
            writer.write("\n")
        }

        fun flush() = runCatching { writer.flush() }

        fun close() = runCatching { writer.close() }
    }

    private val lock = Any()
    private var startedAtMs = 0L
    private var gamescopeLog: CappedLog? = null
    private var gamescopeFile: File? = null
    private var processesLog: CappedLog? = null
    private var reaperView: GamescopeReaperView? = null
    private var logcat: Process? = null
    private var logcatFile: File? = null
    private var logcatCut = false

    /**
     * A session starts: replaces the previous session's files in [dir]. [display] is the session's display server
     * ("gamescope" or "x11"). [captureLogcat] is off for "Get AI help" runs, which record the whole logcat themselves.
     * [echoGuestOutput] false stops guest output being copied into logcat while it goes to a log file of its own.
     */
    fun begin(dir: File?, display: String, captureLogcat: Boolean, echoGuestOutput: Boolean) {
        end()
        ProcessHelper.setEchoOutputToLogcat(echoGuestOutput)
        writeErrorLogged = false
        synchronized(lock) {
            startedAtMs = System.currentTimeMillis()
            if (dir == null) return
            try {
                dir.mkdirs()
                // last_launch holds one session: an earlier session's record must not sit next to this one's live logs.
                dir.listFiles()?.forEach { it.delete() }
                gamescopeFile = File(dir, GAMESCOPE_LOG)
                processesLog = CappedLog(File(dir, PROCESSES_LOG).bufferedWriter(), PROCESSES_CAP_BYTES).also {
                    it.line("# Processes of this session (own uid) as the app sampled /proc: every $FAST_SAMPLE_INTERVAL_MS ms for")
                    it.line("# ${FAST_WINDOW_MS / 60_000} min after each guest start, then every 2 s. Times are seconds since launch.")
                    it.line("# display=$display. guest=yes: the gamescope reaper's guest rule (payload 20261116.1+) counts the process.")
                    it.line("# reaper-view lines say what the reaper decides from that rule; the reaper itself is prebuilt and logs")
                    it.line("# to gamescope.log.")
                    if (display != "gamescope") it.line("# X11 session: no reaper runs, so reaper-view lines say what it would do.")
                    it.flush()
                }
                reaperView = GamescopeReaperView(startedAtMs) { line -> processesLog?.line(line) }
                if (captureLogcat) startLogcat(File(dir, LOGCAT_SESSION))
            } catch (t: Throwable) {
                Timber.w(t, "SessionLogs: could not start the session logs")
            }
        }
    }

    /** gamescope and its helpers' lines; Wine's own output stays in the guest output tail and wine_debug.log. */
    internal fun isGamescopeLine(line: String): Boolean =
        GAMESCOPE_LINE_PREFIXES.any { line.startsWith(it) } ||
            GAMESCOPE_LINE_MARKERS.any { line.contains(it) } ||
            line.contains("xwayland", ignoreCase = true)

    private val GAMESCOPE_LINE_PREFIXES = listOf("[gamescope", "[gndrm", "gn-", "(EE)", "(WW)", "(II)", "_XSERVTrans")
    private val GAMESCOPE_LINE_MARKERS = listOf("gn-vkshim:", "xkbcomp", "XKEYBOARD")

    /**
     * Fed every guest output line (stdout and stderr threads). It never throws: the caller is the loop that drains the
     * guest's pipe, and an exception there would stop reading the guest's output.
     */
    fun onGuestOutputLine(line: String) {
        if (!isGamescopeLine(line)) return
        try {
            synchronized(lock) {
                val file = gamescopeFile ?: return
                val log = gamescopeLog ?: CappedLog(file.bufferedWriter(), GAMESCOPE_CAP_BYTES).also { gamescopeLog = it }
                val keep = line.startsWith("[gamescopereaper") || line.contains("Primary child shut down")
                log.line(String.format(Locale.US, "+%.3f %s", (System.currentTimeMillis() - startedAtMs) / 1000.0, line), keep)
                log.flush()
            }
        } catch (t: Throwable) {
            writeFailed(t)
        }
    }

    /** One write error per session goes to the log; the session logs just stop growing. */
    private fun writeFailed(t: Throwable) {
        if (!writeErrorLogged) {
            writeErrorLogged = true
            Timber.w(t, "SessionLogs: could not write a session log")
        }
    }

    @Volatile private var writeErrorLogged = false

    /** One /proc sample for processes.log; called from [LaunchDiagnostics]' sampler thread. Never throws. */
    fun sampleProcesses(nowMs: Long) {
        try {
            if (synchronized(lock) { reaperView } == null) return
            val procs = scanProcesses()
            synchronized(lock) {
                reaperView?.onSample(nowMs, procs, ::resolveBare)
                processesLog?.flush()
            }
        } catch (t: Throwable) {
            writeFailed(t)
        }
    }

    /** The session ended: closes the files and puts logcat echoing back. */
    fun end() {
        synchronized(lock) {
            runCatching { reaperView?.finish(System.currentTimeMillis()) }.onFailure(::writeFailed)
            reaperView = null
            processesLog?.close()
            processesLog = null
            gamescopeLog?.close()
            gamescopeLog = null
            gamescopeFile = null
            stopLogcat()
            if (logcatCut) {
                val note = "--- session logcat stopped at ${LOGCAT_CAP_BYTES / 1024} KB; logcat.txt has the end ---\n"
                runCatching { logcatFile?.appendText(note) }
            }
            logcatFile = null
            logcatCut = false
        }
        ProcessHelper.setEchoOutputToLogcat(true)
    }

    private fun startLogcat(file: File) {
        try {
            val process = ProcessBuilder(
                "logcat", "-v", "threadtime", "--pid=${android.os.Process.myPid()}", "-T", LOGCAT_BACKLOG_LINES.toString(),
            ).redirectOutput(file).redirectErrorStream(true).start()
            logcat = process
            logcatFile = file
            watchLogcatSize(process, file)
        } catch (t: Throwable) {
            Timber.w(t, "SessionLogs: could not start the session logcat")
            logcat = null
        }
    }

    /**
     * Stops the capture at [LOGCAT_CAP_BYTES]. Its own thread, so the cap holds even when no guest ever starts (a launch
     * that fails during setup never reaches the process sampler or [end]).
     */
    private fun watchLogcatSize(process: Process, file: File) {
        Thread({
            try {
                while (!process.waitFor(LOGCAT_CHECK_MS, TimeUnit.MILLISECONDS)) {
                    if (file.length() > LOGCAT_CAP_BYTES) {
                        synchronized(lock) {
                            if (logcat === process) {
                                stopLogcat()
                                logcatCut = true
                            }
                        }
                        process.destroy()
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) {
            }
        }, "session-logcat-cap").apply {
            isDaemon = true
            start()
        }
    }

    private const val LOGCAT_CHECK_MS = 2000L

    private fun stopLogcat() {
        logcat?.let { runCatching { it.destroy() } }
        logcat = null
    }

    private fun scanProcesses(): List<GamescopeReaperView.Proc> {
        val names = File("/proc").list() ?: return emptyList()
        val myPid = android.os.Process.myPid()
        val myUid = android.os.Process.myUid()
        val procs = ArrayList<GamescopeReaperView.Proc>()
        for (name in names) {
            if (name.isEmpty() || !name[0].isDigit()) continue
            val pid = name.toIntOrNull() ?: continue
            if (pid == myPid) continue
            try {
                if (Os.stat("/proc/$pid").st_uid != myUid) continue
                val stat = File("/proc/$pid/stat").readText()
                val open = stat.indexOf('(')
                val close = stat.lastIndexOf(')')
                if (open < 0 || close < open) continue
                // after "(comm) ": state ppid pgrp session ...
                val fields = stat.substring(close + 2).split(' ')
                val argv = cmdline(pid)
                procs.add(
                    GamescopeReaperView.Proc(
                        pid, fields[1].toInt(), fields[2].toInt(), fields[3].toInt(), stat.substring(open + 1, close),
                        argv.getOrElse(0) { "" }, argv.getOrElse(1) { "" },
                    ),
                )
            } catch (_: Exception) {
                // the process went away while /proc was read
            }
        }
        return procs
    }

    private fun cmdline(pid: Int): List<String> {
        val bytes = File("/proc/$pid/cmdline").readBytes()
        val args = ArrayList<String>(2)
        var start = 0
        for (i in bytes.indices) {
            if (bytes[i] == 0.toByte()) {
                args.add(String(bytes, start, i - start))
                if (args.size == 2) return args
                start = i + 1
            }
        }
        if (start < bytes.size) args.add(String(bytes, start, bytes.size - start))
        return args
    }

    /** A bare image name in the process's working directory, exact first and then ignoring case, as the reaper looks it up. */
    private fun resolveBare(p: GamescopeReaperView.Proc, image: String): String? = runCatching {
        val dir = File(Os.readlink("/proc/${p.pid}/cwd"))
        File(dir, image).takeIf { it.isFile }?.path
            ?: dir.list()?.firstOrNull { it.equals(image, ignoreCase = true) }?.let { File(dir, it).path }
    }.getOrNull()
}
