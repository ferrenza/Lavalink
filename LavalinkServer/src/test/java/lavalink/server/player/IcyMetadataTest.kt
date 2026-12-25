package lavalink.server.player

import com.sedmelluq.discord.lavaplayer.container.MediaContainerDescriptor
import com.sedmelluq.discord.lavaplayer.container.MediaContainerRegistry
import com.sedmelluq.discord.lavaplayer.container.mp3.Mp3ContainerProbe
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import dev.arbjerg.lavalink.protocol.v4.StreamMetadata
import org.apache.http.HttpVersion
import org.apache.http.client.methods.CloseableHttpResponse
import org.apache.http.client.methods.HttpUriRequest
import org.apache.http.entity.InputStreamEntity
import org.apache.http.message.BasicHttpResponse
import org.apache.http.message.BasicStatusLine
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketException
import java.net.URI
import java.nio.charset.StandardCharsets

class IcyMetadataTest {

    private class FakeCloseableResponse(
        statusCode: Int,
        headers: Map<String, String>,
        body: InputStream
    ) : BasicHttpResponse(BasicStatusLine(HttpVersion.HTTP_1_1, statusCode, "")), CloseableHttpResponse {
        var closed = false

        init {
            headers.forEach { (k, v) -> setHeader(k, v) }
            entity = InputStreamEntity(body)
        }

        override fun close() {
            closed = true
        }
    }

    private fun buildIcyPayload(audioChunks: List<ByteArray>, metadataBlocks: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in audioChunks.indices) {
            out.write(audioChunks[i])
            if (i < metadataBlocks.size) {
                val raw = metadataBlocks[i].toByteArray(StandardCharsets.UTF_8)
                val blocks = if (raw.isEmpty()) 0 else (raw.size + 15) / 16
                out.write(blocks)
                if (blocks > 0) {
                    out.write(raw)
                    val pad = blocks * 16 - raw.size
                    if (pad > 0) out.write(ByteArray(pad))
                }
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `decodeTrack returns IcyHttpAudioTrack for encoded HTTP tracks`() {
        val manager = IcyHttpAudioSourceManager(MediaContainerRegistry.DEFAULT_REGISTRY)
        val info = AudioTrackInfo(
            "Live Radio",
            "Station",
            Long.MAX_VALUE,
            "https://radio.example.com/stream",
            true,
            "https://radio.example.com/stream"
        )
        val descriptor = MediaContainerDescriptor(Mp3ContainerProbe(), null)
        val original = IcyHttpAudioTrack(info, descriptor, manager)
        assertInstanceOf(IcyHttpAudioTrack::class.java, original)

        val baos = ByteArrayOutputStream()
        manager.encodeTrack(original, DataOutputStream(baos))

        val decoded = manager.decodeTrack(info, DataInputStream(ByteArrayInputStream(baos.toByteArray())))
        assertNotNull(decoded)
        assertInstanceOf(IcyHttpAudioTrack::class.java, decoded)
    }

    @Test
    fun `parseInlineBlock preserves apostrophes and strips prefixes`() {
        val fields = IcyMetadataParser.parseInlineBlock(
            "StreamTitle='Now Playing: Don't Stop Me Now ('2022)';StreamUrl='artist=Queen&title=Don%27t+Stop';"
        )
        assertEquals("Now Playing: Don't Stop Me Now ('2022)", fields["StreamTitle"])
        assertEquals("Don't Stop Me Now ('2022)", IcyMetadataParser.cleanStreamTitle(fields["StreamTitle"]))
        val extras = IcyMetadataParser.parseStreamUrlExtras(fields["StreamUrl"])
        assertEquals("Queen", extras["artist"])
        assertEquals("Don't Stop", extras["title"])
    }

    @Test
    fun `IcyStrippingInputStream removes metadata blocks and emits updates`() {
        val chunk1 = byteArrayOf(1, 2, 3, 4)
        val chunk2 = byteArrayOf(5, 6, 7, 8)
        val payload = buildIcyPayload(
            listOf(chunk1, chunk2),
            listOf("StreamTitle='Opick - Syukur Alhamdulillah';")
        )
        val updates = mutableListOf<StreamMetadata>()
        val initial = StreamMetadata(icyName = "Radio Test", icyMetaint = 4)
        val stream = IcyStrippingInputStream(ByteArrayInputStream(payload), 4, initial) { updates.add(it) }

        val readAll = stream.readAllBytes()
        assertArrayEquals(chunk1 + chunk2, readAll)
        assertEquals(1, updates.size)
        assertEquals("Opick - Syukur Alhamdulillah", updates[0].streamTitle)
    }

    @Test
    fun `openWithRedirects follows 302 redirect and sets Icy-MetaData header`() {
        val httpInterface = Mockito.mock(HttpInterface::class.java)
        val requests = mutableListOf<HttpUriRequest>()
        val r1 = FakeCloseableResponse(302, mapOf("Location" to "https://edge2.example.com/live"), ByteArrayInputStream(ByteArray(0)))
        val r2 = FakeCloseableResponse(200, mapOf("icy-name" to "Edge Radio"), ByteArrayInputStream(byteArrayOf(9, 8)))

        Mockito.`when`(httpInterface.execute(Mockito.any())).thenAnswer { inv ->
            val req = inv.getArgument<HttpUriRequest>(0)
            requests.add(req)
            if (requests.size == 1) r1 else r2
        }

        val (resolved, resp) = IcyHttpAudioTrack.openWithRedirects(httpInterface, URI("https://radio.example.com/start"))
        assertEquals(URI("https://edge2.example.com/live"), resolved)
        assertEquals(r2, resp)
        assertTrue(r1.closed)
        assertEquals("1", requests[0].getFirstHeader("Icy-MetaData")?.value)
        assertEquals("1", requests[1].getFirstHeader("Icy-MetaData")?.value)
    }

    @Test
    fun `LiveIcyPersistentStream reconnects on transient SocketException and preserves title`() {
        val httpInterface = Mockito.mock(HttpInterface::class.java)

        val firstPayload = buildIcyPayload(
            listOf(byteArrayOf(10, 11, 12, 13)),
            listOf("StreamTitle='First Song';")
        )
        val failingStream = object : InputStream() {
            private val inner = ByteArrayInputStream(firstPayload)
            override fun read(): Int {
                val v = inner.read()
                if (v < 0) throw SocketException("Connection reset")
                return v
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = inner.read(b, off, len)
                if (n < 0) throw SocketException("Connection reset")
                return n
            }
        }
        val firstResp = FakeCloseableResponse(
            200,
            mapOf("icy-name" to "Test FM", "icy-metaint" to "4"),
            failingStream
        )
        val secondPayload = buildIcyPayload(
            listOf(byteArrayOf(20, 21, 22, 23)),
            listOf("")
        )
        val secondResp = FakeCloseableResponse(
            200,
            mapOf("icy-name" to "Test FM", "icy-metaint" to "4"),
            ByteArrayInputStream(secondPayload)
        )

        Mockito.`when`(httpInterface.execute(Mockito.any())).thenReturn(secondResp)

        val seen = mutableListOf<StreamMetadata>()
        val persistent = LiveIcyPersistentStream(
            httpInterface,
            URI("https://radio.example.com/live"),
            firstResp
        ) { seen.add(it) }

        val buf = ByteArray(8)
        var total = 0
        while (total < buf.size) {
            val n = persistent.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        persistent.close()

        assertEquals(8, total)
        assertArrayEquals(byteArrayOf(10, 11, 12, 13, 20, 21, 22, 23), buf)
        assertTrue(seen.any { it.streamTitle == "First Song" })
        assertEquals("First Song", seen.last().streamTitle)
    }
}
