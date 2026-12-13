package com.xuper.inspector

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.GZIPInputStream

/** Reads an authorized HTTP or HTTPS endpoint whose response body is an Extended M3U playlist. */
object M3uRemoteReader {
    private const val MAX_BYTES = 5 * 1024 * 1024
    private const val MAX_REDIRECTS = 5
    private const val USER_AGENT = "XuperInspector/1.4"
    private val allowedSchemes = setOf("http", "https")
    private val redirectCodes = setOf(301, 302, 303, 307, 308)

    fun read(address: String): Playlist {
        var url = address.trim().let {
            requireScheme(it.substringBefore("://", ""))
            URL(it)
        }
        val cookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
        var redirects = 0
        while (true) {
            val connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12000
                readTimeout = 20000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.apple.mpegurl, audio/x-mpegurl, text/plain, */*")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("User-Agent", USER_AGENT)
                cookies.get(url.toURI(), emptyMap())["Cookie"]?.takeIf { it.isNotEmpty() }
                    ?.let { setRequestProperty("Cookie", it.joinToString("; ")) }
            }
            try {
                val code = connection.responseCode
                cookies.put(url.toURI(), connection.headerFields.filterKeys { it != null })
                if (code in redirectCodes) {
                    require(++redirects <= MAX_REDIRECTS) { "Demasiadas redirecciones (máximo 5)." }
                    val location = requireNotNull(connection.getHeaderField("Location")) { "Redirección sin destino (HTTP $code)." }
                    url = URL(url, location)
                    requireScheme(url.protocol)
                    continue
                }
                require(code in 200..299) { errorFor(code) }
                val gzip = connection.contentEncoding?.contains("gzip", ignoreCase = true) == true
                val bytes = connection.inputStream.use { raw ->
                    readLimited(if (gzip) GZIPInputStream(raw) else raw)
                }
                val body = decode(bytes, connection.contentType).removePrefix("\uFEFF").trim()
                require(body.startsWith("#EXTM3U", true) || body.contains("#EXTINF", true)) {
                    "La dirección respondió, pero no entregó texto M3U."
                }
                val playlist = M3uParser.parsePlaylist(body)
                require(playlist.channels.isNotEmpty()) { "Se recibió texto M3U, pero sin canales con enlaces válidos." }
                return playlist
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun requireScheme(scheme: String) {
        require(scheme.lowercase() in allowedSchemes) {
            "Esquema no admitido: '${scheme.ifBlank { "(ninguno)" }}'. Usá http o https."
        }
    }

    internal fun errorFor(code: Int): String = when (code) {
        401, 403 -> "Credenciales rechazadas"
        404 -> "Ruta incorrecta, revisá el formato get.php?username=...&type=m3u_plus"
        in 500..599 -> "Error del servidor $code"
        else -> "El servidor respondió HTTP $code"
    }

    private fun readLimited(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= MAX_BYTES) { "La respuesta supera el límite de 5 MB." }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    /** Usa el charset declarado (UTF-8 por defecto); si UTF-8 no es válido, ISO-8859-1. */
    internal fun decode(bytes: ByteArray, contentType: String? = null): String {
        val declared = contentType?.substringAfter("charset=", "")?.substringBefore(';')?.trim()?.trim('"')
        val charset = declared?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
        if (charset != Charsets.UTF_8) return String(bytes, charset)
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            String(bytes, Charsets.ISO_8859_1)
        }
    }
}
