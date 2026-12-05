package io.github.fredjunior54.localbell.service

import android.app.Notification
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Icon
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import android.util.Base64
import io.github.fredjunior54.localbell.network.NotificationRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotificationArtworkTest {
    @Test
    fun onlyGotifyPrefersLargeArtwork() {
        assertArtwork("com.github.gotify", bitmapIcon(Color.RED), Color.RED)
        assertArtwork("com.example.other", bitmapIcon(Color.RED), Color.BLUE)
    }

    @Test
    fun gotifyFallsBackWhenLargeArtworkIsUnavailable() {
        assertArtwork("com.github.gotify", null, Color.BLUE)
        val unavailable = Icon.createWithResource("com.github.gotify", 0x7fffffff)
        assertArtwork("com.github.gotify", unavailable, Color.BLUE)
    }

    @Test
    fun gotifyUsesSmallArtworkWhenLauncherArtworkIsUnavailable() {
        assertArtwork("com.github.gotify", null, Color.GREEN, launcher = false)
    }

    @Test
    fun gotifyLargeArtworkStillHonorsTheFrameLimit() {
        assertNull(
            artwork("com.github.gotify", bitmapIcon(Color.RED), message = "x".repeat(30_000)),
        )
    }

    private fun assertArtwork(
        packageName: String,
        largeIcon: Icon?,
        color: Int,
        launcher: Boolean = true,
    ) {
        val pixels =
            Base64.decode(checkNotNull(artwork(packageName, largeIcon, launcher)), Base64.NO_WRAP)
        val center = (24 * 48 + 24) * 4
        assertEquals((color shr 16).toByte(), pixels[center])
        assertEquals((color shr 8).toByte(), pixels[center + 1])
        assertEquals(color.toByte(), pixels[center + 2])
        assertEquals(255.toByte(), pixels[center + 3])
    }

    private fun artwork(
        packageName: String,
        largeIcon: Icon?,
        launcher: Boolean = true,
        message: String = "Sample",
    ): String? {
        val app = RuntimeEnvironment.getApplication()
        if (launcher) {
            shadowOf(app.packageManager).setApplicationIcon(packageName, ColorDrawable(Color.BLUE))
        }
        val context =
            object : ContextWrapper(app) {
                override fun createPackageContext(name: String, flags: Int): Context {
                    assertEquals(packageName, name)
                    return app
                }
            }
        val notification =
            Notification.Builder(app, "test")
                .setSmallIcon(bitmapIcon(Color.GREEN))
                .setLargeIcon(largeIcon)
                .build()
        @Suppress("DEPRECATION")
        val posted =
            StatusBarNotification(
                packageName,
                packageName,
                1,
                null,
                0,
                0,
                0,
                notification,
                UserHandle.getUserHandleForUid(0),
                0,
            )
        return NotificationRequest("test", "Fixture", packageName, "Test", message)
            .withArtwork(context, posted)
            .icon_rgba
    }

    private fun bitmapIcon(color: Int): Icon =
        Icon.createWithBitmap(
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(color) },
        )

    @Test
    fun launcherArtworkUsesBoundedRgba() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager)
            .setApplicationIcon(context.packageName, ColorDrawable(Color.BLUE))
        val request =
            NotificationRequest("test", "LocalBell", context.packageName, "Test", "Sample")
        val artwork = checkNotNull(request.withAppArtwork(context).icon_rgba)
        val pixels = Base64.decode(artwork, Base64.NO_WRAP)
        assertEquals(48 * 48 * 4, pixels.size)
        assertTrue(pixels.indices.any { it % 4 == 3 && pixels[it] != 0.toByte() })
        assertNull(
            request.copy(package_name = "invalid.package.name").withAppArtwork(context).icon_rgba,
        )
        assertNull(request.copy(message = "x".repeat(30_000)).withAppArtwork(context).icon_rgba)
    }
}
