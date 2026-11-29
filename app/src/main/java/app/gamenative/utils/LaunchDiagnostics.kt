package app.gamenative.utils

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * What the current launch did, for the local launch-log export: the guest command lines, how the top guest process
 * ended, and when each Wine process was last seen. Kept in memory only; [LaunchLogBundle] writes it to the container at
 * exit. Nothing here goes to analytics.
 */
object LaunchDiagnostics {

    private const val SAMPLE_INTERVAL_MS = 2000L
    private const val MAX_COMMANDS = 12
    private const val MAX_PROCESSES = 200

    /** Processes Wine keeps around for every prefix; they say little about why a session ended. */
    private val INFRASTRUCTURE = setOf(
        "wineserver", "services", "winedevice", "explorer", "winhandler", "svchost", "plugplay", "rpcss",
        "tabtip", "start", "conhost", "wine", "wine64", "wine64-preloader", "wine-preloader",
    )

    private class Command(val command: String, val workingDir: String?, val startedAtMs: Long)

    private class Seen(val pid: Int, val name: String, val firstSeenMs: Long, var lastSeenMs: Long, var maxRssBytes: Long)

    private val lock = Any()
    private var launchStartedAtMs = 0L
    private val commands = ArrayList<Command>()
    private var exitStatus: Int? = null
    private var exitedAtMs = 0L
    private val seen = LinkedHashMap<Int, Seen>()
    private var lastSampleMs = 0L

    @Volatile private var sampler: Thread? = null

    private var steamExtraArgs: String? = null

    /** The container's extra Valve client arguments, when the game command was built with them. */
    fun recordSteamExtraArgs(args: String) {
        synchronized(lock) { steamExtraArgs = args }
    }

    /** A new launch: forget the previous one. */
    fun beginLaunch() {
        stopProcessSampler()
        synchronized(lock) {
            launchStartedAtMs = System.currentTimeMillis()
            commands.clear()
            steamExtraArgs = null
            exitStatus = null
            exitedAtMs = 0L
            seen.clear()
            lastSampleMs = 0L
        }
    }

    /** Called by the guest launchers right before they exec [command]; pre-install steps come before the game. */
    @JvmStatic
    fun recordGuestStart(command: String, workingDir: File?) {
        synchronized(lock) {
            if (commands.size >= MAX_COMMANDS) commands.removeAt(0)
            commands.add(Command(command, workingDir?.path, System.currentTimeMillis()))
            exitStatus = null
            exitedAtMs = 0L
        }
        startProcessSampler()
    }

    /** Called by the guest launchers when the process they exec'd has exited. */
    @JvmStatic
    fun recordGuestExit(status: Int) {
        synchronized(lock) {
            exitStatus = status
            exitedAtMs = System.currentTimeMillis()
        }
    }

    private fun startProcessSampler() {
        if (sampler?.isAlive == true) return
        sampler = Thread({
            try {
                while (!Thread.currentThread().isInterrupted) {
                    sampleOnce()
                    Thread.sleep(SAMPLE_INTERVAL_MS)
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                Timber.w(t, "LaunchDiagnostics: process sampler stopped")
            }
        }, "launch-diagnostics").apply {
            isDaemon = true
            start()
        }
    }

    fun stopProcessSampler() {
        sampler?.interrupt()
        sampler = null
    }

    private fun sampleOnce() {
        val now = System.currentTimeMillis()
        val processes = runCatching { WineProcessSnapshotHelper.readFromProc() }.getOrDefault(emptyList())
        synchronized(lock) {
            for (p in processes) {
                val entry = seen[p.pid]
                if (entry == null || entry.name != p.name) {
                    // the cap only stops new pids; a pid that now runs another image is replaced in place
                    if (entry == null && seen.size >= MAX_PROCESSES) continue
                    seen[p.pid] = Seen(p.pid, p.name, now, now, p.memoryUsage)
                } else {
                    entry.lastSeenMs = now
                    if (p.memoryUsage > entry.maxRssBytes) entry.maxRssBytes = p.memoryUsage
                }
            }
            lastSampleMs = now
        }
    }

    /** The exit status as a signal name, when it reads like one (Android reports a signal death as 128 + signal). */
    fun signalName(status: Int?): String? {
        if (status == null || status <= 128 || status > 128 + 64) return null
        return when (status - 128) {
            1 -> "SIGHUP"
            2 -> "SIGINT"
            3 -> "SIGQUIT"
            4 -> "SIGILL"
            5 -> "SIGTRAP"
            6 -> "SIGABRT"
            7 -> "SIGBUS"
            8 -> "SIGFPE"
            9 -> "SIGKILL"
            11 -> "SIGSEGV"
            13 -> "SIGPIPE"
            15 -> "SIGTERM"
            else -> "signal ${status - 128}"
        }
    }

    private fun isInfrastructure(name: String): Boolean =
        name.lowercase().removeSuffix(".exe") in INFRASTRUCTURE

    /** Non-infrastructure processes in the order they were last seen, so the first entry went away first. */
    private fun exitOrder(): List<Seen> =
        seen.values.filter { !isInfrastructure(it.name) && it.lastSeenMs < lastSampleMs }.sortedBy { it.lastSeenMs }

    /** Name of the first non-infrastructure process that went away before the session ended, if the sampler saw one. */
    fun firstExitedProcess(): String? = synchronized(lock) { exitOrder().firstOrNull()?.name }

    /** Everything recorded for the current launch, with command lines passed through [redactor]. */
    fun snapshot(redactor: LogRedactor): JSONObject = synchronized(lock) {
        val status = exitStatus
        JSONObject().apply {
            put("launch_started_at_ms", launchStartedAtMs)
            put(
                "guest_commands",
                JSONArray().apply {
                    commands.forEach { c ->
                        put(
                            JSONObject()
                                .put("command", redactor.redact(c.command))
                                .put("working_dir", c.workingDir?.let(redactor::redact) ?: JSONObject.NULL)
                                .put("started_after_ms", c.startedAtMs - launchStartedAtMs),
                        )
                    }
                },
            )
            put("steam_extra_args", steamExtraArgs?.let(redactor::redact) ?: JSONObject.NULL)
            put("exit_status", status ?: JSONObject.NULL)
            put("exit_signal", signalName(status) ?: JSONObject.NULL)
            put("exited_after_ms", if (exitedAtMs > 0) exitedAtMs - launchStartedAtMs else JSONObject.NULL)
            put("first_exited_process", exitOrder().firstOrNull()?.name ?: JSONObject.NULL)
            put(
                "processes",
                JSONArray().apply {
                    seen.values.sortedBy { it.lastSeenMs }.forEach { p ->
                        put(
                            JSONObject()
                                .put("name", redactor.redact(p.name))
                                .put("pid", p.pid)
                                .put("first_seen_after_ms", p.firstSeenMs - launchStartedAtMs)
                                .put("last_seen_after_ms", p.lastSeenMs - launchStartedAtMs)
                                .put("still_running_at_last_sample", p.lastSeenMs >= lastSampleMs)
                                .put("max_rss_mb", p.maxRssBytes / (1024 * 1024)),
                        )
                    }
                },
            )
            put("process_sample_interval_ms", SAMPLE_INTERVAL_MS)
        }
    }
}
