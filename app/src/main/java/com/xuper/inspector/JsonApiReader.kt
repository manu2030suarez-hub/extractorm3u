package com.xuper.inspector

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Reads user-supplied JSON endpoints and maps common channel/stream response shapes. */
object JsonApiReader {
    fun read(address: String): List<Channel> {
        val raw = address.trim()
        require(raw.startsWith("https://", true)) { "Introduce una URL HTTPS autorizada." }
        val url = URL(raw)
        require(url.userInfo == null) { "No incluyas usuario ni contraseña dentro de la URL." }
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "XuperInspector/1.4")
        }
        try {
            val code = connection.responseCode
            require(code in 200..299) { "El servidor respondió HTTP $code." }
            require(connection.url.protocol.equals("https", true)) { "El servidor redirigió a una conexión no segura." }
            val body = connection.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    require(total <= MAX_BYTES) { "La respuesta supera el límite de 8 MB." }
                    out.write(buffer, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
            return parseResponse(body)
        } finally {
            connection.disconnect()
        }
    }

    internal fun parseResponse(body: String): List<Channel> {
        val root = body.trim().let {
            try { JSONArray(it) } catch (_: Exception) { JSONObject(it) }
        }
        val rows: JSONArray = when (root) {
            is JSONArray -> root
            is JSONObject -> {
                val direct = sequenceOf("channels", "streams", "data", "results", "items", "available_channels", "live_streams")
                    .mapNotNull { key -> root.optJSONArray(key) }.firstOrNull()
                direct
                    ?: root.optJSONObject("data")?.let { nested ->
                        sequenceOf("channels", "streams", "items", "results", "available_channels", "live_streams")
                            .mapNotNull { nested.optJSONArray(it) }.firstOrNull()
                    }
                    ?: root.optJSONObject("available_channels")?.let { available ->
                        JSONArray().also { array ->
                            val keys = available.keys()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                val item = available.optJSONObject(key)
                                if (item != null) array.put(item)
                            }
                        }
                    }
                    ?: throw IllegalArgumentException(
                        "JSON válido, pero no encontré canales. La respuesta contiene user_info/available_channels, pero no una colección de canales reconocible."
                    )
            }
            else -> throw IllegalArgumentException("Formato JSON no compatible.")
        }
        val channels = mutableListOf<Channel>()
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            val name = first(item, "name", "title", "stream_name", "channel_name", "channel")
            val stream = first(item, "url", "stream_url", "direct_source", "play_url", "link", "stream")
            if (name.isBlank() || stream.isBlank()) continue
            channels += Channel(
                name = name,
                url = stream,
                group = first(item, "group", "category_name", "category", "group_title"),
                logo = first(item, "logo", "stream_icon", "tvg_logo", "icon"),
                tvgId = first(item, "epg_channel_id", "tvg_id")
            )
        }
        require(channels.isNotEmpty()) {
            "El JSON no contiene pares reconocibles de nombre de canal y URL de reproducción."
        }
        return channels
    }

    private fun first(item: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val value = item.opt(key)
            if (value != null && value != JSONObject.NULL) {
                val text = value.toString().trim()
                if (text.isNotBlank() && !text.equals("null", true)) return text
            }
        }
        return ""
    }

    private const val MAX_BYTES = 8 * 1024 * 1024
}
