package com.xuper.inspector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class M3uParserTest {
    @Test
    fun parsesMetadataAndQuotedCommas() {
        val input = """#EXTM3U
#EXTINF:-1 tvg-id="news.1" tvg-name="News, HD" tvg-logo="https://img.test/logo.png" group-title="Noticias",Canal, Noticias HD
https://stream.test/live/1.m3u8
"""
        val channels = M3uParser.parse(input)
        assertEquals(1, channels.size)
        assertEquals("Canal, Noticias HD", channels[0].name)
        assertEquals("Noticias", channels[0].group)
        assertEquals("news.1", channels[0].tvgId)
        assertEquals("https://img.test/logo.png", channels[0].logo)
        assertEquals("News, HD", channels[0].attributes["tvg-name"])
    }

    @Test
    fun preservesVlcOptionsAndSupportsOtherStreamSchemes() {
        val input = """#EXTM3U
#EXTINF:-1,Radio
#EXTVLCOPT:http-user-agent=Test
rtmp://stream.test/radio
"""
        val channels = M3uParser.parse(input)
        assertEquals(1, channels.size)
        assertEquals("rtmp://stream.test/radio", channels[0].url)
        assertTrue(channels[0].options.single().contains("http-user-agent"))
    }

    @Test
    fun exportsJsonWithAllChannelFields() {
        val channel = Channel("Canal", "https://stream.test/a", "Deportes", "https://img.test/a",
            false, "canal.id", mapOf("tvg-name" to "Canal HD"), listOf("#EXTVLCOPT:http-user-agent=Test"))
        val json = M3uParser.toJson(listOf(channel))
        assertTrue(json.contains("\"tvg_id\": \"canal.id\""))
        assertTrue(json.contains("\"group\": \"Deportes\""))
        assertTrue(json.contains("http-user-agent"))
    }
}
