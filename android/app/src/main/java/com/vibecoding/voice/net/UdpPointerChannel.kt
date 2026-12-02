package com.vibecoding.voice.net

import com.vibecoding.voice.model.MouseButtonAction
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Ultra-low-latency pointer transport for Touchpad & Gyro Air-Mouse:
 *  1. Leading-edge 0ms dispatch + 12ms (~83Hz) frame coalescer prevents 240Hz touch digitizers
 *     from flooding cellular/Tailscale DERP links while keeping 0ms onset latency.
 *  2. Sub-pixel residual accumulator preserves slow 1px precision aiming without truncation loss.
 *  3. Self-verifying 32-byte HMAC-SHA256 UDP fast channel directly to Mac's Tailscale IP:2001
 *     (bypasses TCP Nagle, TCP head-of-line blocking, and Tailscale Serve proxy hop), with
 *     automatic zero-downtime fallback to TCP_NODELAY WebSocket whenever UDP is unverified.
 */
class UdpPointerChannel(
    private val wsFallbackMove: (dx: Float, dy: Float) -> Unit,
    private val wsFallbackScroll: (dx: Int, dy: Int) -> Unit,
    private val wsFallbackButton: (button: MouseButtonAction) -> Unit,
    private val onUdpRttUpdated: (rttMs: Long) -> Unit = {}
) {
    companion object {
        private const val MIN_FRAME_INTERVAL_NS = 12_000_000L // ~83Hz max packet rate
        private const val UDP_LEASE_NS = 8_500_000_000L       // 8.5s PONG lease
        private const val PING_INTERVAL_MS = 3000L

        fun buttonCodeOf(action: MouseButtonAction): Int = when (action) {
            MouseButtonAction.LEFT_CLICK -> 1
            MouseButtonAction.DOUBLE_CLICK -> 2
            MouseButtonAction.RIGHT_CLICK -> 3
            MouseButtonAction.LEFT_DOWN -> 4
            MouseButtonAction.LEFT_UP -> 5
        }

        fun encodePacket(
            op: Int,
            btnCode: Int,
            clientNonce: Int,
            seq: Int,
            tsSec: Long,
            dx: Float,
            dy: Float,
            tokenBytes: ByteArray,
            cachedMac: Mac? = null
        ): ByteArray {
            val pkt = ByteArray(32)
            val bb = ByteBuffer.wrap(pkt)
            bb.put(0x56.toByte())
            bb.put(0x56.toByte())
            bb.put((op and 0xFF).toByte())
            bb.put((btnCode and 0xFF).toByte())
            bb.putInt(clientNonce)
            bb.putInt(seq)
            bb.putInt((tsSec and 0xFFFFFFFFL).toInt())
            bb.putFloat(dx)
            bb.putFloat(dy)

            val mac = cachedMac ?: Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(tokenBytes, "HmacSHA256"))
            }
            mac.reset()
            mac.update(pkt, 0, 24)
            val digest = mac.doFinal()
            System.arraycopy(digest, 0, pkt, 24, 8)
            return pkt
        }
    }

    private val closed = AtomicBoolean(false)
    private val clientNonce: Int = SecureRandom().nextInt().let { if (it == 0) 0x56494245 else it }
    private val seqGen = AtomicInteger(1)
    private val lastVerifiedAtNano = AtomicLong(0L)
    private val pingSentNanoBySeq = ConcurrentHashMap<Int, Long>()

    private val pointerExec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "vibe-pointer-fast").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }
    }

    private val accumLock = Any()
    private var accumMoveX = 0f
    private var accumMoveY = 0f
    private var accumScrollX = 0f
    private var accumScrollY = 0f
    private var flushScheduled = false
    private var lastFlushNano = 0L

    // Confined to pointerExec (except volatile reads for status)
    @Volatile private var targetHostStr: String = ""
    @Volatile private var targetPort: Int = 0
    @Volatile private var tokenStr: String = ""
    private var targetAddr: InetAddress? = null
    private var tokenBytes: ByteArray = ByteArray(0)
    private var cachedMac: Mac? = null
    private var udpSocket: DatagramSocket? = null
    private var pingFuture: ScheduledFuture<*>? = null

    val isUdpVerified: Boolean
        get() {
            val last = lastVerifiedAtNano.get()
            return last != 0L && (System.nanoTime() - last) <= UDP_LEASE_NS && udpSocket != null
        }

    fun configureTarget(host: String?, port: Int, token: String) {
        if (closed.get()) return
        val cleanHost = host?.trim().orEmpty()
        val cleanToken = token.trim()
        if (cleanHost == targetHostStr && port == targetPort && cleanToken == tokenStr && udpSocket != null) {
            return
        }
        targetHostStr = cleanHost
        targetPort = port
        tokenStr = cleanToken

        pointerExec.execute {
            if (closed.get()) return@execute
            teardownSocketOnExec()
            if (cleanHost.isEmpty() || port <= 0 || cleanToken.length < 32) {
                return@execute
            }
            try {
                val resolved = if (cleanHost.endsWith(".ts.net")) {
                    TailnetSmartDns.lookup(cleanHost).firstOrNull()
                } else {
                    InetAddress.getByName(cleanHost)
                } ?: return@execute

                val tb = cleanToken.toByteArray(Charsets.UTF_8)
                val mac = Mac.getInstance("HmacSHA256").apply {
                    init(SecretKeySpec(tb, "HmacSHA256"))
                }
                val sock = DatagramSocket()
                sock.trafficClass = 0x10 // IPTOS_LOWDELAY (DSCP CS2/EF hint)
                targetAddr = resolved
                tokenBytes = tb
                cachedMac = mac
                udpSocket = sock
                startReceiverThread(sock)

                sendPingOnExec()
                pingFuture = pointerExec.scheduleWithFixedDelay(
                    { sendPingOnExec() },
                    PING_INTERVAL_MS,
                    PING_INTERVAL_MS,
                    TimeUnit.MILLISECONDS
                )
            } catch (_: Exception) {
                teardownSocketOnExec()
            }
        }
    }

    fun clearTarget() {
        targetHostStr = ""
        targetPort = 0
        pointerExec.execute { teardownSocketOnExec() }
    }

    fun enqueueMove(dx: Float, dy: Float) {
        if (closed.get() || (dx == 0f && dy == 0f)) return
        scheduleAdaptiveFlush(addMoveX = dx, addMoveY = dy, addScrollX = 0, addScrollY = 0)
    }

    fun enqueueScroll(dx: Int, dy: Int) {
        if (closed.get() || (dx == 0 && dy == 0)) return
        scheduleAdaptiveFlush(addMoveX = 0f, addMoveY = 0f, addScrollX = dx, addScrollY = dy)
    }

    fun sendButton(button: MouseButtonAction) {
        if (closed.get()) return
        pointerExec.execute {
            // Always flush accumulated movement before clicking so click lands at exact target!
            flushOnExec(forceSubpixel = true)
            val addr = targetAddr
            val sock = udpSocket
            val mac = cachedMac
            if (isUdpVerified && addr != null && sock != null && mac != null && targetPort > 0) {
                val seq = seqGen.getAndIncrement()
                val pkt = encodePacket(
                    op = 3,
                    btnCode = buttonCodeOf(button),
                    clientNonce = clientNonce,
                    seq = seq,
                    tsSec = System.currentTimeMillis() / 1000L,
                    dx = 0f,
                    dy = 0f,
                    tokenBytes = tokenBytes,
                    cachedMac = mac
                )
                sendRawDatagram(sock, pkt, addr, targetPort)
                // Redundant same-seq datagram recovers 5G single-packet loss in 14ms instead of 500ms TCP RTO;
                // server's 24-packet sliding replay bitmap guarantees 0 duplicate clicks!
                pointerExec.schedule({ sendRawDatagram(sock, pkt, addr, targetPort) }, 14, TimeUnit.MILLISECONDS)
                if (button == MouseButtonAction.LEFT_UP) {
                    pointerExec.schedule({ sendRawDatagram(sock, pkt, addr, targetPort) }, 32, TimeUnit.MILLISECONDS)
                }
            } else {
                wsFallbackButton(button)
            }
        }
    }

    private fun scheduleAdaptiveFlush(addMoveX: Float, addMoveY: Float, addScrollX: Int, addScrollY: Int) {
        val delayNs: Long
        synchronized(accumLock) {
            accumMoveX += addMoveX
            accumMoveY += addMoveY
            accumScrollX += addScrollX
            accumScrollY += addScrollY
            if (flushScheduled) return
            flushScheduled = true
            val elapsed = System.nanoTime() - lastFlushNano
            delayNs = (MIN_FRAME_INTERVAL_NS - elapsed).coerceAtLeast(0L)
        }
        if (delayNs == 0L) {
            pointerExec.execute { flushOnExec(forceSubpixel = false) }
        } else {
            pointerExec.schedule({ flushOnExec(forceSubpixel = false) }, delayNs, TimeUnit.NANOSECONDS)
        }
    }

    private fun flushOnExec(forceSubpixel: Boolean) {
        val useUdp = isUdpVerified && targetAddr != null && udpSocket != null && cachedMac != null && targetPort > 0
        var moveX = 0f
        var moveY = 0f
        var scrollX = 0
        var scrollY = 0

        synchronized(accumLock) {
            flushScheduled = false
            lastFlushNano = System.nanoTime()

            if (useUdp) {
                val minThresh = if (forceSubpixel) 0.01f else 0.08f
                if (abs(accumMoveX) >= minThresh || abs(accumMoveY) >= minThresh) {
                    moveX = accumMoveX
                    moveY = accumMoveY
                    accumMoveX = 0f
                    accumMoveY = 0f
                }
            } else {
                // WS JSON rounds to 0.1px; preserve exact sub-pixel residual!
                val rx = (accumMoveX * 10f).roundToInt() / 10f
                val ry = (accumMoveY * 10f).roundToInt() / 10f
                if (rx != 0f || ry != 0f) {
                    moveX = rx
                    moveY = ry
                    accumMoveX -= rx
                    accumMoveY -= ry
                }
            }

            if (abs(accumScrollX) >= 1f || abs(accumScrollY) >= 1f) {
                scrollX = accumScrollX.roundToInt()
                scrollY = accumScrollY.roundToInt()
                accumScrollX -= scrollX
                accumScrollY -= scrollY
            }
        }

        val addr = targetAddr
        val sock = udpSocket
        val mac = cachedMac
        val nowSec = System.currentTimeMillis() / 1000L

        if (moveX != 0f || moveY != 0f) {
            if (useUdp && addr != null && sock != null && mac != null) {
                val seq = seqGen.getAndIncrement()
                if (pingSentNanoBySeq.size < 32) {
                    pingSentNanoBySeq[seq] = System.nanoTime()
                }
                val pkt = encodePacket(1, 0, clientNonce, seq, nowSec, moveX, moveY, tokenBytes, mac)
                sendRawDatagram(sock, pkt, addr, targetPort)
            } else {
                wsFallbackMove(moveX, moveY)
            }
        }

        if (scrollX != 0 || scrollY != 0) {
            if (useUdp && addr != null && sock != null && mac != null) {
                val seq = seqGen.getAndIncrement()
                val pkt = encodePacket(2, 0, clientNonce, seq, nowSec, scrollX.toFloat(), scrollY.toFloat(), tokenBytes, mac)
                sendRawDatagram(sock, pkt, addr, targetPort)
            } else {
                wsFallbackScroll(scrollX, scrollY)
            }
        }
    }

    private fun sendPingOnExec() {
        val addr = targetAddr ?: return
        val sock = udpSocket ?: return
        val mac = cachedMac ?: return
        if (targetPort <= 0) return

        val seq = seqGen.getAndIncrement()
        if (pingSentNanoBySeq.size > 32) pingSentNanoBySeq.clear()
        pingSentNanoBySeq[seq] = System.nanoTime()
        val pkt = encodePacket(
            op = 0,
            btnCode = 0,
            clientNonce = clientNonce,
            seq = seq,
            tsSec = System.currentTimeMillis() / 1000L,
            dx = 0f,
            dy = 0f,
            tokenBytes = tokenBytes,
            cachedMac = mac
        )
        sendRawDatagram(sock, pkt, addr, targetPort)
    }

    private fun sendRawDatagram(sock: DatagramSocket, pkt: ByteArray, addr: InetAddress, port: Int) {
        try {
            sock.send(DatagramPacket(pkt, pkt.size, addr, port))
        } catch (_: Exception) {}
    }

    private fun startReceiverThread(sock: DatagramSocket) {
        Thread({
            val buf = ByteArray(32)
            while (!sock.isClosed && !closed.get()) {
                try {
                    val dp = DatagramPacket(buf, buf.size)
                    sock.receive(dp)
                    if (dp.length >= 12 &&
                        buf[0] == 0x56.toByte() &&
                        buf[1] == 0x56.toByte() &&
                        (buf[2].toInt() and 0xFF) == 0x80
                    ) {
                        val bb = ByteBuffer.wrap(buf, 0, 12)
                        val echoedNonce = bb.getInt(4)
                        val echoedSeq = bb.getInt(8)
                        if (echoedNonce == clientNonce) {
                            val now = System.nanoTime()
                            lastVerifiedAtNano.set(now)
                            val sentAt = pingSentNanoBySeq.remove(echoedSeq)
                            if (sentAt != null) {
                                val rttMs = ((now - sentAt) / 1_000_000L).coerceAtLeast(1L)
                                onUdpRttUpdated(rttMs)
                            } else {
                                onUdpRttUpdated(-1L)
                            }
                        }
                    }
                } catch (_: Exception) {
                    if (sock.isClosed) break
                }
            }
        }, "vibe-pointer-udp-rx").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun teardownSocketOnExec() {
        lastVerifiedAtNano.set(0L)
        pingSentNanoBySeq.clear()
        pingFuture?.cancel(false)
        pingFuture = null
        udpSocket?.let {
            try { it.close() } catch (_: Exception) {}
        }
        udpSocket = null
        targetAddr = null
        cachedMac = null
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        pointerExec.execute { teardownSocketOnExec() }
        pointerExec.shutdown()
    }
}
