package com.winlator.container

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// robolectric needed -- Container's static init reads Environment.getExternalStoragePublicDirectory (DEFAULT_DRIVES).
@RunWith(RobolectricTestRunner::class)
class ContainerSteamExtraArgsTest {

    @Test
    fun noExtraArgsByDefault() {
        assertEquals("", Container("test-id").steamExtraArgs)
        assertEquals("", ContainerData().steamExtraArgs)
    }

    @Test
    fun extraArgsAreStoredAsAnExtraAndTrimmed() {
        val container = Container("test-id")
        container.putExtra(Container.EXTRA_STEAM_EXTRA_ARGS, "  -console -dev ")
        assertEquals("-console -dev", container.steamExtraArgs)
        assertEquals("  -console -dev ", JSONObject(container.extraData.toString()).getString(Container.EXTRA_STEAM_EXTRA_ARGS))
    }

    @Test
    fun clearingTheFieldRemovesTheExtra() {
        val container = Container("test-id")
        container.putExtra(Container.EXTRA_STEAM_EXTRA_ARGS, "-console")
        // ContainerUtils stores an empty field as null, which removes the key
        container.putExtra(Container.EXTRA_STEAM_EXTRA_ARGS, null)
        assertFalse(container.extraData.has(Container.EXTRA_STEAM_EXTRA_ARGS))
        assertEquals("", container.steamExtraArgs)
    }
}
