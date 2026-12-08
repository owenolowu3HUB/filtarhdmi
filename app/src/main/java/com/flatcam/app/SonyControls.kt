package com.flatcam.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.flatcam.app.sony.SonyA6400UsbController
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Subject tracking for the a6400, shared by the Sony monitor and the FilTarPro window.
 *
 * "Camera" uses the camera's own remote-touch tracking. "App follow" has the phone follow the subject in the
 * live view and keep moving the camera's Flexible Spot onto it, for when the camera's tracking is unavailable.
 */
object SonyTracking {
    enum class Method(val title: String) {
        AUTO("Auto (camera first, then app follow)"), CAMERA("Camera touch tracking"), APP("App follow (Flexible Spot)")
    }

    private const val KEY = "sonyTrackMethod"
    private const val KEY_ANTI_BREATH = "sonyAntiBreathLock"
    private val worker = Executors.newSingleThreadExecutor()
    private val frameBusy = AtomicBoolean(false)
    private val tracker = BitmapTracker()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var following: SonyA6400UsbController? = null
    @Volatile private var seed: Pair<Float, Float>? = null
    @Volatile var trackedPoint: Pair<Float, Float>? = null
        private set
    @Volatile var isFocusFrozen: Boolean = false
        private set
    @Volatile private var antiBreathing = true
    private var sentU = -1f
    private var sentV = -1f
    private var sentAt = 0L
    private var lastMoveAt = 0L
    private var stableSince = 0L
    private var lockedU = -1f
    private var lockedV = -1f
    private var lockedSharp = 0.0
    private var defocusFrames = 0
    private var roiPixels = IntArray(0)
    private var roiGray = IntArray(0)
    private var lostSince = 0L
    @Volatile var onLost: (() -> Unit)? = null

    fun method(context: Context): Method {
        val saved = context.getSharedPreferences("filtarpro", Context.MODE_PRIVATE).getString(KEY, null)
        return Method.values().firstOrNull { it.name == saved } ?: Method.AUTO
    }

    fun setMethod(context: Context, method: Method) {
        context.getSharedPreferences("filtarpro", Context.MODE_PRIVATE).edit().putString(KEY, method.name).apply()
    }

    /** Freeze lens in MF once target settles in focus to stop Sony Movie AF-C focus breathing (default ON). */
    fun antiBreathingEnabled(context: Context): Boolean =
        context.getSharedPreferences("filtarpro", Context.MODE_PRIVATE).getBoolean(KEY_ANTI_BREATH, true)

    fun setAntiBreathing(context: Context, enabled: Boolean) {
        antiBreathing = enabled
        context.getSharedPreferences("filtarpro", Context.MODE_PRIVATE).edit().putBoolean(KEY_ANTI_BREATH, enabled).apply()
    }

    /** Fast local sharpness in a 96×96 patch around normalized (u, v) to detect depth changes while focus is frozen. */
    private fun roiSharpness(frame: Bitmap, u: Float, v: Float): Double {
        if (frame.isRecycled || frame.width < 64 || frame.height < 64) return 0.0
        val w = minOf(96, frame.width / 2)
        val h = minOf(96, frame.height / 2)
        val cx = (u.coerceIn(0f, 1f) * frame.width).roundToInt()
        val cy = (v.coerceIn(0f, 1f) * frame.height).roundToInt()
        val x0 = (cx - w / 2).coerceIn(0, frame.width - w)
        val y0 = (cy - h / 2).coerceIn(0, frame.height - h)
        val n = w * h
        if (roiPixels.size < n) { roiPixels = IntArray(n); roiGray = IntArray(n) }
        frame.getPixels(roiPixels, 0, w, x0, y0, w, h)
        var sum = 0L
        for (i in 0 until n) {
            val c = roiPixels[i]
            val g = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8
            roiGray[i] = g
            sum += g
        }
        var energy = 0.0
        for (y in 0 until h - 2) {
            val row = y * w
            for (x in 0 until w - 2) {
                val i = row + x
                val dx = roiGray[i + 2] - roiGray[i]
                val dy = roiGray[i + 2 * w] - roiGray[i]
                energy += (dx * dx + dy * dy).toDouble()
            }
        }
        val mean = sum.toDouble() / n + 8.0
        return 1000.0 * energy / ((w - 2) * (h - 2)) / (mean * mean)
    }

    /** Camera I/O: call from a worker thread. u,v are normalized 0..1 coordinates. Returns a message for the user. */
    fun startNormalized(
        camera: SonyA6400UsbController,
        method: Method,
        u: Float,
        v: Float,
        antiBreath: Boolean = true
    ): String {
        val nu = u.coerceIn(0f, 1f)
        val nv = v.coerceIn(0f, 1f)
        val x = (nu * 639f).roundToInt().coerceIn(0, 639)
        val y = (nv * 426f).roundToInt().coerceIn(0, 426)
        following = null
        trackedPoint = null
        isFocusFrozen = false
        antiBreathing = antiBreath
        camera.unfreezeAutoFocus()
        if (method == Method.CAMERA || (method == Method.AUTO && camera.supportsRemoteTouch())) {
            try {
                camera.setTrackingAt(x, y, true)
                trackedPoint = nu to nv
                return "Camera touch tracking active."
            } catch (e: Exception) {
                if (method == Method.CAMERA) throw e
            }
        }
        if (!camera.isSpotArea((camera.setting(SonyA6400UsbController.PROP_FOCUS_AREA)?.current as? Number)?.toLong()))
            camera.setVerified(SonyA6400UsbController.PROP_FOCUS_AREA, SonyA6400UsbController.AREA_FLEXIBLE_SPOT_M, 1000L)
        val continuous = camera.setVerified(SonyA6400UsbController.PROP_FOCUS_MODE, SonyA6400UsbController.FOCUS_CONTINUOUS, 1200L)
        if (!camera.pointFocusNormalized(nu, nv))
            throw java.io.IOException("The camera would not move its focus spot. Open TRACKING SETUP and choose Flexible Spot M.")
        // Trigger an immediate crisp AF acquire on the tapped target, then release S1 so 0xD232 stays unblocked.
        Thread.sleep(200)
        if (camera.isMovieDialMode()) {
            try {
                camera.focusDown()
                val deadline = SystemClock.elapsedRealtime() + 850L
                while (SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(70)
                    try { camera.refreshSettings() } catch (_: Exception) {}
                    if (camera.isAfInFocus()) { Thread.sleep(100); break }
                }
            } finally {
                try { camera.focusUp() } catch (_: Exception) {}
            }
        } else {
            camera.holdFocus()
        }
        val now = SystemClock.elapsedRealtime()
        sentU = nu; sentV = nv; sentAt = now; lastMoveAt = now; stableSince = now; lostSince = 0L
        lockedU = nu; lockedV = nv; lockedSharp = 0.0; defocusFrames = 0
        trackedPoint = nu to nv
        seed = sentU to sentV
        following = camera
        return when {
            continuous && antiBreath && camera.isMovieDialMode() -> "Anti-breathing tracking active (locks still once focused)"
            continuous -> "Synced Flexible Spot tracking active"
            else -> "Tracking started (camera AF-C unconfirmed)"
        }
    }

    /** Camera I/O: call from a worker thread. x is 0..639, y is 0..426. Returns a message for the user. */
    fun start(camera: SonyA6400UsbController, method: Method, x: Int, y: Int): String =
        startNormalized(camera, method, x.coerceIn(0, 639) / 639f, y.coerceIn(0, 426) / 426f)

    /** Camera I/O: call from a worker thread. */
    fun stop(camera: SonyA6400UsbController) {
        following = null
        seed = null
        trackedPoint = null
        isFocusFrozen = false
        camera.setTrackingAt(0, 0, false)
    }

    /** Every live-view frame is offered here; it is ignored unless App follow is running. */
    fun onFrame(frame: Bitmap) {
        if (following == null || frame.isRecycled || !frameBusy.compareAndSet(false, true)) return
        try {
            worker.execute {
                try {
                    val camera = following ?: return@execute
                    if (frame.isRecycled) return@execute
                    val start = seed
                    if (start != null) seed = null
                    val result = tracker.process(frame, start)
                    val now = SystemClock.elapsedRealtime()
                    if (result.lost) {
                        if (lostSince == 0L) lostSince = now
                        if (now - lostSince > 2500) {
                            stop(camera)
                            main.post { onLost?.invoke() }
                        }
                        return@execute
                    }
                    lostSince = 0L
                    trackedPoint = result.u to result.v
                    if (!result.trackable) return@execute

                    if (isFocusFrozen) {
                        // Lens is frozen in MF -> 0% breathing. Wake AF-C ONLY if the subject moves > 6.5%
                        // OR walks closer/farther (tracked ROI sharpness drops > 24% for 4 consecutive frames).
                        val moved = kotlin.math.hypot((result.u - lockedU).toDouble(), (result.v - lockedV).toDouble())
                        val sharp = roiSharpness(frame, result.u, result.v)
                        if (lockedSharp <= 0.5 && sharp > 0.5) lockedSharp = sharp
                        if (lockedSharp > 2.0 && sharp < lockedSharp * 0.76) defocusFrames++ else defocusFrames = 0
                        if (moved > 0.065 || defocusFrames >= 4) {
                            if (following === camera) {
                                isFocusFrozen = false
                                defocusFrames = 0
                                camera.unfreezeAutoFocus()
                                if (camera.pointFocusNormalized(result.u, result.v)) {
                                    sentU = result.u; sentV = result.v
                                    val t = SystemClock.elapsedRealtime()
                                    sentAt = t; lastMoveAt = t; stableSince = t
                                }
                            }
                        }
                        return@execute
                    }

                    // Active AF-C tracking: use a 4.5% deadband & 420ms cadence so tiny tracker jitter
                    // never re-triggers focus-breathing sweeps on a stationary subject.
                    val delta = kotlin.math.hypot((result.u - sentU).toDouble(), (result.v - sentV).toDouble())
                    if (delta >= 0.045 && now - sentAt >= 420L) {
                        if (following === camera && camera.pointFocusNormalized(result.u, result.v)) {
                            if (!camera.isMovieDialMode()) {
                                Thread.sleep(180)
                                if (following === camera) camera.holdFocus()
                            }
                            sentU = result.u; sentV = result.v
                            val t = SystemClock.elapsedRealtime()
                            sentAt = t; lastMoveAt = t; stableSince = t
                        }
                        return@execute
                    }

                    // Subject is stationary: once settled in focus, freeze in MF to eliminate Movie AF-C breathing!
                    if (antiBreathing && camera.isMovieDialMode()) {
                        if (delta < 0.035) {
                            if (stableSince == 0L) stableSince = now
                            if (now - stableSince >= 650L && now - lastMoveAt >= 900L && following === camera) {
                                lockedU = result.u
                                lockedV = result.v
                                lockedSharp = roiSharpness(frame, result.u, result.v)
                                defocusFrames = 0
                                if (camera.freezeFocusHold()) isFocusFrozen = true
                            }
                        } else {
                            stableSince = now
                        }
                    }
                } catch (_: Exception) {
                } finally { frameBusy.set(false) }
            }
        } catch (_: Exception) { frameBusy.set(false) }
    }

    fun reset() { following = null; seed = null; trackedPoint = null; isFocusFrozen = false }
}

/** "TRACKING SETUP": sets from the phone what would otherwise need the camera's own screen. */
object SonyTrackingSetup {
    fun show(activity: Activity, camera: SonyA6400UsbController?, io: ExecutorService, onChanged: () -> Unit = {}) {
        if (camera == null || !camera.connected) {
            Toast.makeText(activity, "Connect the Sony camera first", Toast.LENGTH_SHORT).show()
            return
        }
        val mode = camera.setting(SonyA6400UsbController.PROP_FOCUS_MODE)
        val area = camera.setting(SonyA6400UsbController.PROP_FOCUS_AREA)
        fun shown(code: Int, value: Any?) = if (value == null) "not reported" else camera.formatSetting(code, value)
        val antiBreath = SonyTracking.antiBreathingEnabled(activity)
        val items = arrayOf(
            "Anti-breathing focus lock: ${if (antiBreath) "ON (stops hunting once locked)" else "OFF (continuous AF-C)"}",
            "Preset: AF-C + Flexible Spot M (video / App follow)",
            "Preset: AF-C + Tracking Flexible Spot M (stills)",
            "Focus mode: ${shown(SonyA6400UsbController.PROP_FOCUS_MODE, mode?.current)}",
            "Focus area: ${shown(SonyA6400UsbController.PROP_FOCUS_AREA, area?.current)}",
            "Tracking method: ${SonyTracking.method(activity).title}",
            "Help"
        )
        AlertDialog.Builder(activity).setTitle("Sony tracking setup").setItems(items) { _, which ->
            when (which) {
                0 -> {
                    val next = !antiBreath
                    SonyTracking.setAntiBreathing(activity, next)
                    Toast.makeText(activity, if (next) "Anti-breathing lock ON: lens freezes once focused" else "Anti-breathing lock OFF: continuous AF-C", Toast.LENGTH_SHORT).show()
                    onChanged()
                }
                1 -> apply(activity, camera, io, onChanged,
                    SonyA6400UsbController.PROP_FOCUS_MODE to SonyA6400UsbController.FOCUS_CONTINUOUS,
                    SonyA6400UsbController.PROP_FOCUS_AREA to SonyA6400UsbController.AREA_FLEXIBLE_SPOT_M)
                2 -> apply(activity, camera, io, onChanged,
                    SonyA6400UsbController.PROP_FOCUS_MODE to SonyA6400UsbController.FOCUS_CONTINUOUS,
                    SonyA6400UsbController.PROP_FOCUS_AREA to SonyA6400UsbController.AREA_TRACKING_SPOT_M)
                3 -> choose(activity, camera, io, onChanged, SonyA6400UsbController.PROP_FOCUS_MODE, SonyA6400UsbController.STANDARD_FOCUS_MODES)
                4 -> choose(activity, camera, io, onChanged, SonyA6400UsbController.PROP_FOCUS_AREA, SonyA6400UsbController.STANDARD_FOCUS_AREAS)
                5 -> {
                    val methods = SonyTracking.Method.values()
                    AlertDialog.Builder(activity).setTitle("Tracking method")
                        .setItems(methods.map { it.title }.toTypedArray()) { _, i -> SonyTracking.setMethod(activity, methods[i]); onChanged() }
                        .show()
                }
                else -> AlertDialog.Builder(activity).setTitle("About a6400 focus & tracking").setMessage(
                    "• Anti-breathing focus lock (ON by default) freezes the lens in MF the instant Sony AF locks on your subject, eliminating continuous Movie AF-C focus breathing.\n" +
                    "• During tracking, if the subject moves or changes distance, AF-C automatically re-engages and re-locks.\n" +
                    "• Tap anywhere on screen to focus on a new subject."
                ).setPositiveButton("OK", null).show()
            }
        }.setNegativeButton("Close", null).show()
    }

    private fun choose(activity: Activity, camera: SonyA6400UsbController, io: ExecutorService, onChanged: () -> Unit, code: Int, standard: List<Long>) {
        val reported = camera.setting(code)?.choices?.mapNotNull { (it as? Number)?.toLong() }.orEmpty()
        val values = reported.ifEmpty { standard }
        AlertDialog.Builder(activity).setTitle(camera.settingName(code))
            .setItems(values.map { camera.formatSetting(code, it) }.toTypedArray()) { _, i ->
                apply(activity, camera, io, onChanged, code to values[i])
            }.setNegativeButton("Cancel", null).show()
    }

    private fun apply(activity: Activity, camera: SonyA6400UsbController, io: ExecutorService, onChanged: () -> Unit, vararg changes: Pair<Int, Long>) {
        io.execute {
            val report = changes.joinToString("\n") { (code, value) ->
                val ok = try { camera.setVerified(code, value) } catch (_: Exception) { false }
                "${camera.settingName(code)}: ${camera.formatSetting(code, value)} " + if (ok) "✓ confirmed by camera" else "✗ not accepted"
            }
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    Toast.makeText(activity, report, Toast.LENGTH_LONG).show()
                    onChanged()
                }
            }
        }
    }
}
