package io.github.fredjunior54.localbell.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.util.LruCache
import io.github.fredjunior54.localbell.network.NotificationRequest
import kotlin.math.roundToInt

private const val SIDE = 48
private const val MAX_REQUEST_BYTES = 32 * 1024 - 80

private val launcherIcons = LruCache<String, String>(64)

internal fun NotificationRequest.withArtwork(
    context: Context,
    notification: StatusBarNotification,
): NotificationRequest {
    val packageName = notification.packageName
    val posted = notification.notification
    val source by lazy {
        runCatching { context.createPackageContext(packageName, 0) }.getOrNull()
    }
    val appIcon =
        launcherArtwork(context, packageName)
            ?: runCatching {
                source?.let { posted.smallIcon?.loadDrawable(it)?.toRgba() }
            }
                .getOrNull()
    val largeIcon = runCatching {
        posted.getLargeIcon()?.let { icon -> source?.let { icon.loadDrawable(it)?.toRgba() } }
    }
        .getOrNull()
    return withEncodedArtwork(appIcon, largeIcon)
}

internal fun NotificationRequest.withAppArtwork(context: Context): NotificationRequest =
    withEncodedArtwork(launcherArtwork(context, package_name), null)

private fun launcherArtwork(context: Context, packageName: String): String? =
    launcherIcons.get(packageName)
        ?: runCatching {
            context.packageManager.getApplicationIcon(packageName).toRgba()
        }
            .getOrNull()
            ?.also { launcherIcons.put(packageName, it) }

private fun NotificationRequest.withEncodedArtwork(
    appIcon: String?,
    largeIcon: String?,
): NotificationRequest {
    val identity =
        if (appIcon == null) this else copy(appIcon = appIcon).takeIf { it.fitsFrame() } ?: this
    if (largeIcon == null || largeIcon == appIcon) return identity
    return identity.copy(largeIcon = largeIcon).takeIf { it.fitsFrame() } ?: identity
}

private fun NotificationRequest.fitsFrame(): Boolean =
    sessionPayload().toString().encodeToByteArray().size <= MAX_REQUEST_BYTES

private fun Drawable.toRgba(): String {
    val size = maxOf(intrinsicWidth, intrinsicHeight, 1).toFloat()
    val width = (SIDE * intrinsicWidth.coerceAtLeast(1) / size).roundToInt().coerceAtLeast(1)
    val height = (SIDE * intrinsicHeight.coerceAtLeast(1) / size).roundToInt().coerceAtLeast(1)
    val x = (SIDE - width) / 2
    val y = (SIDE - height) / 2
    val bitmap = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
    val pixels = IntArray(SIDE * SIDE)
    try {
        setBounds(x, y, x + width, y + height)
        draw(Canvas(bitmap))
        bitmap.getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
    } finally {
        bitmap.recycle()
    }
    val bytes = ByteArray(pixels.size * 4)
    pixels.forEachIndexed { index, pixel ->
        val offset = index * 4
        bytes[offset] = (pixel ushr 16).toByte()
        bytes[offset + 1] = (pixel ushr 8).toByte()
        bytes[offset + 2] = pixel.toByte()
        bytes[offset + 3] = (pixel ushr 24).toByte()
    }
    return Base64.encodeToString(bytes, Base64.NO_WRAP)
}
