package dev.etorix.panoscrobbler.media

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Objects
import java.util.zip.CRC32
import kotlin.math.min

actual sealed interface SessionArtImage {
    class AndroidBitmap(val bitmap: Bitmap) : SessionArtImage
}

private const val HASH_SIDE = 32

private fun Bitmap.toSoftwareIfNeeded(): Bitmap =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && config == Bitmap.Config.HARDWARE) {
        copy(Bitmap.Config.ARGB_8888, false)
    } else {
        this
    }

// Hashes a downscaled copy instead of every pixel. Converts hardware bitmaps to software first.
actual fun SessionArtImage.contentHash(): Long {
    val bitmap = (this as SessionArtImage.AndroidBitmap).bitmap

    if (bitmap.width == 0 || bitmap.height == 0) return 0

    val soft = bitmap.toSoftwareIfNeeded()
    try {
        // createScaledBitmap returns the same instance for same dimensions
        val dim =
            if (soft.width == HASH_SIDE && soft.height == HASH_SIDE) HASH_SIDE + 1 else HASH_SIDE

        val small = soft.scale(dim, dim, false)
        try {
            val buffer = ByteBuffer.allocateDirect(small.byteCount)
            small.copyPixelsToBuffer(buffer)
            buffer.rewind()

            val crc = CRC32() // Uses fast JNI code
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                crc.update(buffer)
            } else {
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                crc.update(bytes)
            }
            return crc.value
        } finally {
            if (small !== soft) small.recycle()
        }
    } finally {
        if (soft !== bitmap) soft.recycle()
    }
}

actual fun SessionArtImage.metaHash(): Int {
    val bitmap = (this as SessionArtImage.AndroidBitmap).bitmap
    return Objects.hash(bitmap.byteCount, bitmap.width, bitmap.height)
}

actual suspend fun SessionArtImage.encode(
    maxSide: Int,
    quality: Int
): ByteArray? {
    val src = (this as SessionArtImage.AndroidBitmap).bitmap
    if (src.width == 0 || src.height == 0)
        return null

    val soft = src.toSoftwareIfNeeded()
    val side = min(soft.width, soft.height)
    val target = min(side, maxSide)
    val needsCrop = soft.width != soft.height

    val out = if (!needsCrop && target == side) {
        soft
    } else {
        val matrix = if (target == side) null else Matrix().apply {
            setScale(target.toFloat() / side, target.toFloat() / side)
        }
        Bitmap.createBitmap(
            soft,
            (soft.width - side) / 2,
            (soft.height - side) / 2,
            side,
            side,
            matrix,
            true
        )
    }

    try {
        return ByteArrayOutputStream(target * target / 4).use {
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                Bitmap.CompressFormat.WEBP_LOSSY
            else
                Bitmap.CompressFormat.WEBP
            if (!out.compress(format, quality, it))
                return null
            it.toByteArray()
        }
    } finally {
        if (out !== soft) out.recycle()
        if (soft !== src) soft.recycle()
    }
}
