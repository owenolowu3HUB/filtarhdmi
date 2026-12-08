package com.flatcam.app.sony

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Pure-Kotlin + JNI Linux usbdevfs UVC 1.0/1.1/1.5 HDMI-to-USB Video Capture controller,
 * with automatic fallback to Android Camera2 External Camera (LENS_FACING_EXTERNAL).
 *
 * Works with MS2109 / MS2130 / MacroSilicon / Cam Link / Magewell / generic HDMI-to-USB capture dongles
 * plugged into a USB-C hub (either standalone OR simultaneously alongside a Sony USB PC Remote cable!).
 */
class HdmiUvcController(context: Context) {
    companion object {
        const val ACTION_HDMI_USB_PERMISSION = "com.filmtarget.filtarpro.HDMI_UVC_PERMISSION"
        private const val USB_CLASS_VIDEO = 0x0E
        private const val USB_SUBCLASS_VIDEO_CONTROL = 0x01
        private const val USB_SUBCLASS_VIDEO_STREAMING = 0x02

        private const val UVC_SET_CUR = 0x01
        private const val UVC_GET_CUR = 0x81
        private const val VS_PROBE_CONTROL = 0x0100
        private const val VS_COMMIT_CONTROL = 0x0200
        private const val REQ_TYPE_CLASS_IFACE_OUT = 0x21
        private const val REQ_TYPE_CLASS_IFACE_IN = 0xA1

        /** Standard MJPEG Huffman table (Annex K) injected when a UVC dongle omits DHT segments. */
        private val MJPEG_DHT = byteArrayOf(
            0xFF.toByte(), 0xC4.toByte(), 0x01, 0xA2.toByte(),
            0x00, 0x00, 0x01, 0x05, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
            0x01, 0x00, 0x03, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
            0x10, 0x00, 0x02, 0x01, 0x03, 0x03, 0x02, 0x04, 0x03, 0x05, 0x05, 0x04, 0x04, 0x00, 0x00, 0x01, 0x7D,
            0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
            0x22, 0x71, 0x14, 0x32, 0x81.toByte(), 0x91.toByte(), 0xA1.toByte(), 0x08, 0x23, 0x42, 0xB1.toByte(), 0xC1.toByte(), 0x15, 0x52, 0xD1.toByte(), 0xF0.toByte(),
            0x24, 0x33, 0x62, 0x72, 0x82.toByte(), 0x09, 0x0A, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x25, 0x26, 0x27, 0x28,
            0x29, 0x2A, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
            0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
            0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x83.toByte(), 0x84.toByte(), 0x85.toByte(), 0x86.toByte(), 0x87.toByte(), 0x88.toByte(), 0x89.toByte(),
            0x8A.toByte(), 0x92.toByte(), 0x93.toByte(), 0x94.toByte(), 0x95.toByte(), 0x96.toByte(), 0x97.toByte(), 0x98.toByte(), 0x99.toByte(), 0x9A.toByte(), 0xA2.toByte(), 0xA3.toByte(), 0xA4.toByte(), 0xA5.toByte(), 0xA6.toByte(), 0xA7.toByte(),
            0xA8.toByte(), 0xA9.toByte(), 0xAA.toByte(), 0xB2.toByte(), 0xB3.toByte(), 0xB4.toByte(), 0xB5.toByte(), 0xB6.toByte(), 0xB7.toByte(), 0xB8.toByte(), 0xB9.toByte(), 0xBA.toByte(), 0xC2.toByte(), 0xC3.toByte(), 0xC4.toByte(), 0xC5.toByte(),
            0xC6.toByte(), 0xC7.toByte(), 0xC8.toByte(), 0xC9.toByte(), 0xCA.toByte(), 0xD2.toByte(), 0xD3.toByte(), 0xD4.toByte(), 0xD5.toByte(), 0xD6.toByte(), 0xD7.toByte(), 0xD8.toByte(), 0xD9.toByte(), 0xDA.toByte(), 0xE1.toByte(), 0xE2.toByte(),
            0xE3.toByte(), 0xE4.toByte(), 0xE5.toByte(), 0xE6.toByte(), 0xE7.toByte(), 0xE8.toByte(), 0xE9.toByte(), 0xEA.toByte(), 0xF1.toByte(), 0xF2.toByte(), 0xF3.toByte(), 0xF4.toByte(), 0xF5.toByte(), 0xF6.toByte(), 0xF7.toByte(), 0xF8.toByte(),
            0xF9.toByte(), 0xFA.toByte(),
            0x11, 0x00, 0x02, 0x01, 0x02, 0x04, 0x04, 0x03, 0x04, 0x07, 0x05, 0x04, 0x04, 0x00, 0x01, 0x02, 0x77,
            0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
            0x13, 0x22, 0x32, 0x81.toByte(), 0x08, 0x14, 0x42, 0x91.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0xC1.toByte(), 0x09, 0x23, 0x33, 0x52, 0xF0.toByte(),
            0x15, 0x62, 0x72, 0xD1.toByte(), 0x0A, 0x16, 0x24, 0x34, 0xE1.toByte(), 0x25, 0xF1.toByte(), 0x17, 0x18, 0x19, 0x1A, 0x26,
            0x27, 0x28, 0x29, 0x2A, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
            0x49, 0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
            0x69, 0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x82.toByte(), 0x83.toByte(), 0x84.toByte(), 0x85.toByte(), 0x86.toByte(), 0x87.toByte(),
            0x88.toByte(), 0x89.toByte(), 0x8A.toByte(), 0x92.toByte(), 0x93.toByte(), 0x94.toByte(), 0x95.toByte(), 0x96.toByte(), 0x97.toByte(), 0x98.toByte(), 0x99.toByte(), 0x9A.toByte(), 0xA2.toByte(), 0xA3.toByte(), 0xA4.toByte(), 0xA5.toByte(),
            0xA6.toByte(), 0xA7.toByte(), 0xA8.toByte(), 0xA9.toByte(), 0xAA.toByte(), 0xB2.toByte(), 0xB3.toByte(), 0xB4.toByte(), 0xB5.toByte(), 0xB6.toByte(), 0xB7.toByte(), 0xB8.toByte(), 0xB9.toByte(), 0xBA.toByte(), 0xC2.toByte(), 0xC3.toByte(),
            0xC4.toByte(), 0xC5.toByte(), 0xC6.toByte(), 0xC7.toByte(), 0xC8.toByte(), 0xC9.toByte(), 0xCA.toByte(), 0xD2.toByte(), 0xD3.toByte(), 0xD4.toByte(), 0xD5.toByte(), 0xD6.toByte(), 0xD7.toByte(), 0xD8.toByte(), 0xD9.toByte(), 0xDA.toByte(),
            0xE2.toByte(), 0xE3.toByte(), 0xE4.toByte(), 0xE5.toByte(), 0xE6.toByte(), 0xE7.toByte(), 0xE8.toByte(), 0xE9.toByte(), 0xEA.toByte(), 0xF2.toByte(), 0xF3.toByte(), 0xF4.toByte(), 0xF5.toByte(), 0xF6.toByte(), 0xF7.toByte(), 0xF8.toByte(),
            0xF9.toByte(), 0xFA.toByte()
        )

        /** Injects standard MJPEG DHT table if missing before SOS (0xFF 0xDA), guaranteeing Android BitmapFactory decoding. */
        fun ensureMjpegHuffmanTable(raw: ByteArray): ByteArray? {
            if (raw.size < 32) return null
            // Find SOI (0xFF 0xD8)
            var soi = -1
            for (i in 0 until minOf(raw.size - 1, 64)) {
                if (raw[i] == 0xFF.toByte() && raw[i + 1] == 0xD8.toByte()) { soi = i; break }
            }
            if (soi < 0) return null
            var hasDht = false
            var sosPos = -1
            var i = soi + 2
            while (i + 3 < raw.size) {
                if (raw[i] != 0xFF.toByte()) { i++; continue }
                while (i < raw.size && raw[i] == 0xFF.toByte()) i++
                if (i >= raw.size) break
                val marker = raw[i].toInt() and 0xFF
                i++
                if (marker == 0xC4) { hasDht = true; break }
                if (marker == 0xDA) { sosPos = i - 2; break }
                if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || marker in 0xD0..0xD7) continue
                if (i + 1 >= raw.size) break
                val segLen = ((raw[i].toInt() and 0xFF) shl 8) or (raw[i + 1].toInt() and 0xFF)
                if (segLen < 2) break
                i += segLen
            }
            if (hasDht || sosPos < 0) {
                return if (soi == 0) raw else raw.copyOfRange(soi, raw.size)
            }
            val headLen = sosPos - soi
            val tailLen = raw.size - sosPos
            val out = ByteArray(headLen + MJPEG_DHT.size + tailLen)
            System.arraycopy(raw, soi, out, 0, headLen)
            System.arraycopy(MJPEG_DHT, 0, out, headLen, MJPEG_DHT.size)
            System.arraycopy(raw, sosPos, out, headLen + MJPEG_DHT.size, tailLen)
            return out
        }

        fun isUvcVideoDevice(device: UsbDevice): Boolean {
            if (device.vendorId == SonyA6400UsbController.SONY_VENDOR_ID &&
                device.productId == SonyA6400UsbController.A6400_PC_REMOTE_PRODUCT_ID) return false
            var hasControl = false
            var hasStream = false
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == USB_CLASS_VIDEO) {
                    if (iface.interfaceSubclass == USB_SUBCLASS_VIDEO_CONTROL) hasControl = true
                    if (iface.interfaceSubclass == USB_SUBCLASS_VIDEO_STREAMING) hasStream = true
                }
            }
            return hasControl && hasStream
        }
    }

    data class VideoMode(
        val formatIndex: Int,
        val frameIndex: Int,
        val isMjpeg: Boolean,
        val width: Int,
        val height: Int,
        val defaultInterval100ns: Int
    ) {
        val fps: Int get() = if (defaultInterval100ns > 0) (10_000_000 / defaultInterval100ns).coerceIn(1, 120) else 30
    }

    data class StreamAlt(
        val interfaceNum: Int,
        val altSetting: Int,
        val endpointAddr: Int,
        val isIsochronous: Boolean,
        val effectiveMaxPacketSize: Int
    )

    data class ParsedUvc(
        val vcInterfaceNum: Int,
        val vsInterfaceNum: Int,
        val uvcBcd: Int,
        val modes: List<VideoMode>,
        val alts: List<StreamAlt>
    )

    /** Pure-Kotlin USB descriptor parser for UVC 1.0/1.1/1.5 devices (unit-testable on JVM). */
    object UvcDescriptorParser {
        fun parse(raw: ByteArray): ParsedUvc? {
            if (raw.size < 16) return null
            var vcIface = -1
            var vsIface = -1
            var uvcBcd = 0x0100
            var curClass = -1
            var curSubClass = -1
            var curIfaceNum = -1
            var curAlt = 0

            var curFormatIndex = -1
            var curFormatIsMjpeg = false
            val modes = ArrayList<VideoMode>()
            val alts = ArrayList<StreamAlt>()

            var pos = 0
            while (pos + 2 <= raw.size) {
                val len = raw[pos].toInt() and 0xFF
                if (len < 2 || pos + len > raw.size) break
                val descType = raw[pos + 1].toInt() and 0xFF

                when (descType) {
                    0x04 -> { // INTERFACE descriptor
                        if (len >= 9) {
                            curIfaceNum = raw[pos + 2].toInt() and 0xFF
                            curAlt = raw[pos + 3].toInt() and 0xFF
                            curClass = raw[pos + 5].toInt() and 0xFF
                            curSubClass = raw[pos + 6].toInt() and 0xFF
                            if (curClass == USB_CLASS_VIDEO) {
                                if (curSubClass == USB_SUBCLASS_VIDEO_CONTROL && vcIface < 0) vcIface = curIfaceNum
                                if (curSubClass == USB_SUBCLASS_VIDEO_STREAMING && vsIface < 0) vsIface = curIfaceNum
                            }
                        }
                    }
                    0x24 -> { // CS_INTERFACE (Class-specific Video Control / Streaming)
                        if (curClass == USB_CLASS_VIDEO && len >= 4) {
                            val sub = raw[pos + 2].toInt() and 0xFF
                            if (curSubClass == USB_SUBCLASS_VIDEO_CONTROL && sub == 0x01 && len >= 5) {
                                uvcBcd = (raw[pos + 3].toInt() and 0xFF) or ((raw[pos + 4].toInt() and 0xFF) shl 8)
                            } else if (curSubClass == USB_SUBCLASS_VIDEO_STREAMING && curIfaceNum == vsIface) {
                                when (sub) {
                                    0x04 -> { // VS_FORMAT_UNCOMPRESSED (YUY2/NV12)
                                        curFormatIndex = raw[pos + 3].toInt() and 0xFF
                                        curFormatIsMjpeg = false
                                    }
                                    0x06 -> { // VS_FORMAT_MJPEG
                                        curFormatIndex = raw[pos + 3].toInt() and 0xFF
                                        curFormatIsMjpeg = true
                                    }
                                    0x05, 0x07 -> { // VS_FRAME_UNCOMPRESSED / VS_FRAME_MJPEG
                                        if (curFormatIndex > 0 && len >= 25) {
                                            val frameIdx = raw[pos + 3].toInt() and 0xFF
                                            val w = u16(raw, pos + 5)
                                            val h = u16(raw, pos + 7)
                                            val interval = i32(raw, pos + 21)
                                            if (w in 160..3840 && h in 120..2160) {
                                                modes += VideoMode(curFormatIndex, frameIdx, curFormatIsMjpeg, w, h, interval)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    0x05 -> { // ENDPOINT descriptor
                        if (curClass == USB_CLASS_VIDEO && curSubClass == USB_SUBCLASS_VIDEO_STREAMING &&
                            curIfaceNum == vsIface && len >= 7) {
                            val epAddr = raw[pos + 2].toInt() and 0xFF
                            val attrs = raw[pos + 3].toInt() and 0x03
                            val isIn = (epAddr and 0x80) != 0
                            if (isIn && (attrs == 1 || attrs == 2)) { // ISOCHRONOUS (1) or BULK (2)
                                val rawMaxPkt = u16(raw, pos + 4)
                                val baseSize = rawMaxPkt and 0x07FF
                                val mult = if (attrs == 1) (((rawMaxPkt ushr 11) and 0x03) + 1) else 1
                                val effSize = baseSize * mult
                                if (effSize > 0) {
                                    alts += StreamAlt(curIfaceNum, curAlt, epAddr, isIsochronous = (attrs == 1), effectiveMaxPacketSize = effSize)
                                }
                            }
                        }
                    }
                }
                pos += len
            }
            if (vsIface < 0 || modes.isEmpty() || alts.isEmpty()) return null
            return ParsedUvc(vcIface.coerceAtLeast(0), vsIface, uvcBcd, modes, alts)
        }

        fun selectBestMode(modes: List<VideoMode>, preferMjpeg: Boolean = true): VideoMode {
            val pool = if (preferMjpeg) modes.filter { it.isMjpeg }.ifEmpty { modes } else modes
            // Prefer 1920x1080 -> 1280x720 -> highest resolution <= 1920x1080 (with >= 24fps preferred).
            return pool.sortedWith(compareByDescending<VideoMode> {
                when {
                    it.width == 1920 && it.height == 1080 -> 4
                    it.width == 1280 && it.height == 720 -> 3
                    it.width <= 1920 && it.height <= 1080 -> 2
                    else -> 1
                }
            }.thenByDescending { if (it.fps in 24..60) 1 else 0 }
                .thenByDescending { it.width * it.height }
                .thenByDescending { it.fps }).first()
        }

        fun selectBestAlt(alts: List<StreamAlt>, requiredPayloadBytes: Int): StreamAlt {
            val bulk = alts.firstOrNull { !it.isIsochronous }
            if (bulk != null && alts.none { it.isIsochronous }) return bulk
            val isoAlts = alts.filter { it.isIsochronous }.sortedBy { it.effectiveMaxPacketSize }
            if (isoAlts.isEmpty()) return alts.first()
            return isoAlts.firstOrNull { it.effectiveMaxPacketSize >= requiredPayloadBytes } ?: isoAlts.last()
        }

        private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        private fun i32(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
    }

    private val appContext = context.applicationContext
    private val usb = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val stopFlag = AtomicBoolean(false)

    @Volatile private var connection: UsbDeviceConnection? = null
    @Volatile private var claimedInterfaces = emptyList<UsbInterface>()
    @Volatile private var streamThread: Thread? = null
    @Volatile private var nativeHandle: Long = 0L

    // Camera2 External fallback fields
    @Volatile private var extCamDevice: CameraDevice? = null
    @Volatile private var extCamSession: CameraCaptureSession? = null
    @Volatile private var extCamReader: ImageReader? = null
    @Volatile private var extCamThread: HandlerThread? = null

    @Volatile var connected = false
        private set
    @Volatile var status: String = "No HDMI capture device connected"
        private set
    @Volatile var deviceName: String = ""
        private set
    @Volatile var transportMode: String = ""
        private set
    @Volatile var videoWidth: Int = 1920
        private set
    @Volatile var videoHeight: Int = 1080
        private set
    @Volatile var liveViewFps: Float = 0f
        private set

    private var yuy2RgbScratch = IntArray(0)
    private var yuy2Bitmap: Bitmap? = null

    fun findUvcDevice(): UsbDevice? = usb.deviceList.values.firstOrNull { isUvcVideoDevice(it) }

    fun findExternalCamera2Id(): String? {
        return try {
            val cm = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL
            }
        } catch (_: Exception) { null }
    }

    fun hasPermission(device: UsbDevice): Boolean = usb.hasPermission(device)

    fun requestPermission(device: UsbDevice, pendingIntent: PendingIntent) {
        usb.requestPermission(device, pendingIntent)
    }

    /** Human-readable summary of all Sony + HDMI devices visible on the USB-C hub. */
    fun describeHubDevices(): String {
        val devs = usb.deviceList.values
        val hasSony = devs.any {
            it.vendorId == SonyA6400UsbController.SONY_VENDOR_ID &&
                it.productId == SonyA6400UsbController.A6400_PC_REMOTE_PRODUCT_ID
        }
        val uvc = findUvcDevice()
        val extCam = findExternalCamera2Id()
        return when {
            hasSony && uvc != null -> "Hub ready: Sony a6400 USB + HDMI Capture (${uvc.productName ?: "UVC"})"
            hasSony && extCam != null -> "Hub ready: Sony a6400 USB + HDMI External Camera"
            uvc != null -> "Hub ready: HDMI Capture (${uvc.productName ?: "UVC"})"
            extCam != null -> "Hub ready: HDMI External Camera"
            hasSony -> "Sony a6400 USB found (no HDMI capture dongle detected on hub)"
            else -> "No Sony USB or HDMI capture dongle found on the USB-C hub"
        }
    }

    /** Connect to an HDMI-to-USB UVC capture dongle directly over Android USB Host. */
    @Synchronized
    @Throws(IOException::class)
    fun connectUvc(device: UsbDevice, onFrame: (Bitmap) -> Unit) {
        close()
        if (!isUvcVideoDevice(device)) throw IOException("USB device is not a UVC HDMI capture card")
        val conn = usb.openDevice(device)
            ?: throw IOException("Android could not open HDMI capture device. Check USB permission.")
        connection = conn
        deviceName = device.productName?.takeIf { it.isNotBlank() } ?: "HDMI Capture"
        stopFlag.set(false)

        try {
            val raw = conn.rawDescriptors ?: throw IOException("Could not read USB video descriptors")
            val parsed = UvcDescriptorParser.parse(raw)
                ?: throw IOException("Unsupported HDMI capture descriptor format")

            // Claim VideoControl and VideoStreaming interfaces (alt 0 first).
            val claimed = ArrayList<UsbInterface>()
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.id == parsed.vcInterfaceNum || (iface.id == parsed.vsInterfaceNum && iface.alternateSetting == 0)) {
                    if (conn.claimInterface(iface, true)) claimed += iface
                }
            }
            claimedInterfaces = claimed

            val mode = UvcDescriptorParser.selectBestMode(parsed.modes, preferMjpeg = true)
            videoWidth = mode.width
            videoHeight = mode.height

            // UVC Probe + Commit negotiation (26 bytes for UVC 1.0, 34 bytes for UVC 1.1+)
            val probeLen = if (parsed.uvcBcd >= 0x0110) 34 else 26
            val probe = ByteArray(probeLen)
            val pb = ByteBuffer.wrap(probe).order(ByteOrder.LITTLE_ENDIAN)
            pb.putShort(0x0001) // bmHint: dwFrameInterval
            pb.put(mode.formatIndex.toByte())
            pb.put(mode.frameIndex.toByte())
            pb.putInt(mode.defaultInterval100ns)

            val setProbe = conn.controlTransfer(REQ_TYPE_CLASS_IFACE_OUT, UVC_SET_CUR, VS_PROBE_CONTROL, parsed.vsInterfaceNum, probe, probe.size, 1500)
            if (setProbe < 0) throw IOException("HDMI capture card rejected UVC probe (err=$setProbe)")

            val negotiated = ByteArray(probeLen)
            val getProbe = conn.controlTransfer(REQ_TYPE_CLASS_IFACE_IN, UVC_GET_CUR, VS_PROBE_CONTROL, parsed.vsInterfaceNum, negotiated, negotiated.size, 1500)
            val commitBuf = if (getProbe >= 26) negotiated else probe
            val nb = ByteBuffer.wrap(commitBuf).order(ByteOrder.LITTLE_ENDIAN)
            val maxFrameSize = if (getProbe >= 22) nb.getInt(18).coerceIn(65536, 4 * 1024 * 1024) else (mode.width * mode.height * 2)
            val maxPayloadSize = if (getProbe >= 26) nb.getInt(22).coerceIn(128, 3072) else 3072

            val setCommit = conn.controlTransfer(REQ_TYPE_CLASS_IFACE_OUT, UVC_SET_CUR, VS_COMMIT_CONTROL, parsed.vsInterfaceNum, commitBuf, commitBuf.size, 1500)
            if (setCommit < 0) throw IOException("HDMI capture card rejected UVC commit (err=$setCommit)")

            val chosenAlt = UvcDescriptorParser.selectBestAlt(parsed.alts, maxPayloadSize)

            // Switch VideoStreaming interface to the chosen alternate setting.
            var altSwitched = false
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.id == chosenAlt.interfaceNum && iface.alternateSetting == chosenAlt.altSetting) {
                    if (conn.setInterface(iface)) { altSwitched = true; break }
                }
            }
            if (!altSwitched && UvcIsoNative.isAvailable) {
                altSwitched = UvcIsoNative.nativeSetInterface(conn.fileDescriptor, chosenAlt.interfaceNum, chosenAlt.altSetting) == 0
            }
            if (!altSwitched && chosenAlt.altSetting != 0) {
                throw IOException("Could not activate HDMI USB bandwidth alt-setting ${chosenAlt.altSetting}")
            }

            connected = true
            transportMode = if (chosenAlt.isIsochronous) "HDMI ${mode.width}×${mode.height} · ISOC" else "HDMI ${mode.width}×${mode.height} · BULK"
            status = "Connected · $deviceName ($transportMode)"

            val fd = conn.fileDescriptor
            if (chosenAlt.isIsochronous) {
                if (!UvcIsoNative.isAvailable) {
                    throw IOException("Native UVC isochronous library not bundled in this build; rebuild APK via GitHub Actions.")
                }
                startIsoThread(fd, chosenAlt, mode, maxFrameSize, onFrame)
            } else {
                startBulkThread(conn, device, chosenAlt, mode, maxFrameSize, onFrame)
            }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    /** Fallback: open Android Camera2 LENS_FACING_EXTERNAL if the phone's OS exposes the HDMI dongle to Camera2. */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun connectExternalCamera2(cameraId: String, onFrame: (Bitmap) -> Unit) {
        close()
        stopFlag.set(false)
        deviceName = "HDMI External Camera"
        val cm = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val chars = cm.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        val chosen = sizes.sortedWith(compareByDescending<android.util.Size> {
            when {
                it.width == 1920 && it.height == 1080 -> 3
                it.width == 1280 && it.height == 720 -> 2
                it.width <= 1920 && it.height <= 1080 -> 1
                else -> 0
            }
        }.thenByDescending { it.width * it.height }).firstOrNull() ?: android.util.Size(1280, 720)
        videoWidth = chosen.width
        videoHeight = chosen.height

        val ht = HandlerThread("filtar-hdmi-cam2").also { it.start() }
        extCamThread = ht
        val h = Handler(ht.looper)
        val reader = ImageReader.newInstance(chosen.width, chosen.height, ImageFormat.YUV_420_888, 2)
        extCamReader = reader
        var frameCount = 0
        var rateStart = System.currentTimeMillis()
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                if (stopFlag.get()) return@setOnImageAvailableListener
                val bmp = yuv420ToBitmap(img)
                if (bmp != null) {
                    frameCount++
                    val now = System.currentTimeMillis()
                    if (now - rateStart >= 1500) {
                        liveViewFps = frameCount * 1000f / (now - rateStart)
                        frameCount = 0; rateStart = now
                    }
                    onFrame(bmp)
                }
            } finally { img.close() }
        }, h)

        cm.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                if (stopFlag.get()) { cam.close(); return }
                extCamDevice = cam
                try {
                    @Suppress("DEPRECATION")
                    cam.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (stopFlag.get()) return
                            extCamSession = session
                            val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(reader.surface) }
                            session.setRepeatingRequest(req.build(), null, h)
                            connected = true
                            transportMode = "HDMI ${chosen.width}×${chosen.height} · Cam2"
                            status = "Connected · $transportMode"
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            status = "HDMI External Camera session failed"
                            close()
                        }
                    }, h)
                } catch (_: Exception) { close() }
            }
            override fun onDisconnected(cam: CameraDevice) { close() }
            override fun onError(cam: CameraDevice, error: Int) { status = "HDMI External Camera error ($error)"; close() }
        }, h)
    }

    private fun startIsoThread(
        fd: Int,
        alt: StreamAlt,
        mode: VideoMode,
        maxFrameSize: Int,
        onFrame: (Bitmap) -> Unit
    ) {
        val hPtr = UvcIsoNative.nativeCreateHandle()
        nativeHandle = hPtr
        var frameCount = 0
        var rateStart = System.currentTimeMillis()

        streamThread = Thread({
            try {
                val cb = object : UvcIsoNative.FrameCallback {
                    override fun onFrame(frameBytes: ByteArray) {
                        if (stopFlag.get()) return
                        val bmp = decodeUvcPayload(frameBytes, mode) ?: return
                        frameCount++
                        val now = System.currentTimeMillis()
                        if (now - rateStart >= 1500) {
                            liveViewFps = frameCount * 1000f / (now - rateStart)
                            frameCount = 0
                            rateStart = now
                        }
                        onFrame(bmp)
                    }
                }
                val rc = UvcIsoNative.nativeRunIsoLoop(hPtr, fd, alt.endpointAddr, alt.effectiveMaxPacketSize, maxFrameSize, cb)
                if (!stopFlag.get() && rc < 0) {
                    status = "HDMI stream stopped (USB err $rc)"
                }
            } catch (e: Exception) {
                if (!stopFlag.get()) status = "HDMI stream error: ${e.message}"
            } finally {
                val ptr = nativeHandle
                nativeHandle = 0L
                if (ptr != 0L) try { UvcIsoNative.nativeDestroyHandle(ptr) } catch (_: Exception) {}
                if (!stopFlag.get()) {
                    connected = false
                    ExternalCameraFeed.onHdmiDisconnected()
                }
            }
        }, "filtar-hdmi-iso").apply { isDaemon = true; priority = Thread.NORM_PRIORITY + 1; start() }
    }

    private fun startBulkThread(
        conn: UsbDeviceConnection,
        device: UsbDevice,
        alt: StreamAlt,
        mode: VideoMode,
        maxFrameSize: Int,
        onFrame: (Bitmap) -> Unit
    ) {
        var bulkEp: android.hardware.usb.UsbEndpoint? = null
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.id == alt.interfaceNum && iface.alternateSetting == alt.altSetting) {
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.address == alt.endpointAddr && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        bulkEp = ep; break
                    }
                }
            }
        }
        val ep = bulkEp ?: throw IOException("HDMI bulk streaming endpoint not found")
        var frameCount = 0
        var rateStart = System.currentTimeMillis()

        streamThread = Thread({
            val xferBuf = ByteArray(16 * 1024)
            val frameOut = ByteArrayOutputStream(maxFrameSize.coerceAtMost(512 * 1024))
            var curFid = -1
            var dropFrame = false
            var consecutiveErrors = 0
            try {
                while (!stopFlag.get()) {
                    val read = conn.bulkTransfer(ep, xferBuf, xferBuf.size, 500)
                    if (read < 0) {
                        if (++consecutiveErrors > 10) break
                        continue
                    }
                    consecutiveErrors = 0
                    if (read < 2) continue
                    val hlen = xferBuf[0].toInt() and 0xFF
                    val bfh = xferBuf[1].toInt() and 0xFF
                    if (hlen in 2..read) {
                        val fid = bfh and 0x01
                        val eof = (bfh and 0x02) != 0
                        val err = (bfh and 0x40) != 0
                        if (err) { dropFrame = true; frameOut.reset(); continue }
                        if (curFid != -1 && fid != curFid) {
                            if (!dropFrame && frameOut.size() > 32) {
                                decodeUvcPayload(frameOut.toByteArray(), mode)?.let { bmp ->
                                    frameCount++
                                    val now = System.currentTimeMillis()
                                    if (now - rateStart >= 1500) { liveViewFps = frameCount * 1000f / (now - rateStart); frameCount = 0; rateStart = now }
                                    onFrame(bmp)
                                }
                            }
                            frameOut.reset(); dropFrame = false
                        }
                        curFid = fid
                        val payLen = read - hlen
                        if (payLen > 0 && !dropFrame) {
                            if (frameOut.size() + payLen <= maxFrameSize) frameOut.write(xferBuf, hlen, payLen)
                            else { dropFrame = true; frameOut.reset() }
                        }
                        if (eof) {
                            if (!dropFrame && frameOut.size() > 32) {
                                decodeUvcPayload(frameOut.toByteArray(), mode)?.let { bmp ->
                                    frameCount++
                                    val now = System.currentTimeMillis()
                                    if (now - rateStart >= 1500) { liveViewFps = frameCount * 1000f / (now - rateStart); frameCount = 0; rateStart = now }
                                    onFrame(bmp)
                                }
                            }
                            frameOut.reset(); dropFrame = false; curFid = -1
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                if (!stopFlag.get()) {
                    connected = false
                    ExternalCameraFeed.onHdmiDisconnected()
                }
            }
        }, "filtar-hdmi-bulk").apply { isDaemon = true; priority = Thread.NORM_PRIORITY + 1; start() }
    }

    private fun decodeUvcPayload(payload: ByteArray, mode: VideoMode): Bitmap? {
        return if (mode.isMjpeg) {
            val jpeg = ensureMjpegHuffmanTable(payload) ?: return null
            val bmp = try { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) } catch (_: Exception) { null }
            if (bmp != null) { videoWidth = bmp.width; videoHeight = bmp.height }
            bmp
        } else {
            decodeYuy2(payload, mode.width, mode.height)
        }
    }

    private fun decodeYuy2(yuy2: ByteArray, w: Int, h: Int): Bitmap? {
        val needed = w * h * 2
        if (yuy2.size < needed || w <= 0 || h <= 0) return null
        val n = w * h
        if (yuy2RgbScratch.size < n) yuy2RgbScratch = IntArray(n)
        var pi = 0
        var i = 0
        while (i + 3 < needed && pi + 1 < n) {
            val y0 = (yuy2[i].toInt() and 0xFF) - 16
            val u = (yuy2[i + 1].toInt() and 0xFF) - 128
            val y1 = (yuy2[i + 2].toInt() and 0xFF) - 16
            val v = (yuy2[i + 3].toInt() and 0xFF) - 128
            val c0 = 298 * y0.coerceAtLeast(0)
            val c1 = 298 * y1.coerceAtLeast(0)
            val rAdd = 409 * v + 128
            val gSub = -100 * u - 208 * v + 128
            val bAdd = 516 * u + 128
            yuy2RgbScratch[pi++] = (0xFF shl 24) or
                (((c0 + rAdd) shr 8).coerceIn(0, 255) shl 16) or
                (((c0 + gSub) shr 8).coerceIn(0, 255) shl 8) or
                ((c0 + bAdd) shr 8).coerceIn(0, 255)
            yuy2RgbScratch[pi++] = (0xFF shl 24) or
                (((c1 + rAdd) shr 8).coerceIn(0, 255) shl 16) or
                (((c1 + gSub) shr 8).coerceIn(0, 255) shl 8) or
                ((c1 + bAdd) shr 8).coerceIn(0, 255)
            i += 4
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(yuy2RgbScratch, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun yuv420ToBitmap(img: android.media.Image): Bitmap? {
        val w = img.width; val h = img.height
        val yBuf = img.planes[0].buffer; val uBuf = img.planes[1].buffer; val vBuf = img.planes[2].buffer
        val yRow = img.planes[0].rowStride; val uvRow = img.planes[1].rowStride; val uvPix = img.planes[1].pixelStride
        val n = w * h
        if (yuy2RgbScratch.size < n) yuy2RgbScratch = IntArray(n)
        for (y in 0 until h) {
            val yOff = y * yRow
            val uvOff = (y shr 1) * uvRow
            for (x in 0 until w) {
                val yv = (yBuf.get(yOff + x).toInt() and 0xFF) - 16
                val uvi = uvOff + (x shr 1) * uvPix
                val u = (uBuf.get(uvi).toInt() and 0xFF) - 128
                val v = (vBuf.get(uvi).toInt() and 0xFF) - 128
                val c = 298 * yv.coerceAtLeast(0)
                yuy2RgbScratch[y * w + x] = (0xFF shl 24) or
                    (((c + 409 * v + 128) shr 8).coerceIn(0, 255) shl 16) or
                    (((c - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255) shl 8) or
                    ((c + 516 * u + 128) shr 8).coerceIn(0, 255)
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(yuy2RgbScratch, 0, w, 0, 0, w, h)
        return bmp
    }

    @Synchronized
    fun close() {
        stopFlag.set(true)
        val ptr = nativeHandle
        if (ptr != 0L) try { UvcIsoNative.nativeStopHandle(ptr) } catch (_: Exception) {}
        try { streamThread?.join(350) } catch (_: Exception) {}
        streamThread = null

        try { extCamSession?.close() } catch (_: Exception) {}
        extCamSession = null
        try { extCamDevice?.close() } catch (_: Exception) {}
        extCamDevice = null
        try { extCamReader?.close() } catch (_: Exception) {}
        extCamReader = null
        try { extCamThread?.quitSafely() } catch (_: Exception) {}
        extCamThread = null

        val conn = connection
        connection = null
        for (iface in claimedInterfaces) {
            try { conn?.releaseInterface(iface) } catch (_: Exception) {}
        }
        claimedInterfaces = emptyList()
        try { conn?.close() } catch (_: Exception) {}

        connected = false
        liveViewFps = 0f
        transportMode = ""
        status = "HDMI disconnected"
        ExternalCameraFeed.onHdmiDisconnected()
    }
}
