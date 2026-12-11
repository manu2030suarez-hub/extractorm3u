package com.xuper.inspector

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Imports channels from an Xtream-compatible API belonging to the user's own subscription.
 * HTTP is supported only after the user explicitly accepts that credentials travel unencrypted.
 */
object XtreamApiReader {
    fun read(serverAddress: String, username: String, password: String, allowInsecureHttp: Boolean): List<Channel> {
        require(username.isNotBlank() && password.isNotBlank()) { "Introduce el usuario y la contraseña de tu cuenta." }
        val base = normalizeBase(serverAddress)
        require(base.protocol == "https" || allowInsecureHttp) {
            "El servidor usa HTTP sin cifrar. Activa la confirmación de conexión insegura solo si aceptas ese riesgo."
        }

        val auth = requestJson(endpoint(base, "player_api.php", username, password))
        val authStatus = auth.optJSONObject("user_info")
        if (authStatus != null && authStatus.has("auth")) {
            require(authStatus.optInt("auth", 0) == 1) { "El servidor no aceptó las credenciales." }
            val status = authStatus.optString("status", "")
            require(status.isBlank() || status.equals("Active", true)) { "La cuenta no está activa: $status" }
        }

        val categoriesJson = requestArray(endpoint(base, "player_api.php", username, password, "get_live_categories"))
        val streamsJson = requestArray(endpoint(base, "player_api.php", username, password, "get_live_streams"))
        val categoryNames = mutableMapOf<String, String>()
        for (i in 0 until categoriesJson.length()) {
            val item = categoriesJson.optJSONObject(i) ?: continue
            val id = item.optString("category_id")
            val name = item.optString("category_name")
            if (id.isNotBlank()) categoryNames[id] = name
        }

        val result = mutableListOf<Channel>()
        for (i in 0 until streamsJson.length()) {
            val item = streamsJson.optJSONObject(i) ?: continue
            val id = item.optString("stream_id")
            if (id.isBlank()) continue
            val name = item.optString("name").ifBlank { "Canal $id" }
            val categoryId = item.optString("category_id")
            val logo = item.optString("stream_icon").takeUnless { it.equals("null", true) }.orEmpty()
            val epg = item.optString("epg_channel_id").takeUnless { it.equals("null", true) }.orEmpty()
            val extension = item.optString("container_extension").ifBlank { "ts" }
            val streamUrl = buildString {
                append(base.toExternalForm().trimEnd('/'))
                append("/live/")
                append(encodePathSegment(username)); append("/")
                append(encodePathSegment(password)); append("/")
                append(encodePathSegment(id)); append(".")
                append(extension.filter { it.isLetterOrDigit() }.ifBlank { "ts" })
            }
            result += Channel(
                name = name,
                url = streamUrl,
                group = categoryNames[categoryId].orEmpty(),
                logo = logo,
                tvgId = epg,
                attributes = mapOf("tvg-id" to epg, "tvg-logo" to logo, "group-title" to categoryNames[categoryId].orEmpty()).filterValues { it.isNotBlank() }
            )
        }
        require(result.isNotEmpty()) { "La API respondió, pero no devolvió canales en get_live_streams." }
        return result
    }

    private fun normalizeBase(address: String): URL {
        val raw = address.trim().trimEnd('/')
        require(raw.startsWith("http://", true) || raw.startsWith("https://", true)) {
            "Introduce el servidor completo, por ejemplo https://servidor:puerto"
        }
        val url = URL(raw)
        require(url.protocol == "http" || url.protocol == "https") { "Protocolo no admitido." }
        require(url.host.isNotBlank()) { "El servidor no es válido." }
        require(url.query == null && url.ref == null) { "Introduce solo el servidor, sin parámetros de usuario ni contraseña." }
        return url
    }

    private fun endpoint(base: URL, path: String, username: String, password: String, action: String? = null): URL {
        val prefix = base.path.trimEnd('/')
        val query = "username=${encodeQuery(username)}&password=${encodeQuery(password)}" +
            (action?.let { "&action=${encodeQuery(it)}" } ?: "")
        return URL(base.protocol, base.host, base.port, "${prefix}/$path?$query")
    }

    private fun requestJson(url: URL): JSONObject {
        val text = requestText(url).trim()
        return try { JSONObject(text) } catch (_: Exception) {
            throw IllegalStateException("El servidor no devolvió JSON válido para la API.")
        }
    }

    private fun requestArray(url: URL): JSONArray {
        val text = requestText(url).trim()
        return try { JSONArray(text) } catch (_: Exception) {
            throw IllegalStateException("La respuesta de canales no tiene el formato esperado.")
        }
    }

    private fun requestText(url: URL): String {
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12000
            readTimeout = 20000
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("User-Agent", "XuperInspector/1.2")
        }
        try {
            val code = connection.responseCode
            require(code in 200..299) { "El servidor respondió HTTP $code en la API." }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                .also { require(it.toByteArray(Charsets.UTF_8).size <= 8 * 1024 * 1024) { "La respuesta supera 8 MB." } }
        } finally {
            connection.disconnect()
        }
    }

    private fun encodeQuery(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
