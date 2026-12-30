package com.redbolt.screenshot.overlay

import android.provider.Settings
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.redbolt.screenshot.MainActivity
import com.redbolt.screenshot.drop.DropSettings
import com.redbolt.screenshot.handler.ScreenshotPreferences
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real Compose touch injection, synchronized with layout and recomposition. */
@RunWith(AndroidJUnit4::class)
class SettingsDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun settingsTabsToggleAndReorderWithTouch() {
        assertTrue("Overlay permission must be granted by CI", Settings.canDrawOverlays(context))
        val preferences = ScreenshotPreferences(context)
        preferences.isMonitorEnabled = false
        preferences.floatingPromptEnabled = true
        preferences.floatingStackEnabled = true
        preferences.alwaysShowStack = true
        DropSettings(context).reset()
        try {
            ActivityScenario.launch(MainActivity::class.java).use {
                compose.onNodeWithText("About").performTouchInput { click() }
                val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
                compose.onNodeWithText("Version " + version).assertIsDisplayed()
                compose.onNodeWithText("Diagnostics").performTouchInput { click() }
                compose.onNodeWithText("Start diagnostic capture").assertIsDisplayed()
                compose.onNodeWithText("Widget").performTouchInput { click() }

                val toggle = compose.onNodeWithContentDescription("FLOATING PROMPT")
                toggle.assertIsOn().performTouchInput { click() }
                toggle.assertIsOff()
                compose.runOnIdle {
                    assertFalse("Switching off must persist the app setting", preferences.floatingPromptEnabled)
                    assertTrue("Switching off must not revoke Android permission", Settings.canDrawOverlays(context))
                }
                toggle.performTouchInput { click() }
                toggle.assertIsOn()
                compose.runOnIdle {
                    assertTrue("Switching back on must persist without system settings", preferences.floatingPromptEnabled)
                    assertTrue(Settings.canDrawOverlays(context))
                }

                compose.onNodeWithText("Insertion").performTouchInput { click() }
                compose.onNodeWithText("Insertion priority").assertIsDisplayed()
                val nativeGrip = "Reorder NATIVE IMAGE DRAG, priority 1"
                val smartGrip = "Reorder SMART DROP, priority 2"
                // Position the lazy list via its scroll semantics, then use an actual
                // finger gesture on the grip. No accessibility reorder action.
                compose.onNode(hasScrollAction()).performScrollToIndex(1)
                val first = compose.onNodeWithContentDescription(nativeGrip).assertIsDisplayed()
                val second = compose.onNodeWithContentDescription(smartGrip).assertIsDisplayed()
                val firstBounds = first.fetchSemanticsNode().boundsInRoot
                val secondBounds = second.fetchSemanticsNode().boundsInRoot
                val delta = firstBounds.center.y - secondBounds.center.y - firstBounds.height * .25f
                second.performTouchInput {
                    swipe(start = center, end = center + Offset(0f, delta), durationMillis = 900)
                }
                compose.waitForIdle()
                compose.runOnIdle {
                    assertEquals("Actual grip drag must persist changed priority", "smart",
                        DropSettings(context).methods().first().id)
                }
                compose.onNodeWithContentDescription("Reorder SMART DROP, priority 1").assertIsDisplayed()
            }
        } finally {
            DropSettings(context).reset()
        }
    }
}
