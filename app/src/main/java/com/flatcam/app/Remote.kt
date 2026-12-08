package com.flatcam.app

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.Context
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object Proto {
    const val FRAME = 1; const val STATE = 2; const val CMD = 3; const val HELLO = 4; const val OK = 5; const val DENY = 6; const val FRAME_META = 7
    const val FRAME_H264_CONFIG = 8; const val FRAME_H264 = 9
    const val FRAME_META_MAGIC = 0x46545231 // FTR1
    const val PORT = 8787; const val BEACON_PORT = 8788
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

/**
 * FilTarPro side of the monitor link: accepts multiple simultaneous FilTarView (phone/tablet)
 * and FilTarframe (PC) monitors over Wi-Fi / hotspot (TCP/UDP) or Bluetooth (RFCOMM).
 */
class RemoteServer(
    private val ctx: Context,
    val pin: String,
    private val onCmd: (String) -> Unit,
    private val onChange: () -> Unit,
    private val onRequestKeyFrame: () -> Unit,
    private val onNetworkCongestion: () -> Unit
) {
    private inner class ClientSession(
        val out: DataOutputStream,
        @Volatile var desc: String,
        val viaBt: Boolean,
        val remoteAddr: InetAddress?,
        val closeFn: () -> Unit
    ) {
        @Volatile var active = true
        @Volatile var supportsFrameMetadata = false
        @Volatile var supportsH264 = false
        @Volatile var awaitingKeyFrame = true
        @Volatile var udpPort = 0
        val h264Queue = ArrayBlockingQueue<Pair<Int, ByteArray>>(2)
        val udpFrameQueue = ArrayBlockingQueue<Pair<ByteArray, Boolean>>(2)
        val h264WriterRunning = AtomicBoolean(false)
        val udpWriterRunning = AtomicBoolean(false)
        val pendingState = AtomicReference<String?>(null)
        val pendingTelemetry = AtomicReference<String?>(null)
        @Volatile var slowH264Writes = 0
        @Volatile var lastCongestionAt = 0L

        fun closeSession() {
            active = false
            h264Queue.clear()
            udpFrameQueue.clear()
            pendingState.set(null)
            pendingTelemetry.set(null)
            try { closeFn() } catch (_: Exception) {}
        }
    }

    private val clients = CopyOnWriteArrayList<ClientSession>()
    @Volatile var clientDesc: String? = null
        private set
    private val sending = AtomicBoolean(false)
    private val exec = Executors.newSingleThreadExecutor()
    // Keep control state off the video task queue and retain only each client's newest snapshot.
    private val stateExec = Executors.newSingleThreadExecutor()
    private val stateDrainScheduled = AtomicBoolean(false)
    @Volatile private var lastFullState: String? = null
    @Volatile private var running = false
    private var tcp: ServerSocket? = null
    private var btServer: BluetoothServerSocket? = null
    @Volatile var btOn = false
    @Volatile private var latestH264Config: ByteArray? = null
    private val udpSender = UdpVideo.Sender()

    fun hasClient() = clients.isNotEmpty()
    fun clientCount() = clients.size
    fun canSendFrame() = clients.any { it.active && !it.viaBt && !it.supportsH264 } && !sending.get()
    fun canSendH264() = clients.any { it.active && !it.viaBt && it.supportsH264 }
    fun lowBandwidth() = clients.isNotEmpty() && clients.all { it.viaBt }
    fun hasWifiClient() = clients.any { it.active && !it.viaBt }

    private fun refreshClientDesc() {
        val activeList = clients.filter { it.active }
        clientDesc = when {
            activeList.isEmpty() -> null
            activeList.size == 1 -> activeList[0].desc
            else -> "${activeList.size} monitors: " + activeList.joinToString(", ") { it.desc }
        }
    }

    fun disableH264ForCurrentClient() {
        for (c in clients) {
            c.supportsH264 = false
            c.udpPort = 0
            c.awaitingKeyFrame = true
            c.h264Queue.clear()
            c.udpFrameQueue.clear()
        }
    }

    fun start() {
        if (running) return
        running = true
        Thread {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(java.net.InetSocketAddress(Proto.PORT))
                tcp = s
                while (running) {
                    val c = s.accept()
                    c.tcpNoDelay = true
                    try { c.sendBufferSize = 64 * 1024 } catch (_: Exception) {}
                    try { c.receiveBufferSize = 64 * 1024 } catch (_: Exception) {}
                    try { c.trafficClass = 0xB8 } catch (_: Exception) {}
                    try { c.soTimeout = 5000 } catch (_: Exception) {}
                    val address = c.inetAddress
                    Thread {
                        serve(c.getInputStream(), c.getOutputStream(), "Wi-Fi ${address.hostAddress}", false, address,
                            onAuthed = { try { c.soTimeout = 0 } catch (_: Exception) {} }) { try { c.close() } catch (_: Exception) {} }
                    }.start()
                }
            } catch (_: Exception) {}
        }.start()
        Thread { beacon() }.start()
    }

    private fun beacon() {
        try {
            val ds = DatagramSocket(); ds.broadcast = true
            val msg = "FILTAR|${android.os.Build.MODEL}|${Proto.PORT}".toByteArray()
            while (running) {
                try {
                    try { ds.send(DatagramPacket(msg, msg.size, InetAddress.getByName("255.255.255.255"), Proto.BEACON_PORT)) } catch (_: Exception) {}
                    for (ni in NetworkInterface.getNetworkInterfaces()) {
                        if (!ni.isUp || ni.isLoopback) continue
                        for (ia in ni.interfaceAddresses) {
                            val b = ia.broadcast ?: continue
                            try { ds.send(DatagramPacket(msg, msg.size, b, Proto.BEACON_PORT)) } catch (_: Exception) {}
                        }
                    }
                } catch (_: Exception) {}
                Thread.sleep(1500)
            }
            ds.close()
        } catch (_: Exception) {}
    }

    @Suppress("MissingPermission")
    fun startBluetooth(): Boolean {
        if (btOn) return true
        val ad: BluetoothAdapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return false
        if (!ad.isEnabled) return false
        return try {
            val ss = ad.listenUsingRfcommWithServiceRecord("FilTarPro", Proto.BT_UUID)
            btServer = ss; btOn = true
            Thread {
                try { while (btOn) { val c = ss.accept(); Thread { serve(c.inputStream, c.outputStream, "Bluetooth ${c.remoteDevice?.name ?: ""}", true, null) { try { c.close() } catch (_: Exception) {} } }.start() } } catch (_: Exception) {}
                btOn = false
            }.start()
            true
        } catch (_: Exception) { false }
    }

    fun stopBluetooth() { btOn = false; try { btServer?.close() } catch (_: Exception) {}; btServer = null }

    private fun serve(i: InputStream, o: OutputStream, desc: String, bt: Boolean, remoteAddr: InetAddress?, onAuthed: () -> Unit = {}, close: () -> Unit) {
        val din = DataInputStream(java.io.BufferedInputStream(i, 32 * 1024))
        val dout = DataOutputStream(java.io.BufferedOutputStream(o, 32 * 1024))
        var session: ClientSession? = null
        try {
            val h = Proto.read(din, 200)
            if (h.first != Proto.HELLO || String(h.second) != pin) { Proto.write(dout, Proto.DENY, ByteArray(0)); close(); return }
            Proto.write(dout, Proto.OK, ByteArray(0))
            onAuthed()
            // Cap simultaneous monitors to MAX_CLIENTS (evict oldest if exceeded) so phone resources stay smooth.
            while (clients.size >= MAX_CLIENTS) {
                val oldest = clients.firstOrNull() ?: break
                clients.remove(oldest)
                oldest.closeSession()
            }
            val s = ClientSession(dout, desc, bt, remoteAddr, close)
            session = s
            clients.add(s)
            refreshClientDesc()
            // Immediately hydrate the newly connected monitor with the latest full UI state.
            lastFullState?.let {
                s.pendingState.set(it)
                scheduleStateDrain()
            }
            onChange()
            while (s.active) {
                val m = Proto.read(din, 100_000)
                if (m.first == Proto.CMD) {
                    val cmd = String(m.second)
                    if (cmd == "cap frame-meta-1") {
                        s.supportsFrameMetadata = true
                    } else if (cmd.startsWith("cap client-name ")) {
                        val name = cmd.removePrefix("cap client-name ").trim().take(28)
                        if (name.isNotEmpty()) {
                            val host = remoteAddr?.hostAddress
                            s.desc = if (host != null) "$name ($host)" else name
                            refreshClientDesc()
                            onChange()
                        }
                    } else if (cmd.startsWith("cap video-udp-1 ")) {
                        val port = cmd.removePrefix("cap video-udp-1 ").trim().toIntOrNull() ?: 0
                        if (!bt && remoteAddr != null && port in 1..65535) {
                            s.udpPort = port
                            s.supportsH264 = true
                            s.awaitingKeyFrame = true
                            s.udpFrameQueue.clear()
                            s.h264Queue.clear()
                            latestH264Config?.let { config -> try { Proto.write(dout, Proto.FRAME_H264_CONFIG, config) } catch (_: Exception) {} }
                            startUdpWriter(s)
                            onRequestKeyFrame()
                        }
                    } else if (cmd == "cap video-tcp-1" || cmd == "cap frame-h264-1") {
                        if (!bt) {
                            s.udpPort = 0
                            s.supportsH264 = true
                            s.awaitingKeyFrame = true
                            s.udpFrameQueue.clear()
                            s.h264Queue.clear()
                            latestH264Config?.let { s.h264Queue.offer(Proto.FRAME_H264_CONFIG to it) }
                            startH264Writer(s)
                            onRequestKeyFrame()
                        }
                    } else if (cmd == "keyframe") {
                        if (s.supportsH264 && !bt) {
                            s.awaitingKeyFrame = true
                            onRequestKeyFrame()
                        }
                    } else if (cmd == "state") {
                        lastFullState?.let {
                            s.pendingState.set(it)
                            scheduleStateDrain()
                        }
                        onCmd(cmd)
                    } else onCmd(cmd)
                }
            }
        } catch (_: Exception) {
        } finally {
            session?.let { s ->
                clients.remove(s)
                s.closeSession()
                refreshClientDesc()
                onChange()
            } ?: close()
        }
    }

    fun disconnect() {
        val snapshot = clients.toList()
        clients.clear()
        for (c in snapshot) c.closeSession()
        refreshClientDesc()
        onChange()
    }

    fun sendH264Config(width: Int, height: Int, csd0: ByteArray, csd1: ByteArray) {
        val packet = ByteArrayOutputStream(csd0.size + csd1.size + 16).also { bytes ->
            DataOutputStream(bytes).use { d -> d.writeInt(width); d.writeInt(height); d.writeInt(csd0.size); d.writeInt(csd1.size); d.write(csd0); d.write(csd1) }
        }.toByteArray()
        latestH264Config = packet
        var anySent = false
        for (c in clients) {
            if (!c.active || c.viaBt || !c.supportsH264) continue
            anySent = true
            c.awaitingKeyFrame = true
            if (c.udpPort > 0) {
                c.udpFrameQueue.clear()
                try { Proto.write(c.out, Proto.FRAME_H264_CONFIG, packet) } catch (_: Exception) {}
            } else {
                c.h264Queue.clear()
                c.h264Queue.offer(Proto.FRAME_H264_CONFIG to packet)
                startH264Writer(c)
            }
        }
        if (anySent) onRequestKeyFrame()
    }

    fun sendH264Frame(bytes: ByteArray, keyFrame: Boolean, ptsUs: Long) {
        if (bytes.isEmpty()) return
        var tcpPacket: ByteArray? = null
        var needKeyFrame = false
        var congested = false
        for (c in clients) {
            if (!c.active || c.viaBt || !c.supportsH264) continue
            if (c.awaitingKeyFrame && !keyFrame) continue
            val udpAddress = c.remoteAddr
            val udpPort = c.udpPort
            if (udpPort > 0 && udpAddress != null) {
                if (bytes.size > UdpVideo.MAX_FRAME_BYTES) {
                    c.awaitingKeyFrame = true
                    congested = true
                    needKeyFrame = true
                    continue
                }
                if (!c.udpFrameQueue.offer(bytes to keyFrame)) {
                    c.udpFrameQueue.clear()
                    c.awaitingKeyFrame = true
                    congested = true
                    needKeyFrame = true
                    if (!keyFrame || !c.udpFrameQueue.offer(bytes to true)) continue
                }
                if (keyFrame) c.awaitingKeyFrame = false
                startUdpWriter(c)
                continue
            }
            val packet = tcpPacket ?: ByteArrayOutputStream(bytes.size + 9).also { buffer ->
                DataOutputStream(buffer).use { d -> d.writeLong(ptsUs); d.writeByte(if (keyFrame) 1 else 0); d.write(bytes) }
            }.toByteArray().also { tcpPacket = it }
            if (!c.h264Queue.offer(Proto.FRAME_H264 to packet)) {
                c.h264Queue.clear()
                c.awaitingKeyFrame = true
                congested = true
                needKeyFrame = true
                if (!keyFrame || !c.h264Queue.offer(Proto.FRAME_H264 to packet)) continue
            }
            if (keyFrame) c.awaitingKeyFrame = false
            startH264Writer(c)
        }
        if (congested) onNetworkCongestion()
        if (needKeyFrame) onRequestKeyFrame()
    }

    private fun startUdpWriter(c: ClientSession) {
        if (!c.udpWriterRunning.compareAndSet(false, true)) return
        Thread({
            try {
                while (running && c.active) {
                    val address = c.remoteAddr ?: break
                    val port = c.udpPort
                    if (port !in 1..65535) break
                    val frame = c.udpFrameQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    if (c.active && port == c.udpPort) {
                        udpSender.send(address, port, frame.first, frame.second)
                    }
                }
            } catch (_: Exception) {
            } finally {
                c.udpWriterRunning.set(false)
                if (running && c.active && c.udpPort > 0 && c.udpFrameQueue.isNotEmpty()) startUdpWriter(c)
            }
        }, "filtar-udp-tx").apply {
            priority = Thread.NORM_PRIORITY + 1
            isDaemon = true
            start()
        }
    }

    private fun startH264Writer(c: ClientSession) {
        if (!c.h264WriterRunning.compareAndSet(false, true)) return
        Thread({
            try {
                while (running && c.active && c.supportsH264 && c.udpPort == 0) {
                    val packet = c.h264Queue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                    val writeStartedAt = System.nanoTime() / 1_000_000L
                    Proto.write(c.out, packet.first, packet.second)
                    if (packet.first == Proto.FRAME_H264) {
                        val writeMs = System.nanoTime() / 1_000_000L - writeStartedAt
                        c.slowH264Writes = if (writeMs >= SLOW_H264_WRITE_MS) c.slowH264Writes + 1 else 0
                        val now = System.nanoTime() / 1_000_000L
                        if (c.slowH264Writes >= SLOW_H264_WRITES_TO_BACK_OFF &&
                            now - c.lastCongestionAt >= CONGESTION_SIGNAL_INTERVAL_MS) {
                            c.slowH264Writes = 0
                            c.lastCongestionAt = now
                            onNetworkCongestion()
                        }
                    } else {
                        c.slowH264Writes = 0
                    }
                }
            } catch (_: Exception) {
            } finally {
                c.h264WriterRunning.set(false)
                if (running && c.active && c.supportsH264 && c.udpPort == 0 && c.h264Queue.isNotEmpty()) startH264Writer(c)
            }
        }, "filtar-h264-writer").apply {
            isDaemon = true
            start()
        }
    }

    fun sendState(s: String) {
        lastFullState = s
        if (clients.isEmpty()) return
        for (c in clients) {
            if (c.active) c.pendingState.set(s)
        }
        scheduleStateDrain()
    }

    /** Send small periodic telemetry (histogram / VU) without overwriting or delaying full state snapshots. */
    fun sendTelemetry(s: String) {
        if (clients.isEmpty()) return
        for (c in clients) {
            if (c.active) c.pendingTelemetry.set(s)
        }
        scheduleStateDrain()
    }

    private fun scheduleStateDrain() {
        if (!stateDrainScheduled.compareAndSet(false, true)) return
        try {
            stateExec.execute {
                try {
                    while (true) {
                        var any = false
                        for (c in clients) {
                            if (!c.active) continue
                            val next = c.pendingState.getAndSet(null) ?: c.pendingTelemetry.getAndSet(null) ?: continue
                            any = true
                            try { Proto.write(c.out, Proto.STATE, next.toByteArray()) } catch (_: Exception) {}
                        }
                        if (!any) break
                    }
                } finally {
                    stateDrainScheduled.set(false)
                    if (clients.any { it.active && (it.pendingState.get() != null || it.pendingTelemetry.get() != null) }) {
                        scheduleStateDrain()
                    }
                }
            }
        } catch (_: Exception) {
            stateDrainScheduled.set(false)
        }
    }

    /** Caller must check canSendFrame() first. Fans out JPEG to all connected non-H.264 Wi-Fi monitors. */
    fun sendFrame(bmp: Bitmap, rotationDegrees: Int = 0, displayWidth: Int = bmp.width, displayHeight: Int = bmp.height) {
        val targets = clients.filter { it.active && !it.viaBt && !it.supportsH264 }
        if (targets.isEmpty() || bmp.isRecycled) return
        if (!sending.compareAndSet(false, true)) return
        try {
            exec.execute {
                try {
                    if (bmp.isRecycled) return@execute
                    val b = bmp
                    val bo = ByteArrayOutputStream(48_000)
                    b.compress(Bitmap.CompressFormat.JPEG, 82, bo)
                    val jpeg = bo.toByteArray()
                    var metaPacket: ByteArray? = null
                    for (c in targets) {
                        if (!c.active || c.supportsH264) continue
                        try {
                            if (c.supportsFrameMetadata) {
                                val mp = metaPacket ?: ByteArrayOutputStream(jpeg.size + 24).also { packet ->
                                    DataOutputStream(packet).use { out ->
                                        out.writeInt(Proto.FRAME_META_MAGIC)
                                        out.writeInt(b.width)
                                        out.writeInt(b.height)
                                        out.writeInt(displayWidth)
                                        out.writeInt(displayHeight)
                                        out.writeInt(rotationDegrees.mod(360))
                                        out.write(jpeg)
                                    }
                                }.toByteArray().also { metaPacket = it }
                                Proto.write(c.out, Proto.FRAME_META, mp)
                            } else {
                                Proto.write(c.out, Proto.FRAME, jpeg)
                            }
                        } catch (_: Exception) {}
                    }
                } catch (_: Exception) {} finally { sending.set(false) }
            }
        } catch (_: Exception) {
            sending.set(false)
        }
    }

    fun close() { running = false; stopBluetooth(); try { tcp?.close() } catch (_: Exception) {}; disconnect(); udpSender.close(); exec.shutdown(); stateExec.shutdown() }

    companion object {
        private const val MAX_CLIENTS = 6
        private const val SLOW_H264_WRITE_MS = 100L
        private const val SLOW_H264_WRITES_TO_BACK_OFF = 2
        private const val CONGESTION_SIGNAL_INTERVAL_MS = 1_500L

        fun localIps(): List<String> {
            val l = ArrayList<String>()
            try {
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (a in ni.inetAddresses) { val h = a.hostAddress ?: continue; if (a is java.net.Inet4Address) l.add(h) }
                }
            } catch (_: Exception) {}
            return l
        }
    }
}
