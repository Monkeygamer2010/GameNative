package app.gamenative.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GamescopeReaperViewTest {

    private val noBare: (String) -> String? = { null }

    @Test
    fun windowsDirectoryImagesAreNotGuests() {
        assertFalse(GamescopeReaperView.isGuestImage("C:\\windows\\system32\\services.exe", noBare))
        assertFalse(GamescopeReaperView.isGuestImage("C:\\Windows\\System32\\conhost.exe", noBare))
        assertFalse(GamescopeReaperView.isGuestImage("/data/x/.wine/drive_c/windows/system32/start.exe", noBare))
    }

    @Test
    fun onlyExeImagesCount() {
        assertFalse(GamescopeReaperView.isGuestImage("/data/x/proton/bin/wine", noBare))
        assertFalse(GamescopeReaperView.isGuestImage("explorer", noBare))
        assertFalse(GamescopeReaperView.isGuestImage(".exe", noBare))
        assertTrue(GamescopeReaperView.isGuestImage("C:\\Games\\x.exe", noBare))
    }

    @Test
    fun steamClientAndHelpersAreExcludedByName() {
        for (image in listOf(
            "C:\\Program Files (x86)\\Steam\\steam.exe",
            "C:\\Program Files (x86)\\Steam\\bin\\cef\\cef.win7x64\\steamwebhelper.exe",
            "C:\\Program Files (x86)\\Steam\\STEAM.EXE",
            "Z:\\data\\user\\0\\app.gamenative\\files\\gamescope\\bin\\gn-activate.exe",
            "C:\\x\\winhandler.exe",
            "C:\\x\\steamhost32.exe",
            "C:\\x\\EAStub.exe",
        )) {
            assertFalse(image, GamescopeReaperView.isGuestImage(image, noBare))
        }
    }

    @Test
    fun steamGpuProbesAndGamesAreGuests() {
        assertTrue(GamescopeReaperView.isGuestImage("C:\\Program Files (x86)\\Steam\\bin\\vulkandriverquery.exe", noBare))
        assertTrue(GamescopeReaperView.isGuestImage("C:\\Program Files (x86)\\Steam\\gldriverquery64.exe", noBare))
        assertTrue(
            GamescopeReaperView.isGuestImage("C:\\Program Files (x86)\\Steam\\steamapps\\common\\Left 4 Dead 2\\left4dead2.exe", noBare),
        )
    }

    @Test
    fun bareNamesCountOnlyWhenFoundOutsideWindows() {
        assertFalse(GamescopeReaperView.isGuestImage("game.exe", noBare))
        assertTrue(GamescopeReaperView.isGuestImage("game.exe") { "/data/x/drive_c/Games/game.exe" })
        assertFalse(GamescopeReaperView.isGuestImage("notepad.exe") { "/data/x/drive_c/windows/notepad.exe" })
        // excluded names are never looked up
        assertFalse(GamescopeReaperView.isGuestImage("steam.exe") { "/data/x/drive_c/Steam/steam.exe" })
    }

    @Test
    fun guestImageChecksArgv0ThenArgv1() {
        val wineloader = GamescopeReaperView.Proc(10, 1, 10, 10, "wine", "/data/x/proton/bin/wine", "C:\\Games\\x.exe")
        assertEquals("C:\\Games\\x.exe", GamescopeReaperView.guestImage(wineloader) { _, _ -> null })
        val steam = GamescopeReaperView.Proc(11, 1, 11, 11, "steam.exe", "C:\\Steam\\steam.exe", "-silent")
        assertNull(GamescopeReaperView.guestImage(steam) { _, _ -> null })
    }

    @Test
    fun normalSteamSessionEndsTwoSecondsAfterTheLastProbe() {
        val lines = ArrayList<String>()
        val view = GamescopeReaperView(0) { lines.add(it) }
        val bare: (GamescopeReaperView.Proc, String) -> String? = { _, _ -> null }
        val explorer = GamescopeReaperView.Proc(100, 99, 100, 100, "explorer.exe", "/w/wine", "C:\\windows\\explorer.exe")
        val steam = GamescopeReaperView.Proc(101, 99, 101, 101, "steam.exe", "/w/wine", "C:\\Program Files (x86)\\Steam\\steam.exe")
        val probe = GamescopeReaperView.Proc(
            102, 99, 102, 102, "vulkandriverque", "/w/wine", "C:\\Program Files (x86)\\Steam\\bin\\vulkandriverquery.exe",
        )
        val game = GamescopeReaperView.Proc(103, 99, 103, 103, "left4dead2.exe", "/w/wine", "C:\\L4D2\\left4dead2.exe")

        view.onSample(0, listOf(explorer, steam), bare)
        assertTrue(lines.none { it.contains("reaper-view") })
        view.onSample(250, listOf(explorer, steam, probe), bare)
        assertTrue(lines.last(), lines.last().contains("reaper-view: armed by vulkandriverquery.exe (pid 102)"))
        view.onSample(500, listOf(explorer, steam), bare)
        assertTrue(lines.any { it.contains("exit pid=102") })
        assertTrue(lines.last(), lines.last().contains("no guest running (last: vulkandriverquery.exe pid 102)"))
        view.onSample(2_250, listOf(explorer, steam), bare)
        assertTrue(lines.none { it.contains("grace expired") })
        view.onSample(2_500, listOf(explorer, steam), bare)
        assertTrue(lines.last(), lines.last().startsWith("+2.500 reaper-view: grace expired"))
        view.onSample(3_000, listOf(explorer, steam, game), bare)
        assertTrue(lines.last(), lines.last().contains("guest running again: left4dead2.exe (pid 103)"))
        assertTrue(lines.last(), lines.last().contains("too late"))
        assertTrue(lines.any { it.startsWith("+0.000 start pid=101 ppid=99 pgid=101 sid=101 comm=steam.exe guest=no") })
    }

    @Test
    fun argvChangesAreLoggedAsExec() {
        val lines = ArrayList<String>()
        val view = GamescopeReaperView(1_000) { lines.add(it) }
        val bare: (GamescopeReaperView.Proc, String) -> String? = { _, _ -> null }
        view.onSample(1_000, listOf(GamescopeReaperView.Proc(5, 1, 5, 5, "wine", "/w/wine-preloader", "/w/wine")), bare)
        view.onSample(1_250, listOf(GamescopeReaperView.Proc(5, 1, 5, 5, "x.exe", "/w/wine", "C:\\x.exe")), bare)
        assertTrue(lines.toString(), lines.any { it.startsWith("+0.250 exec pid=5 comm=x.exe guest=yes") })
        // the exec line comes first, then the reaper arms on the new image
        assertTrue(lines.last(), lines.last().contains("armed by x.exe (pid 5)"))
    }

    @Test
    fun gamescopeLinesAreTheDisplayStacksOwn() {
        assertTrue(SessionLogs.isGamescopeLine("[gamescope] [Info]  launch: Primary child shut down!"))
        assertTrue(SessionLogs.isGamescopeLine("[gamescopereaper] [Info]  reaper: No guest process left. Ending session."))
        assertTrue(SessionLogs.isGamescopeLine("[gndrm-shim] render-node handshake (NODE_KIND) accepted"))
        assertTrue(SessionLogs.isGamescopeLine("gn-activate: joined desktop 'shell'"))
        assertTrue(SessionLogs.isGamescopeLine("(EE) failed to create the XKB keymap"))
        assertFalse(SessionLogs.isGamescopeLine("0024:fixme:ntdll:NtQuerySystemInformation info_class 0x99"))
        assertFalse(SessionLogs.isGamescopeLine("err:module:import_dll Library MFPlat.DLL not found"))
    }

    @Test
    fun gamescopeCommandIsTheWrapperPart() {
        val cmd = "/data/user/0/app.gamenative.fork/files/gamescope/bin/gamescope --backend drm --expose-wayland -W 2340 -H 1080 -- " +
            "/w/wine explorer /desktop=shell,1280x720 winhandler.exe steam.exe"
        assertEquals(
            "/data/user/0/app.gamenative.fork/files/gamescope/bin/gamescope --backend drm --expose-wayland -W 2340 -H 1080",
            LaunchDiagnostics.gamescopeCommand(cmd),
        )
        assertNull(LaunchDiagnostics.gamescopeCommand("/w/wine explorer /desktop=shell,1280x720 winhandler.exe x.exe"))
        assertNull(LaunchDiagnostics.gamescopeCommand(null))
    }
}
