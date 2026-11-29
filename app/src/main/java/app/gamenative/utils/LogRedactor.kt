package app.gamenative.utils

/**
 * Masks credentials and account identifiers in text that leaves the app through a user-initiated export
 * (launch logs, Steam client logs, logcat). It errs on the side of masking: a log line that loses a value is
 * still useful, a leaked refresh token is not.
 *
 * [secrets] are exact values to mask wherever they occur (the signed-in account's name, tokens, SteamID);
 * blank or very short values are ignored so a one-letter name cannot blank out the log.
 */
class LogRedactor(secrets: Collection<String?> = emptyList()) {

    private val literals: List<Regex> = secrets
        .mapNotNull { it?.trim() }
        .filter { it.length >= MIN_SECRET_LENGTH }
        .distinct()
        .sortedByDescending { it.length }
        // Not inside a longer word: a short account name like "wine" must not blank out "winehandler" on every line.
        .map { Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(it) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE) }

    fun redact(text: String): String {
        var s = text
        for (literal in literals) s = literal.replace(s, MASK)
        s = JWT.replace(s, "<jwt>")
        s = QUOTED_PAIR.replace(s) { m -> "${m.groupValues[1]}${m.groupValues[2]}\"$MASK\"" }
        s = BARE_PAIR.replace(s) { m -> "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}$MASK" }
        s = STEAM_LOGIN.replace(s) { m ->
            val password = if (m.groupValues[4].isNotEmpty()) m.groupValues[4] + MASK else ""
            m.groupValues[1] + m.groupValues[2] + MASK + password
        }
        s = STEAM_ID64.replace(s, "<steamid>")
        s = STEAM3_ID.replace(s, "[U:1:<id>]")
        s = EMAIL.replace(s, "<email>")
        s = IPV4.replace(s) { m -> if (isPrivateIpv4(m.value)) m.value else "<ip>" }
        return s
    }

    companion object {
        const val MASK = "<redacted>"
        private const val MIN_SECRET_LENGTH = 3

        private const val KEYS =
            "password|passwd|pwd|passphrase|token|access_?token|refresh_?token|id_?token|secret|client_?secret|" +
                "auth_?password|auth_?token|auth_?code|exchange_?code|session_?(?:id|key|token)|ticket|cookie|" +
                "credentials?|api_?key|webapi_?token|sentry|epicusername|epicuserid|account_?(?:id|name)|" +
                "user_?name|login|steam_?id(?:64)?|encoded|mtbf|connectcache|refresh"

        /** `"Key" "value"` (VDF) and `"key": "value"` (JSON). */
        private val QUOTED_PAIR = Regex("""("(?:$KEYS)")(\s*:?\s*)"[^"]*"""", RegexOption.IGNORE_CASE)

        /** Steam's `-login <user> [<password>]` (and SteamCMD's `+login`): the values follow as separate arguments. */
        private val STEAM_LOGIN = Regex(
            """(?<!\w)([-+]login)(\s+)("[^"]*"|[^\s"]+)(?:(\s+)(?![-+])("[^"]*"|[^\s"]+))?""",
            RegexOption.IGNORE_CASE,
        )

        /** `key=value`, `key: value`, `-AUTH_PASSWORD=value`, `?token=value`. */
        private val BARE_PAIR = Regex("""(\b(?:$KEYS))(\s*)([=:]\s*"?)[^\s"&,;)\]}]+""", RegexOption.IGNORE_CASE)

        private val JWT = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]*""")
        private val STEAM_ID64 = Regex("""\b7656119\d{10}\b""")
        private val STEAM3_ID = Regex("""\[U:1:\d+]""")
        private val EMAIL = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}\b""")
        private val IPV4 = Regex("""\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)\b""")

        private fun isPrivateIpv4(ip: String): Boolean {
            val p = ip.split('.').map { it.toInt() }
            return p[0] == 127 || p[0] == 10 || p[0] == 0 ||
                (p[0] == 192 && p[1] == 168) ||
                (p[0] == 172 && p[1] in 16..31) ||
                (p[0] == 169 && p[1] == 254)
        }
    }
}
