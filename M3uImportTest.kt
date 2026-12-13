package com.xuper.inspector

import org.junit.Assert.assertEquals
import org.junit.Test

class M3uImportTest {
    @Test
    fun parsesHttpPortAndQueryCredentials() {
        val url = "http://host.test:8080/get.php?username=u&password=p&type=m3u_plus"
        assertEquals(url, M3uParser.parse("#EXTINF:-1,Uno\n$url").single().url)
    }

    @Test
    fun decodesLatin1() {
        val bytes = "#EXTINF:-1,Canción Ñandú\nhttp://h/1".toByteArray(Charsets.ISO_8859_1)
        assertEquals("Canción Ñandú", M3uParser.parse(M3uRemoteReader.decode(bytes)).single().name)
    }

    @Test
    fun roundtripKeepsHeaderExtinfAndOptions() {
        val source = listOf(
            "#EXTM3U url-tvg=\"http://h/epg.xml\"",
            "#EXTINF:0 tvg-id=\"a\" catchup=\"default\",A &amp; B",
            "#EXTVLCOPT:http-user-agent=Test",
            "#KODIPROP:inputstream=adaptive",
            "http://h/1"
        ).joinToString("\n", postfix = "\n")
        val list = M3uParser.parsePlaylist(source)
        assertEquals("A & B", list.channels.single().name)
        assertEquals(source, M3uParser.toM3u(list.channels, list.header).replace("\r\n", "\n"))
    }

    @Test
    fun keepsMmsAndProtocolRelative() {
        val urls = listOf("mms://h/a", "//h/ruta")
        assertEquals(urls, M3uParser.parse(urls.joinToString("\n")).map { it.url })
    }

    @Test
    fun relativeOnlyForLocalFiles() {
        assertEquals(0, M3uParser.parse("videos/a.ts").size)
        assertEquals("videos/a.ts", M3uParser.parse("videos/a.ts", allowRelative = true).single().url)
    }

    @Test
    fun handlesBom() {
        val list = M3uParser.parsePlaylist("\uFEFF#EXTM3U x=\"1\"\n#EXTINF:-1,A\nhttp://h/1")
        assertEquals("#EXTM3U x=\"1\"", list.header)
        assertEquals(1, list.channels.size)
    }
}
