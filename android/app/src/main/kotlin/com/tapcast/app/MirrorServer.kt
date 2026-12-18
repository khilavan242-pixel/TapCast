package com.tapcast.app

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Hands the live screen to the TV over HTTP: one endless MPEG-TS response (/live.ts) or an HLS
 * playlist with short segments (/live.m3u8, /s<n>.ts).
 */
class MirrorServer(private val hls: Boolean, private val segMs: Int, private val log: (String) -> Unit) {

    private class Client {
        val q = LinkedBlockingQueue<ByteArray>(700)
        @Volatile var started = false
        @Volatile var dead = false
    }

    private class Seg(val seq: Int, val seconds: Double, val data: ByteArray)

    private val socket = ServerSocket(0)
    val port: Int get() = socket.localPort
    @Volatile private var running = true
    private val clients = CopyOnWriteArrayList<Client>()
    @Volatile var sent = 0L
    @Volatile var requests = 0

    private val lock = Object()
    private val segs = ArrayList<Seg>()
    private var cur = ByteArrayOutputStream()
    private var curStart = 0L
    private var nextSeq = 0

    fun start() {
        thread(name = "mirror-accept", isDaemon = true) {
            while (running) {
                try {
                    val c = socket.accept()
                    thread(name = "mirror-client", isDaemon = true) { handle(c) }
                } catch (e: Exception) {
                    if (running) log("Server error: ${e.message}")
                }
            }
        }
    }

    fun stop() {
        running = false
        try {
            socket.close()
        } catch (e: Exception) {
            // already closed
        }
        for (c in clients) c.dead = true
        synchronized(lock) { lock.notifyAll() }
    }

    fun clientCount(): Int = clients.count { !it.dead }

    fun push(data: ByteArray, key: Boolean) {
        if (hls) pushHls(data, key) else pushTs(data, key)
    }

    private fun pushTs(data: ByteArray, key: Boolean) {
        for (c in clients) {
            if (c.dead) continue
            if (!c.started) {
                if (!key) continue
                c.started = true
            }
            if (!c.q.offer(data)) c.dead = true
        }
    }

    private fun pushHls(data: ByteArray, key: Boolean) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            if (key && cur.size() > 0 && now - curStart >= segMs) {
                segs.add(Seg(nextSeq++, (now - curStart) / 1000.0, cur.toByteArray()))
                while (segs.size > 6) segs.removeAt(0)
                cur = ByteArrayOutputStream()
                lock.notifyAll()
            }
            if (cur.size() == 0) {
                if (!key) return
                curStart = now
            }
            cur.write(data)
        }
    }

    private fun handle(s: Socket) {
        try {
            s.tcpNoDelay = true
            val input = s.getInputStream()
            val head = StringBuilder()
            var last = 0
            while (head.length < 8192) {
                val b = input.read()
                if (b < 0) break
                head.append(b.toChar())
                last = (last shl 8) or b
                if ((last and 0xFFFFFF) == 0x0A0D0A || (last and 0xFFFF) == 0x0A0A) break
            }
            val line = head.lineSequence().firstOrNull().orEmpty()
            val parts = line.split(' ')
            val method = parts.getOrNull(0) ?: ""
            val path = (parts.getOrNull(1) ?: "/").substringBefore('?')
            requests++
            log("TV asked: $method $path")
            val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            val head1 = method == "HEAD"
            when {
                path == "/live.ts" -> liveTs(out, head1)
                path == "/live.m3u8" && hls -> playlist(out, head1)
                path.startsWith("/s") && path.endsWith(".ts") && hls -> segment(out, path, head1)
                else -> status(out, "404 Not Found")
            }
            out.flush()
        } catch (e: Exception) {
            // the TV closed the connection
        } finally {
            try {
                s.close()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    private fun status(out: BufferedOutputStream, st: String) {
        out.write("HTTP/1.1 $st\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
    }

    private fun liveTs(out: BufferedOutputStream, headOnly: Boolean) {
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\nCache-Control: no-cache\r\n" +
                "Accept-Ranges: none\r\ntransferMode.dlna.org: Streaming\r\n" +
                "contentFeatures.dlna.org: DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n\r\n")
                .toByteArray(),
        )
        out.flush()
        if (headOnly) return
        val c = Client()
        clients.add(c)
        try {
            var idle = 0
            while (running && !c.dead) {
                val d = c.q.poll(1, TimeUnit.SECONDS)
                if (d == null) {
                    if (++idle > 120) break
                    continue
                }
                idle = 0
                out.write(d)
                sent += d.size
                if (c.q.isEmpty()) out.flush()
            }
        } finally {
            c.dead = true
            clients.remove(c)
            log("TV closed the stream")
        }
    }

    private fun playlist(out: BufferedOutputStream, headOnly: Boolean) {
        var list: List<Seg>
        synchronized(lock) {
            val end = System.currentTimeMillis() + 10000
            while (running && segs.size < 2 && System.currentTimeMillis() < end) lock.wait(500)
            list = ArrayList(segs)
        }
        if (list.isEmpty()) {
            status(out, "404 Not Found")
            return
        }
        val target = Math.ceil(list.maxOf { it.seconds }).toInt() + 1
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:$target\n#EXT-X-MEDIA-SEQUENCE:${list.first().seq}\n")
        for (s in list) sb.append("#EXTINF:${String.format(java.util.Locale.US, "%.3f", s.seconds)},\ns${s.seq}.ts\n")
        val body = sb.toString().toByteArray()
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray(),
        )
        if (!headOnly) out.write(body)
    }

    private fun segment(out: BufferedOutputStream, path: String, headOnly: Boolean) {
        val n = path.removePrefix("/s").removeSuffix(".ts").toIntOrNull()
        val seg = synchronized(lock) { segs.firstOrNull { it.seq == n } }
        if (seg == null) {
            status(out, "404 Not Found")
            return
        }
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: ${seg.data.size}\r\nConnection: close\r\n\r\n")
                .toByteArray(),
        )
        if (!headOnly) {
            out.write(seg.data)
            sent += seg.data.size
        }
    }
}
