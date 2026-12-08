package com.flatcam.app.sony

import android.graphics.Bitmap

/**
 * Shared external camera feed bridge supporting:
 * 1) Hybrid HDMI (UVC 1080p video) + Sony USB (PTP camera control) through a USB-C hub
 * 2) Standalone HDMI (UVC 1080p video monitor)
 * 3) Standalone Sony USB (PTP live view + camera control)
 */
object ExternalCameraFeed {
    @Volatile var frameSink: ((Bitmap) -> Unit)? = null
    @Volatile var filTarProSink: ((Bitmap) -> Unit)? = null
    @Volatile var latestFrame: Bitmap? = null
    @Volatile var sonyController: SonyA6400UsbController? = null
    @Volatile var hdmiController: HdmiUvcController? = null
    @Volatile var activeVideoSource: String = "NONE" // "HDMI", "USB", or "NONE"
    @Volatile private var lastHdmiFrameAtMs: Long = 0L

    val hasActiveFeed: Boolean
        get() = (hdmiController?.connected == true) || (sonyController?.connected == true)

    val isHdmiVideoActive: Boolean
        get() = (hdmiController?.connected == true) && (System.currentTimeMillis() - lastHdmiFrameAtMs < 2500L)

    val isHybridActive: Boolean
        get() = (hdmiController?.connected == true) && (sonyController?.connected == true)

    /** Publish a frame from Sony USB PTP live view (ignored automatically while live HDMI frames are streaming). */
    fun publish(frame: Bitmap) {
        if (isHdmiVideoActive) return
        activeVideoSource = "USB"
        latestFrame = frame
        try { frameSink?.invoke(frame) } catch (_: Exception) {}
        try { filTarProSink?.invoke(frame) } catch (_: Exception) {}
    }

    /** Publish a crisp Full-HD HDMI frame from the USB-C hub capture card (auto-pauses USB PTP JPEG polling!). */
    fun publishHdmi(frame: Bitmap) {
        lastHdmiFrameAtMs = System.currentTimeMillis()
        activeVideoSource = "HDMI"
        sonyController?.pauseLiveViewForHdmi = true
        latestFrame = frame
        try { frameSink?.invoke(frame) } catch (_: Exception) {}
        try { filTarProSink?.invoke(frame) } catch (_: Exception) {}
    }

    /** Called when HDMI stops so Sony USB PTP live view seamlessly resumes if USB is still connected. */
    fun onHdmiDisconnected() {
        lastHdmiFrameAtMs = 0L
        sonyController?.pauseLiveViewForHdmi = false
        activeVideoSource = if (sonyController?.connected == true) "USB" else "NONE"
    }
}
