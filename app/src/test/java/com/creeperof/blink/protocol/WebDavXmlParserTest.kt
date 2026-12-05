package com.creeperof.blink.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDavXmlParserTest {

    @Test
    fun parsesWindowsBlinkShareServerPropfindXml() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>/dav/Movies/</D:href>
                <D:propstat><D:prop>
                  <D:displayname>Movies</D:displayname>
                  <D:resourcetype><D:collection/></D:resourcetype>
                </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
              </D:response>
              <D:response>
                <D:href>/dav/Movies/Demo%20Clip.mp4</D:href>
                <D:propstat><D:prop>
                  <D:displayname>Demo Clip.mp4</D:displayname>
                  <D:resourcetype/><D:getcontentlength>1048576</D:getcontentlength>
                </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
              </D:response>
              <D:response>
                <D:href>/dav/Movies/%E5%8A%A8%E6%BC%AB/</D:href>
                <D:propstat><D:prop>
                  <D:displayname>动漫</D:displayname>
                  <D:resourcetype><D:collection/></D:resourcetype>
                </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
              </D:response>
            </D:multistatus>
        """.trimIndent()

        val entries = WebDavXmlParser.parsePropfindResponse(xml, "/Movies")

        assertEquals(2, entries.size)
        // Directories sorted before files
        assertTrue(entries[0].isDirectory)
        assertEquals("动漫", entries[0].name)
        assertEquals("/Movies/动漫", entries[0].remotePath)

        assertFalse(entries[1].isDirectory)
        assertEquals("Demo Clip.mp4", entries[1].name)
        assertEquals("/Movies/Demo Clip.mp4", entries[1].remotePath)
        assertEquals(1048576L, entries[1].sizeBytes)
        assertTrue(entries[1].isVideo)
    }

    @Test
    fun normalizesDavPathsConsistently() {
        assertEquals("/", WebDavXmlParser.normalizeDavPath("/dav/"))
        assertEquals("/", WebDavXmlParser.normalizeDavPath("/dav"))
        assertEquals("/Movies/Sub", WebDavXmlParser.normalizeDavPath("/dav/Movies/Sub/"))
        assertEquals("/Docs", WebDavXmlParser.normalizeDavPath("Docs/"))
    }
}
