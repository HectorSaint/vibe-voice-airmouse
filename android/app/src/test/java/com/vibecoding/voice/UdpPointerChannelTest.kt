package com.vibecoding.voice

import com.vibecoding.voice.model.MouseButtonAction
import com.vibecoding.voice.net.UdpPointerChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class UdpPointerChannelTest {

    private val testToken = "k".repeat(64)

    @Test
    fun `packet layout and truncated HMAC-SHA256 match Node server byte-for-byte`() {
        val pkt = UdpPointerChannel.encodePacket(
            op = 1,
            btnCode = 0,
            clientNonce = 0x11223344,
            seq = 42,
            tsSec = 1_700_000_000L,
            dx = 12.5f,
            dy = -3.25f,
            tokenBytes = testToken.toByteArray(Charsets.UTF_8)
        )
        assertEquals(32, pkt.size)
        assertEquals(0x56.toByte(), pkt[0])
        assertEquals(0x56.toByte(), pkt[1])
        assertEquals(1.toByte(), pkt[2])
        assertEquals(0.toByte(), pkt[3])

        val bb = ByteBuffer.wrap(pkt)
        assertEquals(0x11223344, bb.getInt(4))
        assertEquals(42, bb.getInt(8))
        assertEquals(1_700_000_000, bb.getInt(12))
        assertEquals(12.5f, bb.getFloat(16), 1e-4f)
        assertEquals(-3.25f, bb.getFloat(20), 1e-4f)

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(testToken.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val expected = mac.doFinal(pkt.copyOfRange(0, 24)).copyOfRange(0, 8)
        assertTrue(expected.contentEquals(pkt.copyOfRange(24, 32)))
    }

    @Test
    fun `UDP channel falls back to WS before PONG, switches to UDP after PONG, coalesces bursts, and preserves subpixel residuals`() {
        val serverSock = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val udpPort = serverSock.localPort
        val receivedUdpOps = CopyOnWriteArrayList<Triple<Int, Int, Pair<Float, Float>>>()
        val wsMoves = CopyOnWriteArrayList<Pair<Float, Float>>()
        val pongVerifiedLatch = CountDownLatch(1)
        val udpMoveAndClickLatch = CountDownLatch(2)

        val serverThread = Thread {
            val buf = ByteArray(64)
            while (!serverSock.isClosed) {
                try {
                    val dp = DatagramPacket(buf, buf.size)
                    serverSock.receive(dp)
                    if (dp.length == 32 && buf[0] == 0x56.toByte() && buf[1] == 0x56.toByte()) {
                        val bb = ByteBuffer.wrap(buf, 0, 32)
                        val op = buf[2].toInt() and 0xFF
                        val nonce = bb.getInt(4)
                        val seq = bb.getInt(8)
                        val dx = bb.getFloat(16)
                        val dy = bb.getFloat(20)
                        if (op == 0) {
                            val pong = ByteBuffer.allocate(12)
                                .put(0x56.toByte())
                                .put(0x56.toByte())
                                .put(0x80.toByte())
                                .put(0x00.toByte())
                                .putInt(nonce)
                                .putInt(seq)
                                .array()
                            serverSock.send(DatagramPacket(pong, pong.size, dp.address, dp.port))
                        } else {
                            receivedUdpOps.add(Triple(op, seq, dx to dy))
                            udpMoveAndClickLatch.countDown()
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        val channel = UdpPointerChannel(
            wsFallbackMove = { x, y -> wsMoves.add(x to y) },
            wsFallbackScroll = { _, _ -> },
            wsFallbackButton = { _ -> },
            onUdpRttUpdated = { _ -> pongVerifiedLatch.countDown() }
        )

        try {
            // 1. Before configureTarget, moves go through WS fallback with sub-pixel accumulation
            assertFalse(channel.isUdpVerified)
            channel.enqueueMove(0.04f, 0f) // sub-threshold micro-move accumulated
            Thread.sleep(20)
            channel.enqueueMove(0.08f, 0f) // total 0.12f crosses threshold -> emitted!
            Thread.sleep(25)
            assertTrue("WS fallback should emit combined sub-pixel move", wsMoves.isNotEmpty())

            // 2. Configure UDP target -> PING/PONG handshake turns isUdpVerified = true
            channel.configureTarget("127.0.0.1", udpPort, testToken)
            assertTrue("UDP PONG should arrive", pongVerifiedLatch.await(1500, TimeUnit.MILLISECONDS))
            assertTrue(channel.isUdpVerified)

            // 3. Rapid burst of moves + button click should coalesce and arrive over UDP in order
            channel.enqueueMove(5.5f, -2.0f)
            channel.enqueueMove(4.5f, 1.0f)
            channel.enqueueMove(2.0f, 3.0f)
            channel.sendButton(MouseButtonAction.LEFT_CLICK)

            assertTrue("UDP move + click should arrive", udpMoveAndClickLatch.await(1500, TimeUnit.MILLISECONDS))
            val movePackets = receivedUdpOps.filter { it.first == 1 }
            val btnPackets = receivedUdpOps.filter { it.first == 3 }
            assertTrue(movePackets.isNotEmpty())
            assertTrue(btnPackets.isNotEmpty())
            val totalDx = movePackets.sumOf { it.third.first.toDouble() }
            val totalDy = movePackets.sumOf { it.third.second.toDouble() }
            assertEquals(12.0, totalDx, 0.05)
            assertEquals(2.0, totalDy, 0.05)
            // Redundant button packets must reuse the exact same sequence number so server deduplicates!
            Thread.sleep(25)
            val distinctBtnSeqs = receivedUdpOps.filter { it.first == 3 }.map { it.second }.distinct()
            assertEquals(1, distinctBtnSeqs.size)
        } finally {
            channel.close()
            serverSock.close()
            serverThread.join(300)
        }
    }
}
