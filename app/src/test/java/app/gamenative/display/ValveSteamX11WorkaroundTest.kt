package app.gamenative.display

import com.winlator.container.Container
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// robolectric needed -- Container's static init reads Environment.getExternalStoragePublicDirectory (DEFAULT_DRIVES).
@RunWith(RobolectricTestRunner::class)
class ValveSteamX11WorkaroundTest {

    private fun applies(
        steamType: String = Container.STEAM_TYPE_NORMAL,
        launchRealSteam: Boolean = true,
        launchBionicSteam: Boolean = false,
        variant: String = Container.BIONIC,
        displayServer: String = Container.DISPLAY_SERVER_GAMESCOPE,
        enabled: Boolean = true,
    ) = GamescopeSettings.valveSteamClientUsesX11(variant, displayServer, launchRealSteam, launchBionicSteam, steamType, enabled)

    @Test
    fun valveClientTypesOnAGamescopeContainerUseX11() {
        assertTrue(applies(Container.STEAM_TYPE_NORMAL))
        assertTrue(applies(Container.STEAM_TYPE_LIGHT))
        assertTrue(applies(Container.STEAM_TYPE_ULTRALIGHT))
    }

    @Test
    fun headlessClientOffAndBionicSteamKeepGamescope() {
        assertFalse(applies(Container.STEAM_TYPE_HEADLESS))
        assertFalse(applies("HEADLESS"))
        assertFalse(applies(launchRealSteam = false))
        assertFalse(applies(launchRealSteam = false, launchBionicSteam = true))
        assertFalse(applies(launchBionicSteam = true))
    }

    @Test
    fun x11SessionsAreNotTouched() {
        assertFalse(applies(displayServer = Container.DISPLAY_SERVER_X11))
        // glibc containers never run gamescope
        assertFalse(applies(variant = Container.GLIBC))
    }

    @Test
    fun turningTheConstantOffTurnsTheWorkaroundOff() {
        assertFalse(applies(Container.STEAM_TYPE_NORMAL, enabled = false))
    }

    @Test
    fun onlySteamGamesStartedThroughTheValveClient() {
        fun container(id: String, exe: String = "left4dead2.exe") = Container(id).apply {
            setContainerVariant(Container.BIONIC)
            setDisplayServer(Container.DISPLAY_SERVER_GAMESCOPE)
            setLaunchRealSteam(true)
            setSteamType(Container.STEAM_TYPE_NORMAL)
            setExecutablePath(exe)
        }
        assertEquals(GamescopeSettings.VALVE_STEAM_CLIENT_USES_X11, GamescopeSettings.valveSteamClientUsesX11(container("STEAM_550")))
        // another store never starts the Valve client
        assertFalse(GamescopeSettings.valveSteamClientUsesX11(container("GOG_1207658924")))
        // a custom absolute exe is started directly, without steam.exe
        assertFalse(GamescopeSettings.valveSteamClientUsesX11(container("STEAM_550", "C:\\Games\\l4d2\\left4dead2.exe")))
    }
}
