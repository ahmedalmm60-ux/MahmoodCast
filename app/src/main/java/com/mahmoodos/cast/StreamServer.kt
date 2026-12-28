package com.mahmoodos.cast

import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A tiny single-purpose HTTP server.
 *
 * It serves one URL path, "/stream.ts", by tailing a growing MPEG-TS file
 * that CaptureService writes to continuously (the same trick classic IPTV
 * "growing file" servers use). The renderer (our receiver's DLNA app)
 * connects, we send a plain HTTP header with no Content-Length, and then
 * we keep streaming bytes as MediaMuxer produces them.
 *
 * This is plain, standard HTTP — nothing proprietary, nothing encrypted.
 */
class StreamServer(private val tsFile: File, private val port: Int = 8080) {

    private val tag = "StreamServer"
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    @Volatile private var serverThread: Thread? = null

    fun start() {
        if (running.get()) return
        running.set(true)
        serverThread = Thread {
            try {
                serverSocket = ServerSocket(port)
                Log.i(tag, "Listening on port $port")
                while (running.get()) {
                    val client = serverSocket?.accept() ?: break
                    Thread { handleClient(client) }.start()
                }
            } catch (e: Exception) {
                if (running.get()) Log.e(tag, "Server loop error", e)
            }
        }
        serverThread?.isDaemon = true
        serverThread?.start()
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    fun streamUrlFor(localIp: String): String = "http://$localIp:$port/stream.ts"

    private fun handleClient(client: Socket) {
        Log.i(tag, "Client connected: ${client.inetAddress}")
        try {
            // Read (and ignore) the request line + headers, just to be polite.
            val input = client.getInputStream()
            val requestBuf = StringBuilder()
            val b = ByteArray(1)
            // Read until we see the blank line that ends an HTTP request.
            while (true) {
                val n = input.read(b)
                if (n <= 0) break
                requestBuf.append(b[0].toInt().toChar())
                if (requestBuf.endsWith("\r\n\r\n")) break
                if (requestBuf.length > 8192) break // safety cap
            }

            val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: video/mp2t\r\n" +
                    "Connection: close\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "\r\n"
            val output = client.getOutputStream()
            output.write(header.toByteArray(Charset.forName("UTF-8")))
            output.flush()

            // Wait for the muxer to have created the file.
            var waited = 0
            while (!tsFile.exists() && waited < 10_000) {
                Thread.sleep(100)
                waited += 100
            }

            RandomAccessFile(tsFile, "r").use { raf ->
                var position = 0L
                val chunk = ByteArray(64 * 1024)
                while (running.get() && !client.isClosed) {
                    val available = raf.length() - position
                    if (available <= 0) {
                        Thread.sleep(30)
                        continue
                    }
                    raf.seek(position)
                    val toRead = if (available > chunk.size) chunk.size else available.toInt()
                    val read = raf.read(chunk, 0, toRead)
                    if (read > 0) {
                        output.write(chunk, 0, read)
                        output.flush()
                        position += read
                    }
                }
            }
        } catch (e: Exception) {
            Log.i(tag, "Client disconnected (${e.message})")
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }
}
