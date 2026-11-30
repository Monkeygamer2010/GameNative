package app.gamenative.utils

import android.content.Context
import app.gamenative.BuildConfig
import app.gamenative.CrashHandler
import app.gamenative.PrefManager
import com.winlator.container.Container
import com.winlator.xenvironment.ImageFs
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * The local launch-log bundle: what a launch did and every log it left behind, collected into one zip that the
 * player shares from the game's Options menu. [recordSession] runs at the end of each session and keeps the
 * session's own data in the container (`.gamenative/last_launch/`); [export] gathers that plus the Steam client,
 * bionic Steam host, Wine and app logs. Everything text is passed through [LogRedactor]. Nothing is uploaded.
 */
object LaunchLogBundle {

    private const val LAST_LAUNCH_DIR = ".gamenative/last_launch"
    private const val LAUNCH_INFO = "launch_info.json"
    private const val GUEST_TAIL = "guest_output_tail.txt"
    private const val CONTAINER_CONFIG = "container_config.json"

    private const val TAIL_BYTES_PER_LOG = 1L * 1024 * 1024
    private const val TAIL_BYTES_BIG_LOG = 2L * 1024 * 1024
    private const val MAX_STEAM_FILES = 40
    private const val MAX_ERROR_LINES = 20
    private const val SAMPLE_LINES = 5

    private val ERROR_LINE = Regex(
        """err:|\berror\b|\bfatal\b|unhandled|exception|\bfailed\b|failure|\babort|assert|segfault|SIGSEGV|SIGABRT|SIGILL|""" +
            """SIGBUS|\bcrash|cannot |can't |unable to|not found|\bkilled\b""",
        RegexOption.IGNORE_CASE,
    )

    /** Masks the signed-in account's identifiers and tokens wherever they occur, on top of the pattern rules. */
    fun redactor(): LogRedactor = LogRedactor(
        listOf(
            PrefManager.username,
            PrefManager.refreshToken,
            PrefManager.accessToken,
            PrefManager.steamUserName,
            PrefManager.steamUserSteamId64.takeIf { it != 0L }?.toString(),
            PrefManager.steamUserAccountId.takeIf { it > 99_999 }?.toString(),
        ),
    )

    /** One session's record and live logs ([SessionLogs]); replaced when the next session starts. */
    fun lastLaunchDir(containerRoot: File) = File(containerRoot, LAST_LAUNCH_DIR)

    private fun steamDir(containerRoot: File) = File(containerRoot, ".wine/drive_c/Program Files (x86)/Steam")

    private fun steamMode(container: Container): String = when {
        container.isLaunchBionicSteam -> "bionic"
        container.isLaunchHeadlessSteam -> "headless"
        container.isLaunchRealSteam -> container.steamType
        else -> "none"
    }

    /**
     * Saves this session's launch record into the container and returns the properties that only the local run file
     * gets (never the analytics event): the launch record and, when the run's crash fingerprint found no known
     * pattern, a `local_crash_fingerprint` built from the exit status, the first process that went away and the last
     * error lines. It is a key of its own: `crash_fingerprint` stays as the analytics event has it, because Optimize
     * reads that one from the run file into the outcome reports it sends.
     */
    fun recordSession(container: Container, appId: String, reason: String, exitProperties: Map<String, Any>): Map<String, Any> = try {
        LaunchDiagnostics.stopProcessSampler()
        SessionLogs.end()
        val redactor = redactor()
        val tailLines = GuestOutputTail.snapshot().lines().filter { it.isNotBlank() }
        val errorLines = tailLines.filter { ERROR_LINE.containsMatchIn(it) }.takeLast(MAX_ERROR_LINES)
            .map { redactor.redact(it).take(CrashFingerprint.MAX_LINE_CHARS) }
        val steamErrors = steamErrorLines(steamDir(container.rootDir), redactor)
        val info = LaunchDiagnostics.snapshot(redactor).apply {
            put("app_id", appId)
            put("exit_reason", reason)
            put("recorded_at_ms", System.currentTimeMillis())
            put("app_version", BuildConfig.VERSION_NAME)
            put("steam_mode", steamMode(container))
            put("container_variant", container.containerVariant)
            put("wine_version", container.wineVersion)
            put("display_server", container.displayServer)
            put("last_guest_error_lines", JSONArray(errorLines))
            put("last_steam_error_lines", JSONArray(steamErrors))
        }
        val dir = lastLaunchDir(container.rootDir).also { it.mkdirs() }
        File(dir, LAUNCH_INFO).writeText(info.toString(2))
        File(dir, GUEST_TAIL).writeText(redactor.redact(tailLines.joinToString("\n")))
        File(dir, CONTAINER_CONFIG).writeText(redactor.redact(JSONObject(container.containerJson).toString(2)))

        val local = linkedMapOf<String, Any>(
            "launch_diagnostics" to linkedMapOf(
                "exit_status" to (info.opt("exit_status").takeIf { it != JSONObject.NULL } ?: "unknown"),
                "exit_signal" to (info.opt("exit_signal").takeIf { it != JSONObject.NULL } ?: ""),
                "exit_initiator" to info.optString("exit_initiator"),
                "stop_reason" to (info.opt("stop_reason").takeIf { it != JSONObject.NULL } ?: ""),
                "first_exited_process" to (info.opt("first_exited_process").takeIf { it != JSONObject.NULL } ?: ""),
                "steam_mode" to steamMode(container),
                "last_guest_error_lines" to errorLines.takeLast(SAMPLE_LINES),
                "last_steam_error_lines" to steamErrors.takeLast(SAMPLE_LINES),
            ),
        )
        localFingerprint(exitProperties, info, errorLines, steamErrors, tailLines, redactor)?.let { local["local_crash_fingerprint"] = it }
        local
    } catch (t: Throwable) {
        Timber.w(t, "LaunchLogBundle: record session failed")
        emptyMap()
    }

    /** A fingerprint for an exit no crash pattern matched ("none"), from what the session itself recorded. */
    private fun localFingerprint(
        exitProperties: Map<String, Any>,
        info: JSONObject,
        errorLines: List<String>,
        steamErrors: List<String>,
        tailLines: List<String>,
        redactor: LogRedactor,
    ): Map<String, Any>? {
        @Suppress("UNCHECKED_CAST")
        val original = exitProperties["crash_fingerprint"] as? Map<String, Any> ?: return null
        if (original["component"] != "none") return null
        val status = info.opt("exit_status").takeIf { it != JSONObject.NULL }
        val signal = info.optString("exit_signal").takeIf { it.isNotEmpty() && info.opt("exit_signal") != JSONObject.NULL }
        val sample = (errorLines.ifEmpty { tailLines.map(redactor::redact) }.takeLast(SAMPLE_LINES) + steamErrors.takeLast(2))
            .map { CrashFingerprint.normalizeLine(it).take(200) }
        return LinkedHashMap(original).apply {
            put("kind", "exit")
            put("code", signal ?: status?.let { "status_$it" } ?: original["code"].toString())
            put("module", info.optString("first_exited_process").takeIf { info.opt("first_exited_process") != JSONObject.NULL }.orEmpty())
            put("sample", sample)
            put("source", "local_exit_record")
        }
    }

    /** The last error-looking lines of the Steam client's own logs written during this launch, newest last. */
    private fun steamErrorLines(steamDir: File, redactor: LogRedactor): List<String> {
        val logs = File(steamDir, "logs").listFiles { f -> f.isFile && f.length() > 0 }?.toList().orEmpty() +
            listOfNotNull(File(steamDir, "steamhost_status").takeIf { it.isFile })
        val since = System.currentTimeMillis() - 6 * 60 * 60 * 1000L
        return logs.filter { it.lastModified() >= since }
            .sortedBy { it.lastModified() }
            .flatMap { f ->
                readTail(f, 256 * 1024).lines().filter { ERROR_LINE.containsMatchIn(it) }.takeLast(3)
                    .map { "${f.name}: ${redactor.redact(it.trim()).take(300)}" }
            }
            .takeLast(MAX_ERROR_LINES)
    }

    fun hasAnything(context: Context, appId: String): Boolean = runCatching {
        File(containerRoot(context, appId), LAST_LAUNCH_DIR).isDirectory || SessionReport.hasRun(context, appId)
    }.getOrDefault(false)

    private fun containerRoot(context: Context, appId: String): File =
        File(ImageFs.find(context).rootDir, "home/${ImageFs.USER}-$appId")

    /** Builds the zip in the cache dir (shareable through the app's FileProvider) and returns it, or null on failure. */
    fun export(context: Context, appId: String, gameName: String): File? = try {
        val redactor = redactor()
        val root = containerRoot(context, appId)
        val outDir = File(context.cacheDir, "launch_logs").also { it.mkdirs() }
        outDir.listFiles()?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = gameName.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').ifEmpty { "game" }
        val zip = File(outDir, "${name}_launch_logs_$stamp.zip")
        val included = ArrayList<String>()
        val missing = ArrayList<String>()

        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            fun addText(entry: String, text: String?) {
                if (text.isNullOrBlank()) {
                    missing.add(entry)
                    return
                }
                out.putNextEntry(ZipEntry(entry))
                out.write(redactor.redact(text).toByteArray())
                out.closeEntry()
                included.add(entry)
            }
            fun addFileTail(entry: String, file: File, bytes: Long = TAIL_BYTES_PER_LOG) =
                addText(entry, file.takeIf { it.isFile }?.let { readTail(it, bytes) })

            val lastLaunch = lastLaunchDir(root)
            addFileTail("launch_info.json", File(lastLaunch, LAUNCH_INFO))
            addFileTail("guest_output_tail.txt", File(lastLaunch, GUEST_TAIL), TAIL_BYTES_BIG_LOG)
            addFileTail(SessionLogs.GAMESCOPE_LOG, File(lastLaunch, SessionLogs.GAMESCOPE_LOG), TAIL_BYTES_BIG_LOG)
            addFileTail(SessionLogs.PROCESSES_LOG, File(lastLaunch, SessionLogs.PROCESSES_LOG))
            addFileTail(SessionLogs.LOGCAT_SESSION, File(lastLaunch, SessionLogs.LOGCAT_SESSION), SessionLogs.LOGCAT_CAP_BYTES + 64 * 1024)
            addText(
                "container_config.json",
                File(lastLaunch, CONTAINER_CONFIG).takeIf { it.isFile }?.readText()
                    ?: File(root, ".container").takeIf { it.isFile }?.readText()?.let(::prettyJson),
            )
            addText("last_run.json", SessionReport.exportLastRun(context, appId, gameName)?.readText())

            val externalFiles = context.getExternalFilesDir(null)
            addFileTail("wine/wine_debug.log.tail.txt", File(externalFiles, "wine_logs/wine_debug.log"), TAIL_BYTES_BIG_LOG)
            addText("wine/debug_run_log.tail.txt", newestDebugRunLog(context, appId))
            addFileTail("wine/wrapper_diag.txt", DiagnosticsLog.file(context, appId))

            addFileTail("bionic_steam/sb_host.log.tail.txt", File(context.cacheDir, "sb_host.log"), TAIL_BYTES_BIG_LOG)
            addFileTail("bionic_steam/sb_host_ready.txt", File(context.cacheDir, "sb_host_ready"))

            val steam = steamDir(root)
            addFileTail("steam/steamhost_status.txt", File(steam, "steamhost_status"))
            addFileTail("steam/steamhost_ceg_result.txt", File(steam, "steamhost_ceg_result"))
            steamLogFiles(steam).forEach { f ->
                addFileTail("steam/" + f.relativeTo(steam).path.replace('\\', '/') + ".tail.txt", f)
            }
            addText("steam/dumps_list.txt", listDumps(steam))

            addText("logcat.txt", CrashHandler.getAppLogs(4000))

            val readme = buildString {
                appendLine("GameNative launch logs for $gameName ($appId), exported ${Date()}")
                appendLine("App ${BuildConfig.APPLICATION_ID} ${BuildConfig.VERSION_NAME}")
                appendLine()
                appendLine("Tokens, passwords, account names, SteamIDs, e-mail and public IP addresses are masked.")
                appendLine("Crash dumps (Steam/dumps) are listed in steam/dumps_list.txt but not included: they hold raw memory.")
                appendLine("Log files are cut to their last 1-2 MB. logcat_session.txt is the app's logcat from game start, up to 2 MB;")
                appendLine("logcat.txt is the last 4000 lines at export time.")
                appendLine()
                appendLine("Included:")
                included.forEach { appendLine("  $it") }
                appendLine("Not present:")
                missing.forEach { appendLine("  $it") }
            }
            out.putNextEntry(ZipEntry("README.txt"))
            out.write(readme.toByteArray())
            out.closeEntry()
        }
        zip
    } catch (t: Throwable) {
        Timber.w(t, "LaunchLogBundle: export failed")
        null
    }

    /** Steam client text logs: files under logs/, .log files in the Steam root, and Chromium debug.log files the web helper leaves. */
    private fun steamLogFiles(steam: File): List<File> {
        if (!steam.isDirectory) return emptyList()
        val logsDir = File(steam, "logs")
        val fromLogs = logsDir.walkTopDown().maxDepth(2).filter { it.isFile && it.length() > 0 && !it.name.endsWith(".dmp") }.toList()
        val rootLogs = steam.listFiles { f -> f.isFile && f.name.endsWith(".log") }?.toList().orEmpty()
        val debugLogs = steam.walkTopDown().maxDepth(6)
            .onEnter { it.name != "steamapps" && it.name != "logs" }
            .filter { it.isFile && it.name.equals("debug.log", ignoreCase = true) }
            .toList()
        return (fromLogs + rootLogs + debugLogs).distinct().sortedByDescending { it.lastModified() }.take(MAX_STEAM_FILES)
    }

    private fun listDumps(steam: File): String? {
        val dumps = File(steam, "dumps").listFiles()?.filter { it.isFile }.orEmpty() +
            steam.listFiles { f -> f.isFile && f.name.endsWith(".dmp") }.orEmpty()
        if (dumps.isEmpty()) return null
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return dumps.sortedByDescending { it.lastModified() }.joinToString("\n") {
            "${fmt.format(Date(it.lastModified()))}  ${it.length()} bytes  ${it.relativeTo(steam).path}"
        }
    }

    /** The newest "Get AI help" debug-run log for this game, decompressed and cut to its tail. */
    private fun newestDebugRunLog(context: Context, appId: String): String? {
        val report = DebugReportUtils.newestReport(context, appId) ?: return null
        val gz = DebugReportUtils.logFile(report).takeIf { it.isFile } ?: return null
        return GZIPInputStream(gz.inputStream()).bufferedReader().use { it.readText() }.takeLast(TAIL_BYTES_BIG_LOG.toInt())
    }

    private fun prettyJson(text: String): String = runCatching { JSONObject(text).toString(2) }.getOrDefault(text)

    /** The last [maxBytes] of [file] as text, starting at a line boundary when it was cut. */
    fun readTail(file: File, maxBytes: Long): String = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            val start = (length - maxBytes).coerceAtLeast(0)
            raf.seek(start)
            val buf = ByteArray((length - start).toInt())
            raf.readFully(buf)
            val text = String(buf)
            if (start > 0) "[cut: last $maxBytes of $length bytes]\n" + text.substringAfter('\n') else text
        }
    }.getOrDefault("")
}
