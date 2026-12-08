package com.filmtarget.filtarview

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

object Proto {
    const val FRAME = 1; const val STATE = 2; const val CMD = 3; const val HELLO = 4; const val OK = 5; const val DENY = 6; const val FRAME_META = 7
    const val FRAME_H264_CONFIG = 8; const val FRAME_H264 = 9
    const val FRAME_META_MAGIC = 0x46545231 // FTR1
    const val PORT = 8787; const val BEACON_PORT = 8788
    data class FrameMeta(val width: Int, val height: Int, val displayWidth: Int, val displayHeight: Int, val rotationDegrees: Int, val jpeg: ByteArray)
    fun parseFrameMeta(data: ByteArray): FrameMeta? {
        if (data.size < 25) return null
        val b = java.nio.ByteBuffer.wrap(data)
        if (b.int != FRAME_META_MAGIC) return null
        val w = b.int; val h = b.int; val displayW = b.int; val displayH = b.int; val rotation = b.int
        if (w !in 1..16384 || h !in 1..16384 || displayW !in 1..16384 || displayH !in 1..16384 || rotation !in setOf(0, 90, 180, 270)) return null
        return FrameMeta(w, h, displayW, displayH, rotation, data.copyOfRange(24, data.size))
    }
    val BT_UUID: UUID = UUID.fromString("7c1d2f10-5a3e-4b8f-9d11-46696c546172")
    fun write(out: DataOutputStream, type: Int, data: ByteArray) {
        synchronized(out) { out.writeByte(type); out.writeInt(data.size); out.write(data); out.flush() }
    }
    fun read(inp: DataInputStream, maxLen: Int = 6_100_000): Pair<Int, ByteArray> {
        val t = inp.readUnsignedByte(); val n = inp.readInt()
        if (n < 0 || n > maxLen) throw java.io.IOException("bad frame")
        val b = ByteArray(n); inp.readFully(b)
        return Pair(t, b)
    }
}

class Link(val din: DataInputStream, val dout: DataOutputStream, private val closer: () -> Unit, private val allowUdpVideo: Boolean = true) {
    @Volatile private var udpRx: UdpVideo.Receiver? = null
    @Volatile var udpVideoActive = false
        private set

    fun send(cmd: String) { Proto.write(dout, Proto.CMD, cmd.toByteArray()) }

    fun enableUdpVideo(
        sendCmd: (String) -> Unit = { send(it) },
        onFrame: (data: ByteArray, size: Int, keyFrame: Boolean) -> Unit
    ): Boolean {
        if (!allowUdpVideo) return false
        return try {
            val receiver = UdpVideo.Receiver(onFrame) { try { sendCmd("keyframe") } catch (_: Exception) {} }
            udpRx = receiver
            udpVideoActive = true
            sendCmd("cap video-udp-1 ${receiver.localPort}")
            true
        } catch (_: Exception) {
            udpRx?.close()
            udpRx = null
            udpVideoActive = false
            false
        }
    }

    fun fallbackToTcpVideo(sendCmd: (String) -> Unit = { send(it) }) {
        if (!udpVideoActive) return
        udpVideoActive = false
        // The legacy H.264 capability command also requests TCP from newer Pro builds.
        try { sendCmd("cap frame-h264-1") } catch (_: Exception) {}
        try { udpRx?.close() } catch (_: Exception) {}
        udpRx = null
    }

    fun close() {
        udpVideoActive = false
        try { udpRx?.close() } catch (_: Exception) {}
        udpRx = null
        try { closer() } catch (_: Exception) {}
    }
}

object Net {
    private fun handshake(s: java.io.InputStream, o: java.io.OutputStream, pin: String, allowUdpVideo: Boolean = true, close: () -> Unit): Link {
        try {
            val din = DataInputStream(BufferedInputStream(s, 32 * 1024))
            val dout = DataOutputStream(BufferedOutputStream(o, 32 * 1024))
            Proto.write(dout, Proto.HELLO, pin.toByteArray())
            val r = Proto.read(din, 100)
            if (r.first != Proto.OK) throw java.io.IOException("Wrong PIN")
            return Link(din, dout, close, allowUdpVideo)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    /** Blocking: call from a worker thread. */
    fun connectTcp(host: String, pin: String): Link {
        val s = Socket()
        try {
            try { s.receiveBufferSize = 64 * 1024 } catch (_: Exception) {}
            try { s.sendBufferSize = 64 * 1024 } catch (_: Exception) {}
            try { s.trafficClass = 0xB8 } catch (_: Exception) {}
            s.connect(InetSocketAddress(host, Proto.PORT), 4000)
            s.tcpNoDelay = true
            s.soTimeout = 5000
            val link = handshake(s.getInputStream(), s.getOutputStream(), pin) { try { s.close() } catch (_: Exception) {} }
            try { s.soTimeout = 0 } catch (_: Exception) {}
            return link
        } catch (t: Throwable) {
            try { s.close() } catch (_: Exception) {}
            throw t
        }
    }

    @SuppressLint("MissingPermission")
    fun connectBt(dev: BluetoothDevice, pin: String): Link {
        val s = dev.createRfcommSocketToServiceRecord(Proto.BT_UUID)
        try {
            s.connect()
            return handshake(s.inputStream, s.outputStream, pin, allowUdpVideo = false) { try { s.close() } catch (_: Exception) {} }
        } catch (t: Throwable) {
            try { s.close() } catch (_: Exception) {}
            throw t
        }
    }

    /** Listens for FilTarPro beacons on the local network. Returns a stopper. */
    fun discover(onFound: (name: String, ip: String) -> Unit): () -> Unit {
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val sockRef = java.util.concurrent.atomic.AtomicReference<DatagramSocket?>(null)
        Thread({
            var ds: DatagramSocket? = null
            try {
                ds = DatagramSocket(null)
                ds.reuseAddress = true
                ds.bind(InetSocketAddress(Proto.BEACON_PORT))
                sockRef.set(ds)
                if (!running.get()) { try { ds.close() } catch (_: Exception) {}; return@Thread }
                val buf = ByteArray(256)
                while (running.get()) {
                    val p = DatagramPacket(buf, buf.size)
                    ds.receive(p)
                    val t = String(p.data, 0, p.length).split('|')
                    if (t.size >= 2 && t[0] == "FILTAR") onFound(t[1], p.address.hostAddress ?: continue)
                }
            } catch (_: Exception) {
            } finally {
                try { ds?.close() } catch (_: Exception) {}
            }
        }, "filtar-discover").apply { isDaemon = true; start() }
        return { running.set(false); try { sockRef.getAndSet(null)?.close() } catch (_: Exception) {} }
    }
}
