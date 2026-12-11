package com.xuper.inspector

import java.net.HttpURLConnection
import java.net.URL

/**
 * Reads an authorized HTTPS endpoint whose HTTP response body is an Extended M3U playlist.
 * PHP URLs are supported when the server executes the script and returns M3U text.
 */
object M3uRemoteReader {
    fun read(address: String): List<Channel> {
        val trimmed = address.trim()
        require(trimmed.startsWith("https://", ignoreCase = true)) {
            "Usa una dirección HTTPS. No se aceptan enlaces HTTP sin cifrar."
        }
        val connection = (URL(trimmed).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12000
            readTimeout = 15000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.apple.mpegurl, audio/x-mpegurl, text/plain, */*")
            setRequestProperty("User-Agent", "XuperInspector/1.1")
        }
        try {
            connection.connect()
            require(connection.url.protocol.equals("https", true)) {
                "El servidor redirigió a una conexión no segura."
            }
            val code = connection.responseCode
            require(code in 200..299) { "El servidor respondió HTTP $code." }
            val body = connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= MAX_BYTES) { "La respuesta supera el límite de 5 MB." }
                    output.write(buffer, 0, count)
                }
                output.toString(Charsets.UTF_8.name())
            }.removePrefix("\uFEFF").trim()
            require(body.startsWith("#EXTM3U", true) || body.contains("#EXTINF", true)) {
                "La dirección respondió, pero no entregó texto M3U. Un PHP debe devolver la lista en su respuesta."
            }
            val channels = M3uParser.parse(body)
            require(channels.isNotEmpty()) { "Se recibió texto M3U, pero no se encontraron canales con enlaces válidos." }
            return channels
        } finally {
            connection.disconnect()
        }
    }

    private const val MAX_BYTES = 5 * 1024 * 1024
}
