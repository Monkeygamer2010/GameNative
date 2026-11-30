package app.gamenative.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactorTest {

    private val redactor = LogRedactor(listOf("player_one", "eyJhbGciOiJFZERTQSJ9.refresh.token", "", "ab"))

    @Test
    fun masksTheAccountsOwnValuesWhereverTheyOccur() {
        val out = redactor.redact("Logged on as Player_One (player_one) with eyJhbGciOiJFZERTQSJ9.refresh.token")
        assertFalse(out.contains("player_one", ignoreCase = true))
        assertFalse(out.contains("refresh.token"))
        assertTrue(out.contains(LogRedactor.MASK))
    }

    @Test
    fun ignoresBlankAndTooShortSecrets() {
        assertEquals("ab cd", redactor.redact("ab cd"))
    }

    @Test
    fun masksKeyValuePairsInCommandLinesQueriesAndVdf() {
        val cmd = redactor.redact("Game.exe -AUTH_LOGIN=unused -AUTH_PASSWORD=0123abcd -AUTH_TYPE=exchangecode -epicuserid=deadbeef")
        assertFalse(cmd.contains("0123abcd"))
        assertFalse(cmd.contains("deadbeef"))
        assertTrue(cmd.contains("-AUTH_TYPE=exchangecode"))

        val url = redactor.redact("GET https://example.invalid/cb?code=xyz&access_token=abc123&state=1")
        assertFalse(url.contains("abc123"))

        val vdf = redactor.redact("\"AccountName\"\t\t\"someone\"\n\"MTBF\"\t\t\"1234\"\n\"Timestamp\"\t\t\"99\"")
        assertFalse(vdf.contains("someone"))
        assertFalse(vdf.contains("1234"))
        assertTrue(vdf.contains("\"Timestamp\"\t\t\"99\""))

        val logLine = redactor.redact("D SteamTokenLogin: Encoded: QUJDREVGRw==")
        assertFalse(logLine.contains("QUJDREVGRw"))
    }

    @Test
    fun masksIdsJwtsEmailsAndPublicAddressesButKeepsLocalOnes() {
        val out = redactor.redact(
            "steam 76561198000000001 [U:1:39734273] eyJabcdefghij.klmnopqrstu.vwx mail a.b@example.com " +
                "cm 162.254.193.6:27017 local 127.0.0.1:57343 lan 192.168.1.20",
        )
        assertFalse(out.contains("76561198000000001"))
        assertFalse(out.contains("39734273"))
        assertFalse(out.contains("klmnopqrstu"))
        assertFalse(out.contains("a.b@example.com"))
        assertFalse(out.contains("162.254.193.6"))
        assertTrue(out.contains("127.0.0.1:57343"))
        assertTrue(out.contains("192.168.1.20"))
    }

    @Test
    fun leavesOrdinaryWineOutputAlone() {
        val line = "0024:err:module:import_dll Library MFPlat.dll (which is needed by L\"C:\\\\game\\\\BlackOps3.exe\") not found"
        assertEquals(line, redactor.redact(line))
        assertEquals("GetAuthSessionTicket failed, tokens=3", redactor.redact("GetAuthSessionTicket failed, tokens=3"))
    }

    @Test
    fun namesSignalsTheWayAndroidReportsThem() {
        assertEquals("SIGSEGV", LaunchDiagnostics.signalName(139))
        assertEquals("SIGABRT", LaunchDiagnostics.signalName(134))
        assertEquals("SIGKILL", LaunchDiagnostics.signalName(137))
        assertNull(LaunchDiagnostics.signalName(0))
        assertNull(LaunchDiagnostics.signalName(1))
        assertNull(LaunchDiagnostics.signalName(null))
    }

    @Test
    fun anAccountNameIsNotMaskedInsideLongerWords() {
        val short = LogRedactor(listOf("wine"))
        assertEquals(
            "<redacted> started winehandler.exe in /home/<redacted>/x",
            short.redact("wine started winehandler.exe in /home/wine/x"),
        )
    }

    @Test
    fun steamLoginArgumentsAreMasked() {
        val plain = LogRedactor()
        assertEquals(
            "steam.exe -login <redacted> <redacted> -applaunch 550",
            plain.redact("steam.exe -login someuser hunter2 -applaunch 550"),
        )
        assertEquals("-login <redacted> -console", plain.redact("-login someuser -console"))
        assertEquals("auto-login enabled", plain.redact("auto-login enabled"))
    }
}
