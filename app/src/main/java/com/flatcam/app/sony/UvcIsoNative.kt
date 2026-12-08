package com.flatcam.app.sony

/** Native Linux usbdevfs Isochronous UVC transport (no root required; uses Android UsbDeviceConnection.fileDescriptor). */
object UvcIsoNative {
    interface FrameCallback {
        fun onFrame(frameBytes: ByteArray)
    }

    val isAvailable: Boolean = try {
        System.loadLibrary("filtar_uvc")
        true
    } catch (_: Throwable) {
        false
    }

    @JvmStatic external fun nativeCreateHandle(): Long
    @JvmStatic external fun nativeStopHandle(handlePtr: Long)
    @JvmStatic external fun nativeDestroyHandle(handlePtr: Long)
    @JvmStatic external fun nativeSetInterface(fd: Int, interfaceNum: Int, altSetting: Int): Int
    @JvmStatic external fun nativeRunIsoLoop(
        handlePtr: Long,
        fd: Int,
        endpointAddr: Int,
        packetSize: Int,
        maxFrameBytes: Int,
        callback: FrameCallback
    ): Int
}
