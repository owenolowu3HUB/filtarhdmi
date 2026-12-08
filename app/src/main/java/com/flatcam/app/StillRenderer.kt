package com.flatcam.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Turns the camera's JPEG into the picture that was on screen: same frame, and the same monitor look. */
object StillRenderer {
    /** What the last photo check found, for the exposure report. */
    @Volatile var lastReport: String = "no photo yet"

    /** What the screen showed when the shutter was pressed. Aspects are width / height, upright. */
    /** [refMean] is the screen's average brightness when the shutter was pressed (-1 if unknown): the photo is matched to it. */
    class Spec(
        val frameRatio: Float,
        val previewAspect: Float,
        val sensorAspect: Float,
        val lut: Lut3D?,
        val refMean: Float = -1f,
        val forceMono: Boolean = false
    )

    /** [exif] holds the camera's metadata to copy onto a re-encoded file; null if the original bytes are kept. */
    class Output(val bytes: ByteArray, val width: Int, val height: Int, val downscaled: Boolean, val exif: Map<String, String>?)

    private val copiedTags = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_ISO_SPEED_RATINGS,
        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH
    )

    /** Clockwise degrees the stored pixels must be turned to stand upright. */
    fun rotationOf(jpeg: ByteArray, hint: Int): Int {
        val exif = try { ExifInterface(ByteArrayInputStream(jpeg)) } catch (_: Exception) { return hint }
        return rotationFromExif(exif)
    }

    private fun rotationFromExif(exif: ExifInterface): Int =
        when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }

    /**
     * [rotationHint] is only used if the JPEG's metadata cannot be read. Throws rather than returning
     * an uncropped picture, so a wrong frame is never saved without the user knowing.
     */
    fun render(jpeg: ByteArray, spec: Spec, rotationHint: Int = 0): Output {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        require(rawW > 0 && rawH > 0) { "The camera returned an unreadable picture" }

        // Some phones rotate the pixels themselves; others only record the rotation in the EXIF tag.
        // The tag tells which, so the two cases are never confused.
        val source = try { ExifInterface(ByteArrayInputStream(jpeg)) } catch (_: Exception) { null }
        val rotation = if (source != null) rotationFromExif(source) else rotationHint
        val swap = rotation == 90 || rotation == 270
        val uprightW = if (swap) rawH else rawW
        val uprightH = if (swap) rawW else rawH
        val crop = FrameMath.crop(uprightW.toFloat() / uprightH, spec.previewAspect, spec.sensorAspect, spec.frameRatio)
        val previewCrop = FrameMath.crop(uprightW.toFloat() / uprightH, spec.previewAspect, spec.sensorAspect, 0f)
        val rawPreviewCrop = if (swap) FrameMath.Crop(previewCrop.fy, previewCrop.fx) else previewCrop
        val gain = if (spec.refMean > 0f) measureGain(jpeg, rawW, rawH, rawPreviewCrop, spec.refMean) else { lastReport = "skipped: screen reading unavailable, or the setting is off"; 0f }
        if (crop.isFull && spec.lut == null && gain == 0f && !spec.forceMono) return Output(jpeg, uprightW, uprightH, false, null)

        val rawCrop = if (swap) FrameMath.Crop(crop.fy, crop.fx) else crop
        val cw = (rawW * rawCrop.fx).roundToInt().coerceIn(1, rawW)
        val ch = (rawH * rawCrop.fy).roundToInt().coerceIn(1, rawH)
        val left = (rawW - cw) / 2
        val top = (rawH - ch) / 2
        val area = Rect(left, top, left + cw, top + ch)
        val tags = HashMap<String, String>()
        if (source != null) for (tag in copiedTags) source.getAttribute(tag)?.let { tags[tag] = it }

        var sample = 1
        while (true) {
            var bitmap: Bitmap? = null
            try {
                @Suppress("DEPRECATION")
                val decoder = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)
                    ?: throw IllegalStateException("The picture could not be cropped")
                var current = try {
                    decoder.decodeRegion(area, BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }) ?: throw IllegalStateException("The picture could not be cropped")
                } finally { decoder.recycle() }
                bitmap = current
                if (rotation != 0) {
                    val turned = Bitmap.createBitmap(current, 0, 0, current.width, current.height,
                        Matrix().apply { postRotate(rotation.toFloat()) }, true)
                    if (turned !== current) current.recycle()
                    current = turned
                    bitmap = current
                }
                if (gain != 0f) {
                    current = applyGain(current, gain)
                    bitmap = current
                }
                spec.lut?.let {
                    current = applyLut(current, it)
                    bitmap = current
                }
                if (spec.forceMono) {
                    current = applyMono(current)
                    bitmap = current
                }
                val out = ByteArrayOutputStream(jpeg.size)
                check(current.compress(Bitmap.CompressFormat.JPEG, 97, out)) { "The picture could not be encoded" }
                return Output(out.toByteArray(), current.width, current.height, sample > 1, tags)
            } catch (e: OutOfMemoryError) {
                if (sample >= 4) throw IllegalStateException("Not enough memory to process this photo size")
                sample *= 2
            } finally {
                bitmap?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    /** Stops of light to add so the saved photo matches the preview screen's exact exposure; 0 if they already agree. */
    private fun measureGain(jpeg: ByteArray, w: Int, h: Int, previewCrop: FrameMath.Crop, ref: Float): Float {
        return try {
            var s = 1
            while (max(w, h) / (s * 2) >= 240) s *= 2
            val small = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
                inSampleSize = s
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }) ?: return 0f
            if (small.width <= 0 || small.height <= 0) { small.recycle(); return 0f }
            val sw = small.width
            val sh = small.height
            val cw = (sw * previewCrop.fx).roundToInt().coerceIn(1, sw)
            val ch = (sh * previewCrop.fy).roundToInt().coerceIn(1, sh)
            val x0 = (sw - cw) / 2
            val y0 = (sh - ch) / 2
            val n = cw * ch
            val px = IntArray(n)
            small.getPixels(px, 0, cw, x0, y0, cw, ch)
            small.recycle()
            val hist = IntArray(256)
            var sum = 0L
            for (p in px) {
                val l = ((((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8).coerceIn(0, 255)
                hist[l]++
                sum += l
            }
            val photoMean = sum / (max(n, 1) * 255f)
            val c = ExposureHold.matchHistogramStops(hist, n.toLong(), ref)
            lastReport = "screen mean %.3f, photo mean %.3f, correction %+.2f stops".format(ref, photoMean, c)
            c
        } catch (_: Throwable) { 0f }
    }

    /** Guarantees 100% pure monochrome (R == G == B) for B&W looks such as Noir B&W Flat. */
    private fun applyMono(input: Bitmap): Bitmap {
        var bitmap = input
        if (!bitmap.isMutable) {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: throw OutOfMemoryError()
            bitmap.recycle()
            bitmap = copy
        }
        val w = bitmap.width
        val rows = 128
        val buf = IntArray(w * rows)
        var y = 0
        while (y < bitmap.height) {
            val n = min(rows, bitmap.height - y)
            bitmap.getPixels(buf, 0, w, 0, y, w, n)
            for (i in 0 until w * n) {
                val p = buf[i]
                val l = (((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8
                buf[i] = (p and 0xFF000000.toInt()) or (l shl 16) or (l shl 8) or l
            }
            bitmap.setPixels(buf, 0, w, 0, y, w, n)
            y += n
        }
        return bitmap
    }

    private fun applyGain(input: Bitmap, stops: Float): Bitmap {
        var bitmap = input
        if (!bitmap.isMutable) {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: throw OutOfMemoryError()
            bitmap.recycle()
            bitmap = copy
        }
        val table = ExposureHold.gainTable(stops)
        val w = bitmap.width
        val rows = 128
        val buf = IntArray(w * rows)
        var y = 0
        while (y < bitmap.height) {
            val n = min(rows, bitmap.height - y)
            bitmap.getPixels(buf, 0, w, 0, y, w, n)
            for (i in 0 until w * n) {
                val p = buf[i]
                buf[i] = (p and 0xFF000000.toInt()) or (table[(p shr 16) and 255] shl 16) or (table[(p shr 8) and 255] shl 8) or table[p and 255]
            }
            bitmap.setPixels(buf, 0, w, 0, y, w, n)
            y += n
        }
        return bitmap
    }

    private fun applyLut(input: Bitmap, lut: Lut3D): Bitmap {
        var bitmap = input
        if (!bitmap.isMutable) {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: throw OutOfMemoryError()
            bitmap.recycle()
            bitmap = copy
        }
        val w = bitmap.width
        val rows = 128
        val src = IntArray(w * rows)
        val dst = IntArray(w * rows)
        var y = 0
        while (y < bitmap.height) {
            val n = min(rows, bitmap.height - y)
            bitmap.getPixels(src, 0, w, 0, y, w, n)
            lut.apply(src, dst, w * n)
            bitmap.setPixels(dst, 0, w, 0, y, w, n)
            y += n
        }
        return bitmap
    }

    /** Puts the camera's exposure details back on a file that had to be re-encoded. */
    fun writeExif(file: FileDescriptor, output: Output) {
        val tags = output.exif ?: return
        try {
            val exif = ExifInterface(file)
            for ((tag, value) in tags) exif.setAttribute(tag, value)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            exif.saveAttributes()
        } catch (_: Exception) { /* the picture itself is already saved */ }
    }
}
