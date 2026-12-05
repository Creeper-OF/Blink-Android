package com.creeperof.blink.protocol

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BlinkWebDavClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var client: BlinkWebDavClient
    private lateinit var peer: LanPeer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = BlinkWebDavClient()
        peer = LanPeer(
            deviceName = "TestPC",
            ip = server.hostName,
            port = server.port,
            requireAuth = true
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun listsDirectoryWithBasicAuthHeader() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(207)
                .setBody(
                    """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:">
                      <D:response><D:href>/dav/</D:href><D:propstat><D:prop>
                        <D:displayname>dav</D:displayname><D:resourcetype><D:collection/></D:resourcetype>
                      </D:prop></D:propstat></D:response>
                      <D:response><D:href>/dav/Photos/</D:href><D:propstat><D:prop>
                        <D:displayname>Photos</D:displayname><D:resourcetype><D:collection/></D:resourcetype>
                      </D:prop></D:propstat></D:response>
                    </D:multistatus>
                    """.trimIndent()
                )
        )

        val creds = PeerCredentials("blink", "secret")
        val items = client.listDirectory(peer, "/", creds)
        val recorded = server.takeRequest()

        assertEquals("PROPFIND", recorded.method)
        assertEquals("/dav/", recorded.path)
        assertEquals("1", recorded.getHeader("Depth"))
        assertTrue(recorded.getHeader("Authorization")?.startsWith("Basic ") == true)
        assertEquals(1, items.size)
        assertEquals("Photos", items[0].name)
    }

    @Test(expected = BlinkRemoteException.AuthRequired::class)
    fun throwsAuthRequiredOn401() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        client.listDirectory(peer, "/", null)
    }

    @Test(expected = BlinkRemoteException.ReadOnlyShare::class)
    fun throwsReadOnlyOn403() = runTest {
        server.enqueue(MockResponse().setResponseCode(403))
        client.createDirectory(peer, "/Photos", "NewFolder", PeerCredentials("blink", "1234"))
    }

    @Test
    fun uploadsFileWithExactContentLengthAndDownloadsBack() = runTest {
        val localSrc = tempFolder.newFile("hello.txt").apply {
            writeText("Hello Blink Android!")
        }
        server.enqueue(MockResponse().setResponseCode(201))

        client.uploadFile(peer, "/Docs", localSrc, PeerCredentials("blink", "pw"))
        val putReq = server.takeRequest()
        assertEquals("PUT", putReq.method)
        assertEquals("/dav/Docs/hello.txt", putReq.path)
        assertEquals(localSrc.length().toString(), putReq.getHeader("Content-Length"))
        assertEquals("Hello Blink Android!", putReq.body.readUtf8())

        server.enqueue(MockResponse().setResponseCode(200).setBody("Hello Blink Android!"))
        val dest = File(tempFolder.root, "downloaded.txt")
        client.downloadFile(peer, "/Docs/hello.txt", dest, PeerCredentials("blink", "pw"))
        assertEquals("Hello Blink Android!", dest.readText())
    }
}
