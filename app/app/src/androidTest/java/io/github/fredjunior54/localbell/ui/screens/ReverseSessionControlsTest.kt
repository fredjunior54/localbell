package io.github.fredjunior54.localbell.ui.screens

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.fredjunior54.localbell.MainActivity
import io.github.fredjunior54.localbell.network.NotificationRequest
import io.github.fredjunior54.localbell.network.SessionDelivery
import io.github.fredjunior54.localbell.service.PhoneSessionService
import io.github.fredjunior54.localbell.service.sessionPayload
import io.github.fredjunior54.localbell.service.withArtwork
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReverseSessionControlsTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun showsListenerSettingsAndDisablesTheTestActionUntilConnected() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val launch = Intent(context, MainActivity::class.java)
        ActivityScenario.launch<MainActivity>(launch).use {
            try {
                compose.onNodeWithText("Server Configuration").assertDoesNotExist()
                compose.onNodeWithText("Forwarding").assertDoesNotExist()
                compose.onNodeWithText("App Filters").assertIsDisplayed()
                compose.onNodeWithText("Send Test Notification").assertIsNotEnabled()
                assertEmptyForwardingCount()
                compose.onNodeWithText("Listener settings").performClick()
                compose.onNodeWithText("Port").assertIsDisplayed()
                compose.onNodeWithText("19420").assertIsDisplayed()
            } finally {
                context.stopService(Intent(context, PhoneSessionService::class.java))
            }
        }
    }

    @Test
    fun pairsWithRustAndDeliversATestNotification() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("reverseInterop") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(
            android.os.Build.FINGERPRINT.contains("generic") ||
                android.os.Build.HARDWARE.contains("ranchu"),
        )
        check(!context.noBackupFilesDir.resolve("desktop-v1.digest").exists()) {
            "Use a fresh isolated emulator without a saved LocalBell pairing"
        }
        val launch = Intent(context, MainActivity::class.java)
        ActivityScenario.launch<MainActivity>(launch).use {
            try {
                awaitText("Numbers match")
                compose.onNodeWithText("Numbers match").performClick()
                awaitText("Waiting for desktop approval…")
                compose.onNodeWithText("Numbers match").assertDoesNotExist()
                awaitText("seconds remaining", substring = true)
                awaitText("Ready to forward")
                awaitText("Waiting for desktop")
                awaitText("Ready to forward")
                awaitText("Heartbeat checks: 1 · Last RTT:", substring = true)
                compose
                    .onNodeWithText("Last RTT:", substring = true)
                    .performScrollTo()
                    .assertIsDisplayed()
                compose.onNodeWithText("Send Test Notification").performScrollTo().performClick()
                awaitText("Last result: Accepted", substring = true)
                compose.onNodeWithText("Test notification delivered.").assertDoesNotExist()
                awaitText("1 notification")
                sendDualArtwork(context)
                awaitText("2 notifications")
            } finally {
                PhoneSessionService.active?.unpair()
                context.stopService(Intent(context, PhoneSessionService::class.java))
            }
        }
    }

    private fun sendDualArtwork(context: Context) {
        val app = context.packageName
        val bitmap =
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply {
                eraseColor(0x8000ff00.toInt())
            }
        val notification =
            Notification.Builder(context, "fixture")
                .setLargeIcon(Icon.createWithBitmap(bitmap))
                .build()
        @Suppress("DEPRECATION")
        val posted =
            StatusBarNotification(
                app,
                app,
                1,
                null,
                0,
                0,
                0,
                notification,
                Process.myUserHandle(),
                0,
            )
        val request =
            NotificationRequest("dual", "Fixture", app, "Dual artwork fixture", "Sample")
                .withArtwork(context, posted)
        check(
            PhoneSessionService.active?.offer(
                SessionDelivery.Kind.AUTOMATIC,
                request.key,
                request.sessionPayload(),
            ) == true,
        )
    }

    private fun assertEmptyForwardingCount() {
        compose.onNodeWithText("0 notifications").assertExists()
    }

    private fun awaitText(value: String, substring: Boolean = false) {
        compose.waitUntil(timeoutMillis = 20_000) {
            compose
                .onAllNodes(hasText(value, substring = substring))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }
}
