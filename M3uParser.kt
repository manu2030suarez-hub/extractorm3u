package com.xuper.inspector

data class Playlist(val header: String = "#EXTM3U", val channels: List<Channel> = emptyList())

/** Parses user-supplied or otherwise authorized Extended M3U text. */
object M3uParser {
    private val attributeRegex = Regex("""([A-Za-z0-9_-]+)\s*=\s*("(?:[^"]*)"|'(?:[^']*)'|[^\s,]+)""")

    fun parse(input: String, allowRelative: Boolean = false): List<Channel> =
        parsePlaylist(input, allowRelative).channels

    fun parsePlaylist(input: String, allowRelative: Boolean = false): Playlist {
        var listHeader = "#EXTM3U"
        var pendingExtinf = ""
        val result = mutableListOf<Channel>()
        var pendingName = ""
        var pendingGroup = ""
        var pendingLogo = ""
        var pendingTvgId = ""
        var pendingAttributes = linkedMapOf<String, String>()
        var pendingOptions = mutableListOf<String>()

        input.removePrefix("\uFEFF").lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXTM3U", ignoreCase = true) -> listHeader = line
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    pendingExtinf = line
                    val comma = findDisplayNameSeparator(line)
                    val header = if (comma >= 0) line.substring(0, comma) else line
                    pendingName = if (comma >= 0) decodeEntities(line.substring(comma + 1).trim()) else ""
                    pendingAttributes = parseAttributes(header)
                    pendingGroup = pendingAttributes["group-title"].orEmpty()
                    pendingLogo = pendingAttributes["tvg-logo"].orEmpty()
                    pendingTvgId = pendingAttributes["tvg-id"].orEmpty()
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                    pendingGroup = line.substringAfter(':').trim()
                    pendingOptions.add(line)
                }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) ||
                    line.startsWith("#KODIPROP:", ignoreCase = true) ||
                    line.startsWith("#EXTHTTP:", ignoreCase = true) -> pendingOptions.add(line)
                line.startsWith("#") -> if (pendingExtinf.isNotEmpty()) pendingOptions.add(line)
                isStreamUrl(line, allowRelative) -> {
                    val fallbackName = line.substringAfterLast('/').substringBefore('?').ifBlank { "Canal sin nombre" }
                    result += Channel(
                        name = pendingName.ifBlank { fallbackName },
                        url = line,
                        group = pendingGroup,
                        logo = pendingLogo,
                        tvgId = pendingTvgId,
                        attributes = pendingAttributes.toMap(),
                        options = pendingOptions.toList(),
                        extinf = pendingExtinf
                    )
                    pendingName = ""
                    pendingExtinf = ""
                    pendingGroup = ""
                    pendingLogo = ""
                    pendingTvgId = ""
                    pendingAttributes = linkedMapOf()
                    pendingOptions = mutableListOf()
                }
            }
        }
        return Playlist(listHeader, result)
    }

    fun toM3u(channels: List<Channel>, header: String = "#EXTM3U"): String = buildString {
        appendLine(header)
        channels.forEach { channel ->
            if (channel.extinf.isNotEmpty()) {
                // Línea original: conserva duración, orden y comillas de los atributos.
                appendLine(channel.extinf)
            } else {
                val attrs = linkedMapOf<String, String>()
                attrs.putAll(channel.attributes)
                if (channel.tvgId.isNotBlank()) attrs["tvg-id"] = channel.tvgId
                if (channel.logo.isNotBlank()) attrs["tvg-logo"] = channel.logo
                if (channel.group.isNotBlank()) attrs["group-title"] = channel.group
                append("#EXTINF:-1")
                attrs.forEach { (key, value) -> append(" $key=\"${escapeAttribute(value)}\"") }
                appendLine(",${channel.name}")
            }
            channel.options.forEach(::appendLine)
            appendLine(channel.url)
        }
    }

    fun toJson(channels: List<Channel>): String = buildString {
        appendLine("{")
        appendLine("  \"format\": \"XuperInspector.channels.v1\",")
        appendLine("  \"count\": ${channels.size},")
        appendLine("  \"channels\": [")
        channels.forEachIndexed { index, channel ->
            appendLine("    {")
            appendLine("      \"index\": $index,")
            appendLine("      \"name\": ${jsonString(channel.name)},")
            appendLine("      \"url\": ${jsonString(channel.url)},")
            appendLine("      \"group\": ${jsonString(channel.group)},")
            appendLine("      \"logo\": ${jsonString(channel.logo)},")
            appendLine("      \"tvg_id\": ${jsonString(channel.tvgId)},")
            appendLine("      \"attributes\": {")
            channel.attributes.entries.forEachIndexed { attrIndex, entry ->
                val comma = if (attrIndex == channel.attributes.size - 1) "" else ","
                appendLine("        ${jsonString(entry.key)}: ${jsonString(entry.value)}$comma")
            }
            appendLine("      },")
            appendLine("      \"options\": [${channel.options.joinToString(", ") { jsonString(it) }}],")
            appendLine("      \"favorite\": ${channel.favorite}")
            append("    }")
            appendLine(if (index == channels.lastIndex) "" else ",")
        }
        appendLine("  ]")
        appendLine("}")
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        value.forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 0x20) append(' ') else append(char)
            }
        }
        append('"')
    }

    private fun parseAttributes(header: String): LinkedHashMap<String, String> {
        val result = linkedMapOf<String, String>()
        attributeRegex.findAll(header.substringAfter(" ", "")).forEach { match ->
            val rawValue = match.groupValues[2]
            result[match.groupValues[1]] = rawValue.removeSurrounding("\"").removeSurrounding("'")
        }
        return result
    }

    private fun findDisplayNameSeparator(line: String): Int {
        var quote: Char? = null
        line.forEachIndexed { index, char ->
            if (quote != null) {
                if (char == quote) quote = null
            } else if (char == '"' || char == '\'') {
                quote = char
            } else if (char == ',') return index
        }
        return -1
    }

    private val schemes = listOf("http://", "https://", "rtmp://", "rtsp://", "udp://",
        "mms://", "rtp://", "ftp://", "file://", "//")

    private fun isStreamUrl(line: String, allowRelative: Boolean): Boolean =
        schemes.any { line.startsWith(it, ignoreCase = true) } ||
            (allowRelative && !line.contains("://") && !line.startsWith("<"))

    // Una sola pasada: "&amp;quot;" queda como "&quot;".
    private val entityRegex = Regex("&(amp|quot|#39);")

    private fun decodeEntities(value: String): String = entityRegex.replace(value) {
        when (it.groupValues[1]) { "amp" -> "&"; "quot" -> "\""; else -> "'" }
    }

    private fun escapeAttribute(value: String): String = value.replace("\"", "'")
}
