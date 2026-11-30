package app.gamenative.utils

import app.gamenative.display.GamescopePayload
import com.winlator.core.envvars.EnvVarRedaction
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
    private var guestEnv: Array<String>? = null
    private var exitStatus: Int? = null
    private var exitedAtMs = 0L
    private val seen = LinkedHashMap<Int, Seen>()
    private var lastSampleMs = 0L
    private var stopRequestedAtMs = 0L
    private var stopReason: String? = null
    private var gameGoneAtMs = 0L
    private var reaperEndedAtMs = 0L
    private var reaperParentKilledAtMs = 0L
    private var gamescopePrimaryExitAtMs = 0L

    /** The gamescope reaper's own lines that say who ended a session (payload builds of GameNative/gamescope). */
    private const val REAPER_NO_GUEST = "No guest process left"
    private const val REAPER_PARENT_KILLED = "Parent of gamescopereaper was killed"
    private const val GAMESCOPE_PRIMARY_EXIT = "Primary child shut down"

    const val INITIATOR_APP = "app"
    const val INITIATOR_REAPER = "gamescope_reaper"
    const val INITIATOR_GUEST = "guest_exited"
    const val INITIATOR_UNKNOWN = "unknown"

    @Volatile private var sampler: Thread? = null

    /** A new launch: forget the previous one. */
    fun beginLaunch() {
        stopProcessSampler()
        synchronized(lock) {
            launchStartedAtMs = System.currentTimeMillis()
            commands.clear()
            guestEnv = null
            exitStatus = null
            exitedAtMs = 0L
            seen.clear()
            lastSampleMs = 0L
            stopRequestedAtMs = 0L
            gameGoneAtMs = 0L
            stopReason = null
            reaperEndedAtMs = 0L
            reaperParentKilledAtMs = 0L
            gamescopePrimaryExitAtMs = 0L
        }
    }

    /**
     * exit() was called with [reason], before it stops the guest. Most reasons are the app's own decision to stop; the
     * [GUEST_ENDED_REASONS] only report that the game had already gone (the guest process exited, or the exit watch found
     * nothing but Wine's own processes left), so they count as the guest ending the session.
     */
    @JvmStatic
    fun recordExitRequested(reason: String) {
        if (reason in GUEST_ENDED_REASONS) {
            synchronized(lock) { if (gameGoneAtMs == 0L) gameGoneAtMs = System.currentTimeMillis() }
        } else {
            recordStopRequested(reason)
        }
    }

    private val GUEST_ENDED_REASONS = setOf("guest_terminated", "processes_exited")

    /** The app decided to end the session ([reason] is exit()'s reason); recorded before it stops the guest. */
    @JvmStatic
    fun recordStopRequested(reason: String) {
        synchronized(lock) {
            if (stopRequestedAtMs == 0L) {
                stopRequestedAtMs = System.currentTimeMillis()
                stopReason = reason
            }
        }
    }

    /** Fed every guest output line; picks out the gamescope and reaper lines that say how a session ended. */
    @JvmStatic
    fun onGuestOutputLine(line: String) {
        if (!line.startsWith("[gamescope")) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            when {
                reaperEndedAtMs == 0L && line.contains(REAPER_NO_GUEST) -> reaperEndedAtMs = now
                reaperParentKilledAtMs == 0L && line.contains(REAPER_PARENT_KILLED) -> reaperParentKilledAtMs = now
                gamescopePrimaryExitAtMs == 0L && line.contains(GAMESCOPE_PRIMARY_EXIT) -> gamescopePrimaryExitAtMs = now
            }
        }
    }

    /**
     * Who ended the session: the app (it asked to stop before the guest went away), the gamescope reaper (it logged that
     * no guest was left), or the guest itself. Times are wall-clock ms, 0 when the event did not happen. The reaper also
     * ends a Gamescope session in the normal way, 2 s after the game quits; `processes.log` (`reaper-view: … last:`)
     * tells that apart from a session it ended before the game started.
     */
    internal fun initiator(stopRequestedAtMs: Long, guestExitedAtMs: Long, reaperEndedAtMs: Long): String = when {
        stopRequestedAtMs > 0 && (guestExitedAtMs == 0L || stopRequestedAtMs <= guestExitedAtMs) -> INITIATOR_APP
        reaperEndedAtMs > 0 -> INITIATOR_REAPER
        guestExitedAtMs > 0 -> INITIATOR_GUEST
        else -> INITIATOR_UNKNOWN
    }

    /** [initiator] for the current launch. */
    fun exitInitiator(): String = synchronized(lock) { initiator(stopRequestedAtMs, guestEndedAtMs(), reaperEndedAtMs) }

    /** The first sign the guest had ended: its process exiting, or exit() being told the game had gone. */
    private fun guestEndedAtMs(): Long = listOf(exitedAtMs, gameGoneAtMs).filter { it > 0 }.minOrNull() ?: 0L

    /**
     * Called by the guest launchers right before they exec [command] with [env]; pre-install steps come before the game.
     * Only the latest command's environment is kept.
     */
    @JvmStatic
    @JvmOverloads
    fun recordGuestStart(command: String, workingDir: File?, env: Array<String>? = null) {
        synchronized(lock) {
            if (commands.size >= MAX_COMMANDS) commands.removeAt(0)
            commands.add(Command(command, workingDir?.path, System.currentTimeMillis()))
            if (env != null) guestEnv = env.copyOf()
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
                var lastSampleAtMs = 0L
                while (!Thread.currentThread().isInterrupted) {
                    val now = System.currentTimeMillis()
                    SessionLogs.sampleProcesses(now)
                    if (now - lastSampleAtMs >= SAMPLE_INTERVAL_MS) {
                        sampleOnce()
                        lastSampleAtMs = now
                    }
                    val sinceGuestStart = now - synchronized(lock) { commands.lastOrNull()?.startedAtMs ?: 0L }
                    val fast = sinceGuestStart < SessionLogs.FAST_WINDOW_MS
                    Thread.sleep(if (fast) SessionLogs.FAST_SAMPLE_INTERVAL_MS else SAMPLE_INTERVAL_MS)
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

    private fun afterLaunch(atMs: Long): Any = if (atMs > 0) atMs - launchStartedAtMs else JSONObject.NULL

    /** The gamescope part of a gamescope-wrapped guest command (everything before its " -- "), or null. */
    internal fun gamescopeCommand(command: String?): String? =
        command?.takeIf { it.contains(GAMESCOPE_BINARY) }?.substringBefore(" -- ")

    private const val GAMESCOPE_BINARY = "/gamescope/bin/gamescope "

    /** The guest environment with credential variables masked and every value passed through [redactor]. */
    private fun envJson(env: Array<String>?, redactor: LogRedactor): Any {
        if (env == null) return JSONObject.NULL
        return JSONObject().apply {
            env.forEach { entry ->
                val eq = entry.indexOf('=')
                if (eq <= 0) return@forEach
                val name = entry.substring(0, eq)
                put(name, if (EnvVarRedaction.isRedacted(name)) LogRedactor.MASK else redactor.redact(entry.substring(eq + 1)))
            }
        }
    }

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
            val gamescope = gamescopeCommand(commands.lastOrNull()?.command)
            val sessionDisplay = when {
                commands.isEmpty() -> JSONObject.NULL
                gamescope != null -> "gamescope"
                else -> "x11"
            }
            put("session_display", sessionDisplay)
            put("gamescope_command", gamescope?.let(redactor::redact) ?: JSONObject.NULL)
            put("gamescope_payload", if (gamescope != null) GamescopePayload.VERSION else JSONObject.NULL)
            put("guest_env", envJson(guestEnv, redactor))
            put("exit_status", status ?: JSONObject.NULL)
            put("exit_signal", signalName(status) ?: JSONObject.NULL)
            put("exited_after_ms", if (exitedAtMs > 0) exitedAtMs - launchStartedAtMs else JSONObject.NULL)
            put("exit_initiator", initiator(stopRequestedAtMs, guestEndedAtMs(), reaperEndedAtMs))
            put("game_gone_after_ms", afterLaunch(gameGoneAtMs))
            put("stop_reason", stopReason ?: JSONObject.NULL)
            put("stop_requested_after_ms", afterLaunch(stopRequestedAtMs))
            put("reaper_ended_session_after_ms", afterLaunch(reaperEndedAtMs))
            put("reaper_parent_killed_after_ms", afterLaunch(reaperParentKilledAtMs))
            put("gamescope_primary_child_exit_after_ms", afterLaunch(gamescopePrimaryExitAtMs))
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
