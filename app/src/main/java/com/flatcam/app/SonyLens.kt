package com.flatcam.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.flatcam.app.sony.ExternalCameraFeed
import com.flatcam.app.sony.SonyA6400UsbController
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Saved lens calibration for the a6400, and the positional focus control that uses it. */
object SonyLens {
    private const val PREFS = "filtarpro"
    private const val KEY = "sonyLensProfile_"
    private const val PROP_ZOOM = 0xD214

    private var session: Session? = null

    /** Calibration holds only for the zoom setting it was measured at. */
    private fun zoomOf(camera: SonyA6400UsbController): Long = (camera.setting(PROP_ZOOM)?.current as? Number)?.toLong() ?: 0L

    private fun isManual(camera: SonyA6400UsbController): Boolean =
        (camera.setting(SonyA6400UsbController.PROP_FOCUS_MODE)?.current as? Number)?.toLong() == SonyA6400UsbController.FOCUS_MANUAL

    /**
     * Hardware-measured Sony E-mount default profile (ILCE-6400): ~45 steps of ±3 across full throw,
     * 4:1 ratio to ±1 fine steps, 60 ms reliable spacing. Allows immediate Quick Sync + A/B/C rack focus
     * before a user runs a custom lens calibration.
     */
    fun defaultSonyProfile() = LensProfile(
        travel = 45.0,
        nearGain = 1.0,
        fineRatio = 4.0,
        slack = 0.25,
        intervalMs = 60L,
        latencyMs = 220L,
        errorPercent = 0.0,
        large = 3
    )

    fun profile(context: Context, camera: SonyA6400UsbController): LensProfile? =
        LensProfile.decode(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY + zoomOf(camera), null))

    private fun save(context: Context, zoom: Long, profile: LensProfile?) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (profile == null) edit.remove(KEY + zoom) else edit.putString(KEY + zoom, profile.encode())
        edit.apply()
        session?.close()
        session = null
    }

    /**
     * Positional focus control for the connected camera at its present zoom.
     * Uses the saved calibrated profile when available, or falls back to the hardware-measured default Sony profile
     * when [allowDefault] is true so positional sync & A/B/C rack focus work immediately.
     */
    fun session(context: Context, camera: SonyA6400UsbController?, allowDefault: Boolean = true): Session? {
        if (camera == null || !camera.connected) return null
        val zoom = zoomOf(camera)
        val saved = profile(context, camera)
        val current = session
        if (current != null && current.camera === camera && current.zoom == zoom &&
            (saved == null || current.calibrated)) return current
        current?.close()
        val chosen = saved ?: if (allowDefault) defaultSonyProfile() else null
        session = chosen?.let { Session(camera, zoom, it, calibrated = saved != null) }
        return session
    }

    fun status(context: Context, camera: SonyA6400UsbController?): String {
        if (camera == null || !camera.connected) return "Connect the a6400 to calibrate."
        val p = profile(context, camera) ?: return "Using built-in Sony E-mount profile (tap Start to fine-calibrate this exact lens in ~1–2 min)."
        return "Calibrated at this zoom setting. Largest error in its final check: ${"%.1f".format(p.errorPercent)}% of focus travel."
    }

    /**
     * Moves the lens to a slider position or A/B/C rack mark. The camera reports no focus position, so the
     * position is counted from a stop: [sync] first (takes ~1.2 s using fast ±7 homing). Autofocus, a mode change,
     * other focus buttons or a zoom change invalidate the count until re-synced.
     */
    class Session(
        val camera: SonyA6400UsbController,
        val zoom: Long,
        val profile: LensProfile,
        val calibrated: Boolean = true
    ) {
        private val drive = LensDrive(profile)       // used only on [worker]
        private val worker = Executors.newSingleThreadExecutor()
        private val moving = AtomicBoolean(false)
        @Volatile private var counted = false
        @Volatile private var epoch = -1
        @Volatile private var closed = false
        @Volatile var syncing = false
            private set
        /** Where the slider wants the lens, 0 = near stop, 1 = far stop. */
        @Volatile var target = 0.0
            private set
        /** Stored A / B / C rack-focus marks in 0..1 fraction, or -1.0 when unset. */
        val marks = DoubleArray(3) { -1.0 }
        @Volatile var onError: ((String) -> Unit)? = null
        @Volatile var onProgress: ((Double) -> Unit)? = null

        val synced: Boolean
            get() = !closed && counted && camera.connected && camera.focusEpoch == epoch && zoomOf(camera) == zoom && isManual(camera)

        fun setMark(index: Int): Boolean {
            if (index !in 0..2 || !synced) return false
            marks[index] = target
            return true
        }

        fun clearMark(index: Int) {
            if (index in 0..2) marks[index] = -1.0
        }

        /** Smoothly racks focus to a stored mark (0..1) over [durationMs] using calibrated motor pacing. */
        fun rackTo(fraction: Double, durationMs: Long = 0L) {
            if (!synced) return
            val dest = fraction.coerceIn(0.0, 1.0)
            if (durationMs <= 0L) {
                moveTo(dest)
                return
            }
            val startPos = target
            val distUnits = kotlin.math.abs(dest - startPos) * profile.travel
            val baseInterval = max(profile.intervalMs, 55L)
            val estSteps = max(1.0, distUnits)
            val stepDelay = (durationMs / estSteps).toLong().coerceIn(baseInterval, 220L)
            rackStepIntervalMs = stepDelay
            target = dest
            kick()
        }

        @Volatile private var rackStepIntervalMs = 0L

        /** Fast-homes the lens into one end (~1.2s using macro ±7 steps) to establish an exact 0% or 100% reference. */
        fun sync(far: Boolean, done: () -> Unit) {
            if (syncing || closed) return
            syncing = true
            counted = false
            rackStepIntervalMs = 0L
            try {
                worker.execute {
                    try {
                        camera.ensureManualFocus()
                        val start = camera.focusEpoch
                        val dir = if (far) 1 else -1
                        // 20 macro ±7 steps at 55ms (~1.1s) reliably reaches either stop on Sony E-mount lenses,
                        // followed by 2 steps at [profile.large] to seat backlash cleanly.
                        val fastCount = max(20, ceil(profile.travel / 4.0).toInt().coerceAtMost(36))
                        repeat(fastCount) {
                            if (closed || camera.focusEpoch != start) return@execute
                            camera.driveFocus(dir * HOME_NUDGE, tracked = true)
                            Thread.sleep(55L)
                        }
                        repeat(2) {
                            if (closed || camera.focusEpoch != start) return@execute
                            camera.driveFocus(dir * profile.large, tracked = true)
                            Thread.sleep(max(profile.intervalMs, 60L))
                        }
                        if (far) drive.zeroFar() else drive.zeroNear()
                        target = if (far) 1.0 else 0.0
                        epoch = start
                        counted = true
                        onProgress?.invoke(target)
                    } catch (e: Exception) {
                        onError?.invoke(e.message ?: "Lens sync failed")
                    } finally {
                        syncing = false
                        done()
                    }
                }
            } catch (_: Exception) {
                syncing = false
                done()
            }
        }

        /** The newest target always wins: nothing queues up behind the finger. */
        fun moveTo(fraction: Double) {
            if (!synced) return
            rackStepIntervalMs = 0L
            target = fraction.coerceIn(0.0, 1.0)
            kick()
        }

        /** One fine or one large step, for the NEAR / FAR buttons. */
        fun stepBy(direction: Int, large: Boolean) {
            val units = if (large || profile.fineRatio <= 0) 1.0 else 1.0 / profile.fineRatio
            moveTo(target + direction * units / profile.travel)
        }

        private fun kick() {
            if (closed || !moving.compareAndSet(false, true)) return
            try {
                worker.execute {
                    try {
                        while (synced) {
                            val nudge = drive.next(target * profile.travel)
                            if (nudge == 0) break
                            camera.driveFocus(nudge, tracked = true)
                            drive.sent(nudge)
                            onProgress?.invoke((drive.position / profile.travel).coerceIn(0.0, 1.0))
                            val pacing = max(max(profile.intervalMs, 55L), rackStepIntervalMs)
                            Thread.sleep(pacing)
                        }
                        rackStepIntervalMs = 0L
                    } catch (e: Exception) {
                        counted = false
                        onError?.invoke(e.message ?: "Focus move failed")
                    } finally { moving.set(false) }
                    // a target that arrived just as the loop ended still gets served
                    if (synced && drive.next(target * profile.travel) != 0) kick()
                }
            } catch (_: Exception) {
                moving.set(false)
            }
        }

        fun close() {
            closed = true
            counted = false
            worker.shutdown()
        }
    }

    // ---- calibration ---------------------------------------------------------------

    private class LivePort(
        private val camera: SonyA6400UsbController,
        private val stop: AtomicBoolean,
        private val report: (Int, String) -> Unit,
    ) : LensPort {
        private var last: Bitmap? = null
        private var pixels = IntArray(0)
        private var gray = IntArray(0)

        override val cancelled: Boolean get() = stop.get()
        override fun nudge(step: Int) {
            if (!camera.connected) throw LensCalibrationException("The camera disconnected")
            camera.driveFocus(step, tracked = true)
        }
        override fun now(): Long = SystemClock.elapsedRealtime()
        override fun sleep(ms: Long) { Thread.sleep(ms) }
        override fun progress(percent: Int, message: String) = report(percent, message)

        override fun nextFrame(): Pair<Long, Double> {
            val deadline = now() + 5000
            while (true) {
                val frame = ExternalCameraFeed.latestFrame
                if (frame != null && frame !== last) {
                    val arrived = now()
                    last = frame
                    return arrived to sharpness(frame)
                }
                if (stop.get()) throw LensCalibrationException("Calibration cancelled")
                if (now() > deadline) throw LensCalibrationException("The live view stopped. Check the USB connection and try again.")
                Thread.sleep(4)
            }
        }

        /** Fine contrast in the middle of the picture, adjusted so that brightness changes cancel out. */
        private fun sharpness(frame: Bitmap): Double {
            val w = frame.width / 2
            val h = frame.height / 2
            if (w < 16 || h < 16) return 0.0
            if (pixels.size < w * h) { pixels = IntArray(w * h); gray = IntArray(w * h) }
            frame.getPixels(pixels, 0, w, frame.width / 4, frame.height / 4, w, h)
            var total = 0L
            for (i in 0 until w * h) {
                val c = pixels[i]
                val v = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8
                gray[i] = v
                total += v
            }
            var energy = 0.0
            for (y in 0 until h - 2) for (x in 0 until w - 2) {
                val i = y * w + x
                val dx = gray[i + 2] - gray[i]
                val dy = gray[i + 2 * w] - gray[i]
                energy += (dx * dx + dy * dy).toDouble()
            }
            val mean = total.toDouble() / (w * h) + 8.0
            return 1000.0 * energy / ((w - 2) * (h - 2)) / (mean * mean)
        }
    }

    @Volatile private var running: AtomicBoolean? = null
    val calibrating: Boolean get() = running != null

    fun cancelCalibration() { running?.set(true) }

    /** The settings entry: explains what is needed, then runs the calibration with progress and Cancel. */
    fun showCalibration(activity: Activity, camera: SonyA6400UsbController?, onChanged: () -> Unit) {
        if (camera == null || !camera.connected) {
            Toast.makeText(activity, "Connect the Sony camera first", Toast.LENGTH_SHORT).show()
            return
        }
        if (calibrating) return
        val builder = AlertDialog.Builder(activity).setTitle("Sony lens calibration").setMessage(
            "${status(activity, camera)}\n\n" +
            "Before you start:\n" +
            "• Camera on a tripod, lens switch (if any) allowing focus control.\n" +
            "• Aim at a still, detailed subject (a page of print is ideal) about 1 m away, filling the middle of the picture.\n" +
            "• Good steady light. Fixed ISO and shutter, and a low F number, work best.\n" +
            "• Do not touch the camera, focus ring or zoom while it runs.\n\n" +
            "The lens will travel back and forth several times using fast homing. Allow about 1 to 2 minutes. Do not leave this screen."
        ).setPositiveButton("Start") { _, _ -> start(activity, camera, onChanged) }
            .setNegativeButton("Close", null)
        if (profile(activity, camera) != null) builder.setNeutralButton("Delete saved") { _, _ ->
            save(activity, zoomOf(camera), null)
            onChanged()
        }
        builder.show()
    }

    private fun start(activity: Activity, camera: SonyA6400UsbController, onChanged: () -> Unit) {
        if (camera.movieRecording) {
            Toast.makeText(activity, "Stop recording before calibrating", Toast.LENGTH_LONG).show()
            return
        }
        val stop = AtomicBoolean(false)
        running = stop
        session?.close()
        session = null
        SonyTracking.reset()
        val main = Handler(Looper.getMainLooper())
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val text = TextView(activity).apply { setPadding(0, 0, 0, pad / 2); textSize = 14f }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, 0); addView(text); addView(bar)
        }
        val dialog = AlertDialog.Builder(activity).setTitle("Calibrating lens…").setView(box).setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> stop.set(true) }.create()
        dialog.show()
        val began = SystemClock.elapsedRealtime()
        Thread({
            var message: String
            try {
                camera.ensureManualFocus()
                camera.refreshSettings()
                val zoom = zoomOf(camera)
                val profile = LensCalibrator(LivePort(camera, stop) { percent, step ->
                    main.post {
                        val seconds = (SystemClock.elapsedRealtime() - began) / 1000
                        bar.progress = percent
                        text.text = "$step\n${seconds / 60}:${"%02d".format(seconds % 60)}"
                    }
                }).run()
                camera.refreshSettings()
                if (zoomOf(camera) != zoom || !isManual(camera))
                    throw LensCalibrationException("The zoom or focus mode changed during calibration. Nothing was saved.")
                main.post { save(activity, zoom, profile); onChanged() }
                message = "Calibration saved.\n\nLargest error in the final check: ${"%.1f".format(profile.errorPercent)}% of focus travel " +
                    "(0% would be perfect; the camera reports no lens position, so no result can promise 100%).\n" +
                    "Focus travel: ${"%.0f".format(profile.travel)} large steps · command spacing ${profile.intervalMs} ms · " +
                    "picture delay about ${profile.latencyMs} ms.\n\n" +
                    "To use it: open FOCUS, tap SYNC NEAR or SYNC FAR, then drag the slider. Sliding fully to either end re-syncs. " +
                    "Sync again after autofocus or after turning the focus ring. Recalibrate if you change lens."
            } catch (e: Exception) {
                message = e.message ?: "Calibration failed"
            } finally {
                camera.focusMoved()
                running = null
            }
            main.post {
                try { dialog.dismiss() } catch (_: Exception) {}
                if (!activity.isFinishing && !activity.isDestroyed)
                    AlertDialog.Builder(activity).setTitle("Lens calibration").setMessage(message).setPositiveButton("OK", null).show()
                onChanged()
            }
        }, "sony-lens-calibration").start()
    }
}
