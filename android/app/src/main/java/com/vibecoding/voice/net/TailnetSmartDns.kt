package com.vibecoding.voice.net

import okhttp3.Dns
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves *.ts.net hostnames directly to their 100.x.y.z Tailscale CGNAT IP.
 *
 * When Tailscale Funnel (:443) is enabled on a host, public DNS resolves *.ts.net to Tailscale's
 * public Funnel ingress IP, which drops tailnet-only ports (like :8444). TailnetSmartDns queries
 * Tailscale's local MagicDNS (100.100.100.100:53) for 100.64.0.0/10 A-records while keeping
 * OkHttp's TLS 1.3 SNI and Let's Encrypt certificate verification 100% intact.
 */
object TailnetSmartDns : Dns {

    private val dynamicHints = ConcurrentHashMap<String, String>()

    fun registerHostHint(hostname: String, ip: String) {
        val h = hostname.trim().lowercase().trimEnd('.')
        val i = ip.trim()
        if (h.isNotEmpty() && i.isNotEmpty()) {
            dynamicHints[h] = i
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val cleanHost = hostname.trim().lowercase().trimEnd('.')
        if (cleanHost.endsWith(".ts.net")) {
            queryMagicDnsARecord(cleanHost)?.let { addr ->
                if (isTailscaleCgnat(addr)) {
                    return listOf(addr)
                }
            }
            dynamicHints[cleanHost]?.let { ipStr ->
                val addr = InetAddress.getByName(ipStr)
                if (isTailscaleCgnat(addr)) return listOf(addr)
            }
            val sys = Dns.SYSTEM.lookup(hostname)
            val tailnetOnly = sys.filter { isTailscaleCgnat(it) }
            if (tailnetOnly.isNotEmpty()) return tailnetOnly
            return sys
        }
        return Dns.SYSTEM.lookup(hostname)
    }

    internal fun isTailscaleCgnat(addr: InetAddress): Boolean {
        val b = addr.address
        if (b.size != 4) return false
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return b0 == 100 && (b1 in 64..127)
    }

    private fun queryMagicDnsARecord(hostname: String): InetAddress? {
        return try {
            val queryBytes = buildDnsAQuery(hostname)
            DatagramSocket().use { sock ->
                sock.soTimeout = 650
                val magicDns = InetAddress.getByAddress(byteArrayOf(100, 100, 100, 100))
                sock.send(DatagramPacket(queryBytes, queryBytes.size, magicDns, 53))
                val respBuf = ByteArray(512)
                val respPkt = DatagramPacket(respBuf, respBuf.size)
                sock.receive(respPkt)
                parseFirstARecord(respBuf, respPkt.length)
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun buildDnsAQuery(hostname: String): ByteArray {
        val out = ByteArrayOutputStream(64)
        out.write(byteArrayOf(0x56, 0x56, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        for (label in hostname.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)
        out.write(byteArrayOf(0x00, 0x01))
        out.write(byteArrayOf(0x00, 0x01))
        return out.toByteArray()
    }

    internal fun parseFirstARecord(buf: ByteArray, len: Int): InetAddress? {
        if (len < 12) return null
        val anCount = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
        if (anCount <= 0) return null

        var idx = 12
        while (idx < len) {
            val l = buf[idx].toInt() and 0xFF
            if (l == 0) {
                idx += 1
                break
            }
            if ((l and 0xC0) == 0xC0) {
                idx += 2
                break
            }
            idx += 1 + l
        }
        idx += 4

        for (a in 0 until anCount) {
            if (idx >= len) break
            while (idx < len) {
                val l = buf[idx].toInt() and 0xFF
                if (l == 0) {
                    idx += 1
                    break
                }
                if ((l and 0xC0) == 0xC0) {
                    idx += 2
                    break
                }
                idx += 1 + l
            }
            if (idx + 10 > len) break
            val rtype = ((buf[idx].toInt() and 0xFF) shl 8) or (buf[idx + 1].toInt() and 0xFF)
            val rdLength = ((buf[idx + 8].toInt() and 0xFF) shl 8) or (buf[idx + 9].toInt() and 0xFF)
            idx += 10
            if (idx + rdLength > len) break
            if (rtype == 1 && rdLength == 4) {
                val ip = buf.copyOfRange(idx, idx + 4)
                val addr = InetAddress.getByAddress(ip)
                if (isTailscaleCgnat(addr)) return addr
            }
            idx += rdLength
        }
        return null
    }
}
