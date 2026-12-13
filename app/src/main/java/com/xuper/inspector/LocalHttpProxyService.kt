package com.xuper.inspector

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class LocalHttpProxyService : Service() {

    companion object {
        const val ACTION_START = "com.xuper.inspector.proxy.START"
        const val ACTION_STOP = "com.xuper.inspector.proxy.STOP"
        private const val PORT = 8888
        private const val NOTIF_ID = 4242
        private const val CHANNEL = "xuper_proxy"
        private const val MAX_BODY = 2 * 1024 * 1024
    }

    @Volatile private var running = false
    private var server: ServerSocket? = null
    private var thread: Thread? = null
    private val slots = Semaphore(32)
    private val pool = Executors.newFixedThreadPool(8)
    private val captured = AtomicInteger(0)
    private val segments = ConcurrentHashMap<String, Int>()

    private val segmentRegex = Regex("\\.(ts|m4s|aac|mp4|mp3|key)(\\?|$)", RegexOption.IGNORE_CASE)

    private val trustAll: SSLSocketFactory by lazy {
        val manager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        SSLContext.getInstance("TLS")
            .apply { init(null, arrayOf<TrustManager>(manager), SecureRandom()) }
            .socketFactory
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Proxy de captura", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopProxy()
            return START_NOT_STICKY
        }
        startProxy()
        return START_STICKY
    }

    private fun startProxy() {
        if (running) return
        running = true
        ProxyCaptureStore.setActive(this, true)
        startForegroundCompat(buildNotification(0))
        thread = Thread {
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress("127.0.0.1", PORT))
                server = socket
                while (running) {
                    val client = socket.accept()
                    if (!slots.tryAcquire()) {
                        runCatching { client.close() }
                        continue
                    }
                    pool.execute {
                        try {
                            handle(client)
                        } catch (_: Exception) {
                        } finally {
                            slots.release()
                        }
                    }
                }
            } catch (_: IOException) {
            } finally {
                runCatching { server?.close() }
            }
        }.apply { start() }
        log("INFO", "Proxy MITM escuchando en 127.0.0.1:$PORT")
    }

    private fun stopProxy() {
        running = false
        runCatching { server?.close() }
        server = null
        thread?.interrupt()
        thread = null
        ProxyCaptureStore.setActive(this, false)
        ProxyCaptureStore.append(this, "INFO", "Proxy detenido")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun handle(client: Socket) {
        client.soTimeout = 20_000
        var upstream: Socket? = null
        try {
            val clientIn = BufferedInputStream(client.getInputStream())
            val requestLine = readLine(clientIn) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 3) return
            val method = parts[0]
            val target = parts[1]

            if (method.equals("CONNECT", true)) {
                val host = target.substringBefore(':')
                val port = target.substringAfter(':', "443").toIntOrNull() ?: 443
                log("CONNECT", "$host:$port")
                upstream = connect(host, port)
                if (upstream == null) {
                    client.getOutputStream().apply {
                        write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray())
                        flush()
                    }
                    return
                }
                val clientOut = BufferedOutputStream(client.getOutputStream())
                clientOut.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                clientOut.flush()
                val prefix = peekClientHello(clientIn) ?: ByteArray(0)
                val sni = parseSni(prefix)
                if (sni != null && port == 443) {
                    decrypt(client, clientIn, prefix, upstream, sni, clientOut)
                } else {
                    tunnel(clientIn, prefix, upstream, clientOut)
                }
            } else {
                plainHttp(client, clientIn, method, target, requestLine)
            }
        } finally {
            runCatching { client.close() }
            runCatching { upstream?.close() }
        }
    }

    private fun decrypt(
        client: Socket,
        clientIn: InputStream,
        prefix: ByteArray,
        upstream: Socket,
        sni: String,
        clientOut: OutputStream
    ) {
        val serverTls = try {
            val wrapper = PrefixedSocket(client, clientIn, prefix)
            (CaStore.leafFactory(this, sni).createSocket(wrapper, sni, 443, true) as SSLSocket).apply {
                useClientMode = false
                startHandshake()
            }
        } catch (e: Exception) {
            log("PINNING", "$sni rechazó el certificado de Xuper (${e.javaClass.simpleName}). Passthrough.")
            tunnel(clientIn, prefix, upstream, clientOut)
            return
        }
        log("INFO", "TLS descifrado con $sni")
        val tlsIn = BufferedInputStream(serverTls.getInputStream())
        val tlsOut = serverTls.getOutputStream()
        val upstreamTls = (trustAll.createSocket(upstream, sni, 443, true) as SSLSocket).apply {
            startHandshake()
        }
        val upIn = BufferedInputStream(upstreamTls.getInputStream())
        val upOut = upstreamTls.getOutputStream()

        while (true) {
            val requestLine = readLine(tlsIn) ?: break
            if (requestLine.isBlank()) continue
            val parts = requestLine.split(' ')
            if (parts.size < 3) break
            val path = parts[1]
            val headers = mutableListOf<String>()
            var contentLength = 0
            while (true) {
                val header = readLine(tlsIn) ?: break
                if (header.isEmpty()) break
                headers += header
                if (header.startsWith("Content-Length:", true)) {
                    contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }
            val url = if (path.startsWith("http", true)) path else "https://$sni$path"
            logUrl(parts[0], url, sni)

            upOut.write((requestLine + "\r\n").toByteArray())
            headers.forEach { upOut.write((it + "\r\n").toByteArray()) }
            upOut.write("\r\n".toByteArray())
            if (contentLength > 0) {
                val body = ByteArray(contentLength)
                readFully(tlsIn, body)
                upOut.write(body)
            }
            upOut.flush()

            val statusLine = readLine(upIn) ?: break
            val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            val responseHeaders = mutableListOf<String>()
            var length = -1L
            var chunked = false
            var contentType = ""
            var encoding = ""
            var close = false
            while (true) {
                val header = readLine(upIn) ?: break
                if (header.isEmpty()) break
                responseHeaders += header
                val lower = header.lowercase()
                if (lower.startsWith("content-length:")) {
                    length = header.substringAfter(':').trim().toLongOrNull() ?: -1L
                }
                if (lower.startsWith("content-type:")) contentType = header.substringAfter(':').trim()
                if (lower.startsWith("content-encoding:")) encoding = header.substringAfter(':').trim()
                if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) chunked = true
                if (lower.startsWith("connection:") && lower.contains("close")) close = true
            }
            log("HTTP_META", "$status · $contentType · ${if (length >= 0) "$length bytes" else "sin longitud"}")

            tlsOut.write((statusLine + "\r\n").toByteArray())
            responseHeaders.forEach { tlsOut.write((it + "\r\n").toByteArray()) }
            tlsOut.write("\r\n".toByteArray())
            tlsOut.flush()

            val capture = wantsBody(contentType, path)
            val sink = if (capture) ByteArrayOutputStream() else null
            val buffer = ByteArray(8192)
            if (chunked) {
                while (true) {
                    val sizeLine = readLine(upIn) ?: break
                    val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                    if (size == 0) {
                        readLine(upIn)
                        break
                    }
                    var left = size
                    while (left > 0) {
                        val read = upIn.read(buffer, 0, minOf(buffer.size, left))
                        if (read < 0) break
                        tlsOut.write(buffer, 0, read)
                        if (sink != null && sink.size() < MAX_BODY) sink.write(buffer, 0, read)
                        left -= read
                    }
                    tlsOut.write("\r\n".toByteArray())
                    readLine(upIn)
                }
            } else if (length >= 0) {
                var left = length
                while (left > 0) {
                    val read = upIn.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                    if (read < 0) break
                    tlsOut.write(buffer, 0, read)
                    if (sink != null && sink.size() < MAX_BODY) sink.write(buffer, 0, read)
                    left -= read
                }
            } else {
                while (true) {
                    val read = upIn.read(buffer)
                    if (read < 0) break
                    tlsOut.write(buffer, 0, read)
                    if (sink != null && sink.size() < MAX_BODY) sink.write(buffer, 0, read)
                }
            }
            tlsOut.flush()
            emitBody(sink, encoding)
            if (close) break
        }
        runCatching { upstreamTls.close() }
    }

    private fun plainHttp(
        client: Socket,
        clientIn: BufferedInputStream,
        method: String,
        target: String,
        requestLine: String
    ) {
        val url = if (target.startsWith("http", true)) target else "http://$target"
        val host = target.substringAfter("://", target).substringBefore('/').substringBefore(':')
        val port = target.substringAfter("://", target).substringBefore('/').substringAfter(':', "80")
            .toIntOrNull() ?: 80
        logUrl(method, url, host)
        val upstream = connect(host, port) ?: run {
            client.getOutputStream().apply {
                write("HTTP/1.1 502 Bad Gateway\r\n\r\n".toByteArray())
                flush()
            }
            return
        }
        try {
            val headers = mutableListOf<String>()
            while (true) {
                val header = readLine(clientIn) ?: break
                if (header.isEmpty()) break
                headers += header
            }
            val out = upstream.getOutputStream()
            out.write((requestLine + "\r\n").toByteArray())
            headers.forEach { out.write((it + "\r\n").toByteArray()) }
            out.write("\r\n".toByteArray())
            out.flush()
            tunnel(clientIn, ByteArray(0), upstream, client.getOutputStream())
        } finally {
            runCatching { upstream.close() }
        }
    }

    private fun tunnel(
        clientIn: InputStream,
        prefix: ByteArray,
        upstream: Socket,
        clientOut: OutputStream
    ) {
        val upOut = upstream.getOutputStream()
        if (prefix.isNotEmpty()) {
            upOut.write(prefix)
            upOut.flush()
        }
        val pump = Thread {
            runCatching { copy(upstream.getInputStream(), clientOut) }
        }.apply { isDaemon = true; start() }
        runCatching { copy(clientIn, upOut) }
        runCatching { pump.join(2000) }
    }

    private fun copy(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            output.flush()
        }
    }

    private fun connect(host: String, port: Int): Socket? = try {
        Socket().apply {
            connect(InetSocketAddress(host, port), 10_000)
            soTimeout = 20_000
        }
    } catch (_: Exception) {
        log("ERROR", "No se pudo conectar a $host:$port")
        null
    }

    private fun logUrl(method: String, url: String, host: String) {
        val path = url.substringAfter("://", "").substringAfter('/', "")
        if (segmentRegex.containsMatchIn(path)) {
            val count = segments.merge(host, 1, Int::plus) ?: 1
            if (count % 25 == 1) log("HTTP", "$method $url")
            return
        }
        log("HTTP", "$method $url")
    }

    private fun log(type: String, detail: String) {
        ProxyCaptureStore.append(this, type, detail)
        if (type == "HTTP") {
            val count = captured.incrementAndGet()
            if (count % 5 == 0) runCatching {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(count))
            }
        }
    }

    private fun wantsBody(contentType: String, path: String): Boolean {
        val lower = contentType.lowercase()
        return lower.contains("mpegurl") || lower.contains("text/") || lower.contains("json") ||
            path.contains(".m3u", true)
    }

    private fun emitBody(sink: ByteArrayOutputStream?, encoding: String) {
        val bytes = sink?.toByteArray() ?: return
        if (bytes.isEmpty()) return
        val text = try {
            val raw = if (encoding.contains("gzip", true)) {
                GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
            } else bytes
            String(raw, Charsets.UTF_8)
        } catch (_: Exception) {
            return
        }
        if (text.startsWith("#EXTM3U", true) || text.contains("#EXTINF", true)) {
            log("M3U_BODY", text.take(200_000))
        } else if (text.contains("\"stream_id\"") || text.contains("\"user_info\"")) {
            log("XTREAM", text.take(200_000))
        }
    }

    private fun readLine(input: InputStream): String? {
        val builder = StringBuilder()
        while (true) {
            val value = input.read()
            if (value < 0) return if (builder.isEmpty()) null else builder.toString()
            if (value == '\n'.code) break
            if (value != '\r'.code) builder.append(value.toChar())
            if (builder.length > 8192) break
        }
        return builder.toString()
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val read = input.read(target, offset, target.size - offset)
            if (read < 0) break
            offset += read
        }
    }

    private fun peekClientHello(input: InputStream): ByteArray? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(1024)
        repeat(8) {
            val read = input.read(chunk)
            if (read <= 0) return if (buffer.size() > 0) buffer.toByteArray() else null
            buffer.write(chunk, 0, read)
            val bytes = buffer.toByteArray()
            if (bytes.size >= 5) {
                if (bytes[0] != 0x16.toByte()) return bytes
                val needed = 5 + (((bytes[3].toInt() and 0xFF) shl 8) or (bytes[4].toInt() and 0xFF))
                if (bytes.size >= needed) return bytes
            }
        }
        return buffer.toByteArray()
    }

    private fun parseSni(hello: ByteArray): String? {
        try {
            if (hello.size < 43 || hello[0] != 0x16.toByte()) return null
            var index = 43
            index += 1 + (hello[index].toInt() and 0xFF)
            index += 2 + (((hello[index].toInt() and 0xFF) shl 8) or (hello[index + 1].toInt() and 0xFF))
            index += 1 + (hello[index].toInt() and 0xFF)
            val extensionsLength =
                ((hello[index].toInt() and 0xFF) shl 8) or (hello[index + 1].toInt() and 0xFF)
            index += 2
            val end = minOf(hello.size, index + extensionsLength)
            while (index + 4 <= end) {
                val type = ((hello[index].toInt() and 0xFF) shl 8) or (hello[index + 1].toInt() and 0xFF)
                val length = ((hello[index + 2].toInt() and 0xFF) shl 8) or (hello[index + 3].toInt() and 0xFF)
                index += 4
                if (index + length > end) return null
                if (type == 0x0000) {
                    var cursor = index + 2
                    val nameType = hello[cursor].toInt()
                    val nameLength = ((hello[cursor + 1].toInt() and 0xFF) shl 8) or
                        (hello[cursor + 2].toInt() and 0xFF)
                    cursor += 3
                    if (nameType != 0 || cursor + nameLength > hello.size) return null
                    return String(hello, cursor, nameLength, Charsets.US_ASCII)
                }
                index += length
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun buildNotification(count: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 0, packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Xuper Inspector · proxy activo")
            .setContentText("Capturando · $count URLs completas")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfoHolder.TYPE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private object ServiceInfoHolder {
        const val TYPE = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    }

    private class PrefixedInputStream(
        private val prefix: ByteArray,
        private val delegate: InputStream
    ) : InputStream() {
        private var position = 0
        override fun read(): Int {
            if (position < prefix.size) return prefix[position++].toInt() and 0xFF
            return delegate.read()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position < prefix.size) {
                val count = minOf(length, prefix.size - position)
                System.arraycopy(prefix, position, buffer, offset, count)
                position += count
                return count
            }
            return delegate.read(buffer, offset, length)
        }
        override fun available(): Int = (prefix.size - position) + delegate.available()
    }

    private class PrefixedSocket(
        private val real: Socket,
        stream: InputStream,
        prefix: ByteArray
    ) : Socket() {
        private val prefixed = PrefixedInputStream(prefix, stream)
        override fun getInputStream(): InputStream = prefixed
        override fun getOutputStream(): OutputStream = real.getOutputStream()
        override fun isConnected(): Boolean = real.isConnected
        override fun isClosed(): Boolean = real.isClosed
        override fun close() = real.close()
        override fun setSoTimeout(timeout: Int) { real.soTimeout = timeout }
        override fun getSoTimeout(): Int = real.soTimeout
        override fun getInetAddress() = real.inetAddress
        override fun getLocalAddress() = real.localAddress
    }
}
