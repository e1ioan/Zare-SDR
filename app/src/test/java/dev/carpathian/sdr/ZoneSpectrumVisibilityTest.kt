package dev.carpathian.sdr

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.carpathian.sdr.channels.RadioChannelControls
import dev.carpathian.sdr.channels.ZoneSpectrumVisibility
import dev.carpathian.sdr.core.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ZoneSpectrumVisibilityTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val catalog =
        ChannelCatalog(
            channels =
                listOf(
                    Channel("a", "A", 144000000, DemodMode.NFM, 12500),
                    Channel("b", "B", 145000000, DemodMode.NFM, 12500, favorite = true),
                    Channel("c", "C", 146000000, DemodMode.NFM, 12500),
                ),
            zones = listOf(ChannelZone("x", "Local", 0), ChannelZone("y", "Travel", 1)),
            links = listOf(ZoneLink("x", "a", 0), ZoneLink("x", "b", 1), ZoneLink("y", "b", 0)),
            ready = true,
        )

    private fun prefs() =
        RuntimeEnvironment.getApplication().getSharedPreferences("zone-spectrum-test", 0).also {
            it.edit().clear().commit()
        }

    @Test
    fun defaultsSharedMembershipUnassignedAndPersistence() {
        val prefs = prefs()
        val store = ZoneSpectrumVisibility(prefs)
        fun ids() = ZoneSpectrumVisibility.channels(catalog, store.hidden).map { it.id }
        assertEquals(listOf("a", "b", "c"), ids())
        store.setVisible("x", false)
        assertEquals(listOf("b", "c"), ids())
        store.setVisible("y", false)
        assertEquals(listOf("c"), ids())
        assertEquals(setOf("x", "y"), ZoneSpectrumVisibility(prefs).hidden)
        assertEquals(listOf("a", "b"), catalog.visible("x").map { it.id })
        assertEquals(listOf("b"), catalog.visible("favorites").map { it.id })
        store.setVisible("x", true)
        assertEquals(listOf("a", "b", "c"), ids())
        val added = catalog.copy(zones = catalog.zones + ChannelZone("new", "New", 2))
        assertEquals(catalog.channels, ZoneSpectrumVisibility.channels(added, store.hidden))
    }

    @Test
    fun checkingInRadioMenuKeepsSelectionAndMenuOpen() {
        val store = ZoneSpectrumVisibility(prefs())
        var chosen by mutableStateOf<String?>(null)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent {
                MaterialTheme {
                    RadioChannelControls(
                        catalog,
                        chosen,
                        if (chosen == "x") "Local" else "All",
                        "Unsaved",
                        true,
                        onZone = { chosen = it },
                        onStep = {},
                        hiddenSpectrumZones = store.hidden,
                        onSpectrumZoneVisibility = store::setVisible,
                    )
                }
            }
            compose.onNodeWithText("All ▾").performClick()
            val local =
                compose.onNodeWithContentDescription(
                    "Show Local on spectrum",
                    useUnmergedTree = true,
                )
            val travel =
                compose.onNodeWithContentDescription(
                    "Show Travel on spectrum",
                    useUnmergedTree = true,
                )
            local.assertIsOn().performTouchInput { click() }.assertIsOff()
            travel.assertIsOn()
            compose.runOnIdle { assertNull(chosen) }
            compose.onNodeWithText("Local", useUnmergedTree = true).performTouchInput { click() }
            compose.runOnIdle { assertEquals("x", chosen) }
            compose.onNodeWithText("Local ▾").performClick()
            local.assertIsOff().performTouchInput { click() }.assertIsOn()
            compose.runOnIdle { assertEquals("x", chosen) }
        } finally {
            activity.pause().stop().destroy()
        }
    }
}
