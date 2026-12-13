package com.xuper.inspector

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object ProxyCaptureStore {
    private const val FILE = "proxy_capture.json"
    private const val ACTIVE = "proxy_active"
    private const val MAX = 5000
    private val lock = Any()

    fun isActive(context: Context): Boolean = File(context.filesDir, ACTIVE).exists()

    fun setActive(context: Context, active: Boolean) {
        val flag = File(context.filesDir, ACTIVE)
        if (active) runCatching { flag.writeText("1") } else flag.delete()
    }

    fun append(context: Context, type: String, detail: String) {
        synchronized(lock) {
            val file = File(context.filesDir, FILE)
            val array = runCatching { JSONArray(file.readText()) }.getOrElse { JSONArray() }
            array.put(
                JSONObject()
                    .put("time", System.currentTimeMillis())
                    .put("type", type)
                    .put("detail", detail)
            )
            while (array.length() > MAX) array.remove(0)
            runCatching { file.writeText(array.toString(2)) }
        }
    }

    fun read(context: Context): String {
        val file = File(context.filesDir, FILE)
        return if (file.exists()) runCatching { file.readText() }.getOrElse { "[]" } else "[]"
    }

    fun clear(context: Context) {
        synchronized(lock) { File(context.filesDir, FILE).delete() }
    }
}
