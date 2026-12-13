package com.xuper.inspector

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Persiste la lista actual en filesDir/canales.json (almacenamiento privado). */
object ChannelStore {
    private fun file(context: Context) = AtomicFile(File(context.filesDir, "canales.json"))

    @Synchronized
    fun save(context: Context, sourceName: String, playlist: Playlist) {
        val rows = JSONArray()
        playlist.channels.forEach { c ->
            rows.put(JSONObject()
                .put("name", c.name).put("url", c.url).put("group", c.group).put("logo", c.logo)
                .put("favorite", c.favorite).put("tvgId", c.tvgId).put("extinf", c.extinf)
                .put("attributes", JSONArray(c.attributes.map { JSONArray(listOf(it.key, it.value)) }))
                .put("options", JSONArray(c.options)))
        }
        val bytes = JSONObject().put("sourceName", sourceName).put("header", playlist.header)
            .put("channels", rows).toString().toByteArray(Charsets.UTF_8)
        val target = file(context)
        val stream = target.startWrite()
        try {
            stream.write(bytes)
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }

    fun load(context: Context): Pair<String, Playlist>? = runCatching {
        val target = file(context)
        val bytes = if (android.os.Build.VERSION.SDK_INT >= 33) target.readFully() else target.openRead().use { it.readBytes() }
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        val rows = root.getJSONArray("channels")
        val channels = List(rows.length()) { i ->
            val o = rows.getJSONObject(i)
            val attrs = o.getJSONArray("attributes")
            val options = o.getJSONArray("options")
            Channel(
                name = o.getString("name"), url = o.getString("url"), group = o.getString("group"),
                logo = o.getString("logo"), favorite = o.getBoolean("favorite"), tvgId = o.getString("tvgId"),
                attributes = (0 until attrs.length()).associate {
                    attrs.getJSONArray(it).getString(0) to attrs.getJSONArray(it).getString(1)
                },
                options = List(options.length()) { options.getString(it) },
                extinf = o.getString("extinf")
            )
        }
        root.getString("sourceName") to Playlist(root.getString("header"), channels)
    }.getOrNull()
}
