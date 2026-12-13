package com.xuper.inspector

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.X509TrustManager
import java.util.zip.GZIPInputStream

/** Reads an M3U or JSON endpoint supplied by the user. TLS relaxation is opt-in and per connection. */
object M3uRemoteReader {
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_REDIRECTS = 5
    private const val USER_AGENT = "XuperInspector/1.4"
    private val userAgents = listOf(USER_AGENT, "VLC/3.0.20 LibVLC/3.0.20", "IPTVSmarters/1.0")
    private val allowedSchemes = setOf("http", "https")
    private val redirectCodes = setOf(301, 302, 303, 307, 308)

    fun read(address: String, allowInsecureTls: Boolean = false): Playlist {
        val cleaned = address.trim().trim('"', '\'').trim()
        require(cleaned.isNotBlank()) { "Introducí una dirección." }
        val normalized = if (cleaned.contains("://")) cleaned else "http://$cleaned"
        val initialUrl = URL(normalized)
        requireScheme(initialUrl.protocol)
        var last403 = false
        userAgents.forEachIndexed { index, agent ->
            try {
                return readOnce(initialUrl, agent, allowInsecureTls)
            } catch (e: Http403Exception) {
                last403 = true
                if (index == userAgents.lastIndex) {
                    throw IllegalArgumentException("El servidor rechaza el cliente (HTTP 403)")
                }
            } catch (e: SSLHandshakeException) {
                if (!allowInsecureTls) throw IllegalArgumentException(
                    "Certificado del servidor no válido. Activá 'Aceptar certificado no válido' y reintentá.", e
                )
                throw e
            } catch (e: CertificateException) {
                if (!allowInsecureTls) throw IllegalArgumentException(
                    "Certificado del servidor no válido. Activá 'Aceptar certificado no válido' y reintentá.", e
                )
                throw e
            }
        }
        if (last403) throw IllegalArgumentException("El servidor rechaza el cliente (HTTP 403)")
        throw IllegalArgumentException("No se pudo leer la lista.")
    }

    private fun readOnce(initialUrl: URL, userAgent: String, allowInsecureTls: Boolean): Playlist {
        var url = initialUrl
        val cookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
        var redirects = 0
        while (true) {
            val connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12000
                readTimeout = 20000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.apple.mpegurl, audio/x-mpegurl, application/json, text/plain, */*")
                setRequestProperty("Accept-Encoding", "gzip")
                setRequestProperty("User-Agent", userAgent)
                cookies.get(url.toURI(), emptyMap())["Cookie"]?.takeIf { it.isNotEmpty() }
                    ?.let { setRequestProperty("Cookie", it.joinToString("; ")) }
                if (allowInsecureTls && this is HttpsURLConnection) configureInsecureTls(this)
            }
            try {
                val code = connection.responseCode
                cookies.put(url.toURI(), connection.headerFields.filterKeys { it != null }.mapKeys { it.key!! })
                if (code == 403) throw Http403Exception()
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
                if (body.startsWith("#EXTM3U", true) || body.contains("#EXTINF", true)) {
                    val playlist = M3uParser.parsePlaylist(body)
                    require(playlist.channels.isNotEmpty()) { "Se recibió texto M3U, pero sin canales con enlaces válidos." }
                    return playlist
                }
                if (body.startsWith("{") || body.startsWith("[")) {
                    val channels = JsonApiReader.parseResponse(body)
                    return Playlist("#EXTM3U", channels)
                }
                throw IllegalArgumentException("La dirección respondió, pero no entregó texto M3U ni JSON de canales.")
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun configureInsecureTls(connection: HttpsURLConnection) {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustAll), SecureRandom())
        }
        connection.sslSocketFactory = context.socketFactory
        connection.hostnameVerifier = HostnameVerifier { _, _ -> true }
    }

    private class Http403Exception : Exception("HTTP 403")

    private fun requireScheme(scheme: String) {
        require(scheme.lowercase() in allowedSchemes) {
            "Esquema no admitido: '${scheme.ifBlank { "(ninguno)" }}'. Usá http o https."
        }
    }

    internal fun errorFor(code: Int): String = when (code) {
        401 -> "Credenciales rechazadas (HTTP 401)"
        403 -> "El servidor rechaza el cliente (HTTP 403)"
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
            require(output.size() + count <= MAX_BYTES) { "La respuesta supera el límite de 8 MB." }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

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
