package app.gamenative.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class LaunchDiagnosticsInitiatorTest {

    @Test
    fun appStopBeforeTheGuestWentAwayIsTheApp() {
        // quit from the menu: exit() records the stop, then the killed guest reports 137
        assertEquals(LaunchDiagnostics.INITIATOR_APP, LaunchDiagnostics.initiator(1_000, 1_200, 0))
        // the app asked and the guest is not gone yet
        assertEquals(LaunchDiagnostics.INITIATOR_APP, LaunchDiagnostics.initiator(1_000, 0, 0))
    }

    @Test
    fun theReaperEndingTheSessionWinsOverTheGuestsOwnExit() {
        // gamescope logs "No guest process left", then exits 0 and the app's exit() follows as guest_terminated
        assertEquals(LaunchDiagnostics.INITIATOR_REAPER, LaunchDiagnostics.initiator(0, 2_000, 1_990))
    }

    @Test
    fun aGuestThatEndedOnItsOwnIsTheGuest() {
        assertEquals(LaunchDiagnostics.INITIATOR_GUEST, LaunchDiagnostics.initiator(0, 2_000, 0))
        // a stop asked for after the guest had already gone does not make it the app's
        assertEquals(LaunchDiagnostics.INITIATOR_GUEST, LaunchDiagnostics.initiator(2_500, 2_000, 0))
    }

    @Test
    fun nothingRecordedIsUnknown() {
        assertEquals(LaunchDiagnostics.INITIATOR_UNKNOWN, LaunchDiagnostics.initiator(0, 0, 0))
    }

    @Test
    fun theExitWatchFindingTheGameGoneIsTheGuestNotTheApp() {
        // the game quit by itself; the exit watch calls exit("processes_exited") and the app then kills Wine (137)
        LaunchDiagnostics.beginLaunch()
        LaunchDiagnostics.recordExitRequested("processes_exited")
        LaunchDiagnostics.recordGuestExit(137)
        assertEquals(LaunchDiagnostics.INITIATOR_GUEST, LaunchDiagnostics.exitInitiator())
        // a quit from the menu is still the app's
        LaunchDiagnostics.beginLaunch()
        LaunchDiagnostics.recordExitRequested("quick_menu")
        LaunchDiagnostics.recordGuestExit(137)
        assertEquals(LaunchDiagnostics.INITIATOR_APP, LaunchDiagnostics.exitInitiator())
    }
}
