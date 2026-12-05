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
    fun separatesLauncherAndFreshContextualArtwork() {
        val packageName = "com.example.chat"
        val identity = 0xff213243.toInt()
        val avatar = 0xff703020.toInt()
        val otherAvatar = 0xff506070.toInt()
        val first = artwork(packageName, bitmapIcon(avatar), launcher = identity)
        val second = artwork(packageName, bitmapIcon(otherAvatar), launcher = Color.GREEN)
        assertPixel(first.appIcon, identity)
        assertEquals(first.appIcon, second.appIcon) // The launcher encoding is cached.
        assertPixel(first.largeIcon, avatar)
        assertPixel(second.largeIcon, otherAvatar)
        val payload = first.sessionPayload()
        assertEquals(first.appIcon, payload.getString("icon_rgba"))
        assertEquals(first.largeIcon, payload.getString("large_icon"))
    }

    @Test
    fun omitsMissingDuplicateAndUnloadableLargeIcons() {
        val name = "com.example.mail"
        val missing = artwork(name, null, launcher = Color.BLUE)
        assertPixel(missing.appIcon, Color.BLUE)
        assertTrue(!missing.sessionPayload().has("large_icon"))
        assertNull(artwork(name, bitmapIcon(Color.BLUE)).largeIcon)
        assertNull(artwork(name, Icon.createWithResource(name, 0x7fffffff)).largeIcon)
    }

    @Test
    fun smallIconFallbackIsNotCachedAndLargeIconRemainsIndependent() {
        val name = "com.example.no_launcher"
        val large = bitmapIcon(0x80ff0000.toInt(), height = 4)
        val first = artwork(name, large, small = Color.GREEN)
        assertPixel(first.appIcon, Color.GREEN)
        assertPixel(first.largeIcon, 0x80ff0000.toInt())
        assertPixel(first.largeIcon, Color.TRANSPARENT, x = 0)
        assertPixel(artwork(name, null, small = Color.YELLOW).appIcon, Color.YELLOW)
    }

    @Test
    fun prefersAppArtworkOverContextualArtworkWhenBothDoNotFit() {
        val name = "com.example.long_message"
        val large = bitmapIcon(Color.RED)
        val text = "é".repeat(4_500)
        val result = artwork(name, large, launcher = Color.BLUE, message = text)
        assertPixel(result.appIcon, Color.BLUE)
        assertNull(result.largeIcon)
        assertEquals(text, result.message)
        val noArtwork = artwork(name, large, message = "x".repeat(30_000))
        assertNull(noArtwork.appIcon)
        assertNull(noArtwork.largeIcon)
    }

    @Test
    fun testNotificationUsesOnlyLauncherArtwork() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.packageManager)
            .setApplicationIcon(context.packageName, ColorDrawable(Color.BLUE))
        val request =
            NotificationRequest("test", "LocalBell", context.packageName, "Test", "Sample")
        val decorated = request.withAppArtwork(context)
        assertPixel(decorated.appIcon, Color.BLUE)
        assertNull(decorated.largeIcon)
    }

    private fun assertPixel(encoded: String?, expected: Int, x: Int = 24) {
        val pixels = Base64.decode(checkNotNull(encoded), Base64.NO_WRAP)
        assertEquals(48 * 48 * 4, pixels.size)
        val offset = (24 * 48 + x) * 4
        assertEquals(Color.red(expected).toByte(), pixels[offset])
        assertEquals(Color.green(expected).toByte(), pixels[offset + 1])
        assertEquals(Color.blue(expected).toByte(), pixels[offset + 2])
        assertEquals(Color.alpha(expected).toByte(), pixels[offset + 3])
    }

    private fun artwork(
        packageName: String,
        largeIcon: Icon?,
        launcher: Int? = null,
        small: Int = Color.GREEN,
        message: String = "Sample",
    ): NotificationRequest {
        val app = RuntimeEnvironment.getApplication()
        if (launcher != null) {
            shadowOf(app.packageManager).setApplicationIcon(packageName, ColorDrawable(launcher))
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
                .setSmallIcon(bitmapIcon(small))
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
    }

    private fun bitmapIcon(color: Int, height: Int = 2): Icon =
        Icon.createWithBitmap(
            Bitmap.createBitmap(2, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) },
        )
}
