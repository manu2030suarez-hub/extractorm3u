package com.xuper.inspector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.InetSocketAddress
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Explicit, loopback-only HTTP proxy for apps that honor Android's Wi-Fi proxy setting.
 * Plain HTTP requests expose their full URL. HTTPS CONNECT is tunneled unchanged;
 * only the CONNECT host is visible, never the encrypted path or body.
 */
class LocalHttpProxyService : Service() {
    private val running = AtomicBoolean(false)
    private val connections = Semaphore(32)
    @Volatile private var listener: ServerSocket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopProxy()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, notification())
        if (running.compareAndSet(false, true)) {
            Thread({ acceptLoop() }, "Xuper-HTTP-Proxy").start()
        }
        return START_STICKY
    }

    private fun acceptLoop() {
        try {
            val server = ServerSocket(PORT, 32, java.net.InetAddress.getByName("127.0.0.1"))
            listener = server
            ProxyCaptureStore.setActive(this, true)
            ProxyCaptureStore.add(this, "INFO", "Proxy HTTP local activo en 127.0.0.1:$PORT. Configura el proxy Wi-Fi manual del teléfono.")
            while (running.get()) {
                val client = server.accept()
                if (!connections.tryAcquire()) {
                    try { client.close() } catch (_: Exception) {}
                    continue
                }
                Thread({ try { handle(client) } finally { connections.release() } }, "Xuper-Proxy-Client").start()
            }
        } catch (e: Exception) {
            if (running.get()) ProxyCaptureStore.add(this, "ERROR", "Proxy detenido: ${e.message}")
        } finally {
            ProxyCaptureStore.setActive(this, false)
            stopSelf()
        }
    }

    private fun handle(client: Socket) {
        client.use { incoming ->
            incoming.soTimeout = 20000
            val input = BufferedInputStream(incoming.getInputStream())
            val headerBytes = readHeader(input) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val request = lines.firstOrNull()?.split(" ", limit = 3) ?: return
            if (request.size < 2) return
            val method = request[0].uppercase()
            val target = request[1]
            if (method == "CONNECT") {
                tunnelConnect(incoming, target)
                return
            }
            try {
                val uri = URI(target)
                val host = uri.host ?: headerValue(lines, "Host") ?: return
                val port = if (uri.port > 0) uri.port else 80
                val path = (uri.rawPath?.takeIf { it.isNotBlank() } ?: "/") +
                    (uri.rawQuery?.let { "?$it" } ?: "")
                val fullUrl = if (uri.scheme != null) uri.toASCIIString() else "http://$host$path"
                ProxyCaptureStore.add(this, "HTTP", "$method $fullUrl")
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
                Socket().use { upstream ->
                    upstream.connect(InetSocketAddress(host, port), 10000)
                    upstream.soTimeout = 20000
                    val out = upstream.getOutputStream()
                    out.write("$method $path ${request.getOrElse(2) { "HTTP/1.1" }}\r\n".toByteArray(Charsets.ISO_8859_1))
                    lines.drop(1).filter { it.isNotBlank() &&
                        !it.startsWith("Proxy-Connection:", true) &&
                        !it.startsWith("Proxy-Authorization:", true) &&
                        !it.startsWith("Connection:", true)
                    }.forEach { out.write((it + "\r\n").toByteArray(Charsets.ISO_8859_1)) }
                    out.write("Connection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    val transferEncoding = headerValue(lines, "Transfer-Encoding").orEmpty()
                    if (transferEncoding.contains("chunked", true)) copyChunked(input, out)
                    else {
                        val contentLength = headerValue(lines, "Content-Length")?.toLongOrNull() ?: 0L
                        copyExactly(input, out, contentLength)
                    }
                    out.flush()
                    val responseInput = BufferedInputStream(upstream.getInputStream())
                    val responseHeader = readHeader(responseInput)
                    if (responseHeader != null) {
                        val responseLines = String(responseHeader, Charsets.ISO_8859_1).split("\r\n")
                        val status = responseLines.firstOrNull().orEmpty()
                        val contentType = headerValue(responseLines, "Content-Type").orEmpty()
                        val contentLength = headerValue(responseLines, "Content-Length").orEmpty()
                        ProxyCaptureStore.add(this, "HTTP_META", "$status · content-type=$contentType · content-length=$contentLength")
                        incoming.getOutputStream().write(responseHeader)
                        responseInput.copyTo(incoming.getOutputStream())
                    }
                }
            } catch (e: Exception) {
                ProxyCaptureStore.add(this, "ERROR", "No se pudo reenviar $method: ${e.message}")
            }
        }
    }

    private fun tunnelConnect(client: Socket, authority: String) {
        val parts = authority.substringAfterLast("@").split(":", limit = 2)
        val host = parts[0]
        val port = parts.getOrNull(1)?.toIntOrNull() ?: 443
        try {
            ProxyCaptureStore.add(this, "HTTPS", "CONNECT $host:$port · contenido cifrado; ruta completa no visible")
            Socket().use { upstream ->
                upstream.connect(InetSocketAddress(host, port), 10000)
                upstream.soTimeout = 20000
                client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                client.getOutputStream().flush()
                val a = Thread({ try { client.getInputStream().copyTo(upstream.getOutputStream()) } catch (_: Exception) {} }, "Xuper-Tunnel-Up")
                val b = Thread({ try { upstream.getInputStream().copyTo(client.getOutputStream()) } catch (_: Exception) {} }, "Xuper-Tunnel-Down")
                a.start(); b.start()
                a.join(); b.join()
            }
        } catch (e: Exception) {
            ProxyCaptureStore.add(this, "ERROR", "No se pudo abrir túnel HTTPS para $host:$port: ${e.message}")
        }
    }

    private fun readHeader(input: BufferedInputStream): ByteArray? {
        val bytes = java.io.ByteArrayOutputStream()
        var matched = 0
        while (bytes.size() < 65536) {
            val value = input.read()
            if (value < 0) return null
            bytes.write(value)
            matched = when {
                matched == 0 && value == 13 -> 1
                matched == 1 && value == 10 -> 2
                matched == 2 && value == 13 -> 3
                matched == 3 && value == 10 -> 4
                value == 13 -> 1
                else -> 0
            }
            if (matched == 4) return bytes.toByteArray()
        }
        return null
    }

    private fun headerValue(lines: List<String>, name: String): String? =
        lines.firstOrNull { it.startsWith("$name:", true) }?.substringAfter(":")?.trim()

    private fun copyExactly(input: java.io.InputStream, output: java.io.OutputStream, length: Long) {
        var remaining = length
        val buffer = ByteArray(8192)
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) break
            output.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun copyChunked(input: BufferedInputStream, output: java.io.OutputStream) {
        while (true) {
            val sizeLine = readAsciiLine(input) ?: return
            output.write((sizeLine + "\r\n").toByteArray(Charsets.ISO_8859_1))
            val size = sizeLine.substringBefore(";").trim().toLongOrNull(16) ?: return
            if (size == 0L) {
                while (true) {
                    val trailer = readAsciiLine(input) ?: return
                    output.write((trailer + "\r\n").toByteArray(Charsets.ISO_8859_1))
                    if (trailer.isEmpty()) return
                }
            }
            copyExactly(input, output, size)
            val cr = input.read()
            val lf = input.read()
            if (cr >= 0) output.write(cr)
            if (lf >= 0) output.write(lf)
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val line = java.io.ByteArrayOutputStream()
        var previous = -1
        while (line.size() < 8192) {
            val value = input.read()
            if (value < 0) return if (line.size() == 0) null else String(line.toByteArray(), Charsets.ISO_8859_1)
            if (previous == 13 && value == 10) {
                val bytes = line.toByteArray()
                return String(if (bytes.isNotEmpty()) bytes.copyOf(bytes.size - 1) else bytes, Charsets.ISO_8859_1)
            }
            line.write(value)
            previous = value
        }
        return null
    }

    private fun notification(): Notification {
        val channel = "xuper_http_proxy"
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "Proxy HTTP local", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return NotificationCompat.Builder(this, channel)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Xuper Inspector")
            .setContentText("Capturando · ${ProxyCaptureStore.countHttp(this)} URLs completas")
            .setOngoing(true)
            .build()
    }

    private fun stopProxy() {
        running.set(false)
        try { listener?.close() } catch (_: Exception) {}
        listener = null
        ProxyCaptureStore.setActive(this, false)
        ProxyCaptureStore.add(this, "INFO", "Proxy HTTP detenido")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running.set(false)
        try { listener?.close() } catch (_: Exception) {}
        ProxyCaptureStore.setActive(this, false)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.xuper.inspector.START_HTTP_PROXY"
        const val ACTION_STOP = "com.xuper.inspector.STOP_HTTP_PROXY"
        const val PORT = 8888
        private const val NOTIFICATION_ID = 772
    }
}

object ProxyCaptureStore {
    private const val LOG = "proxy-capture.jsonl"
    private const val PREFS = "proxy_capture_state"
    private const val KEY_ACTIVE = "active"

    fun setActive(context: android.content.Context, value: Boolean) {
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putBoolean(KEY_ACTIVE, value).apply()
    }
    fun isActive(context: android.content.Context): Boolean =
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getBoolean(KEY_ACTIVE, false)

    @Synchronized fun add(context: android.content.Context, type: String, detail: String) {
        val line = org.json.JSONObject().put("time", System.currentTimeMillis())
            .put("type", type).put("detail", detail).toString() + "\n"
        try { FileOutputStream(File(context.filesDir, LOG), true).bufferedWriter().use { it.write(line) } } catch (_: Exception) {}
    }
    fun read(context: android.content.Context): String =
        try { File(context.filesDir, LOG).takeIf { it.exists() }?.readText().orEmpty() } catch (_: Exception) { "" }

    fun countHttp(context: android.content.Context): Int =
        read(context).lineSequence().count { it.contains("\"type\":\"HTTP\"") }
    @Synchronized fun clear(context: android.content.Context) { File(context.filesDir, LOG).delete() }
}
