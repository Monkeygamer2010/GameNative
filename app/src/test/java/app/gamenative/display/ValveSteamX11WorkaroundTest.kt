package app.gamenative.display

import com.winlator.container.Container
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
    ) = GamescopeSettings.valveSteamClientUsesX11(variant, displayServer, launchRealSteam, launchBionicSteam, steamType)

    @Test
    fun valveClientTypesOnAGamescopeContainerUseX11() {
        assertTrue(GamescopeSettings.VALVE_STEAM_CLIENT_USES_X11)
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
}
