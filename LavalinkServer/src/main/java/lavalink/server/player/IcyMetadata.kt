package lavalink.server.player

import com.sedmelluq.discord.lavaplayer.container.MediaContainerDescriptor
import com.sedmelluq.discord.lavaplayer.container.MediaContainerRegistry
import com.sedmelluq.discord.lavaplayer.source.http.HttpAudioSourceManager
import com.sedmelluq.discord.lavaplayer.source.http.HttpAudioTrack
import com.sedmelluq.discord.lavaplayer.tools.Units
import com.sedmelluq.discord.lavaplayer.tools.io.HttpClientTools
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface
import com.sedmelluq.discord.lavaplayer.tools.io.PersistentHttpStream
import com.sedmelluq.discord.lavaplayer.tools.io.SeekableInputStream
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo
import com.sedmelluq.discord.lavaplayer.track.InternalAudioTrack
import com.sedmelluq.discord.lavaplayer.track.info.AudioTrackInfoProvider
import com.sedmelluq.discord.lavaplayer.track.playback.LocalAudioTrackExecutor
import dev.arbjerg.lavalink.protocol.v4.StreamMetadata
import org.apache.http.ConnectionClosedException
import org.apache.http.HttpResponse
import org.apache.http.client.methods.CloseableHttpResponse
import org.apache.http.client.methods.HttpGet
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.DataInput
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Parses Icecast/Shoutcast headers and inline icy-metaint metadata blocks,
 * handling apostrophes in titles, UTF-8 BOM, Latin-1 fallback, empty updates,
 * "Now Playing :" prefixes, and structured query parameters in StreamUrl.
 */
object IcyMetadataParser {
    private val NOW_PLAYING_PREFIX = Regex("^(?:now\\s+playing\\s*[:\\-]\\s*)", RegexOption.IGNORE_CASE)
    private val MULTI_SPACE = Regex("\\s+")

    fun decodeBytes(raw: ByteArray, length: Int = raw.size): String {
        var end = length
        while (end > 0 && raw[end - 1].toInt() == 0) {
            end -= 1
        }
        if (end <= 0) return ""
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(raw, 0, end)).toString()
        } catch (_: CharacterCodingException) {
            String(raw, 0, end, StandardCharsets.ISO_8859_1)
        }
    }

    fun cleanText(value: String?): String? {
        if (value == null) return null
        val cleaned = value
            .replace("\uFEFF", "")
            .replace("\u0000", "")
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .replace(MULTI_SPACE, " ")
            .trim()
        return cleaned.ifEmpty { null }
    }

    fun cleanStreamTitle(value: String?): String? {
        val base = cleanText(value) ?: return null
        val stripped = base.replace(NOW_PLAYING_PREFIX, "").trim()
        return stripped.ifEmpty { null }
    }

    /**
     * Extracts single-quoted ICY fields such as StreamTitle='...'; without
     * truncating on apostrophes inside titles (for example "Don't" or "('2022)").
     */
    fun parseInlineBlock(raw: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var idx = 0
        val len = raw.length
        while (idx < len) {
            while (idx < len && (raw[idx] == ' ' || raw[idx] == ';' || raw[idx] == '\u0000')) {
                idx += 1
            }
            if (idx >= len) break
            val eq = raw.indexOf('=', idx)
            if (eq == -1) break
            val key = raw.substring(idx, eq).trim()
            var valStart = eq + 1
            if (valStart < len && raw[valStart] == '\'') {
                valStart += 1
                var endQuote = raw.indexOf("';", valStart)
                if (endQuote == -1) {
                    val lastQuote = raw.lastIndexOf('\'')
                    endQuote = if (lastQuote >= valStart) lastQuote else len
                }
                val value = raw.substring(valStart, endQuote)
                if (key.isNotEmpty()) {
                    result[key] = value
                }
                idx = if (endQuote + 2 <= len && raw.startsWith("';", endQuote)) endQuote + 2 else endQuote + 1
            } else {
                val semi = raw.indexOf(';', valStart)
                val endVal = if (semi == -1) len else semi
                if (key.isNotEmpty()) {
                    result[key] = raw.substring(valStart, endVal)
                }
                idx = endVal + 1
            }
        }
        return result
    }

    fun parseStreamUrlExtras(streamUrl: String?): Map<String, String> {
        val raw = cleanText(streamUrl) ?: return emptyMap()
        if (!raw.contains('=')) return emptyMap()
        val query = if (raw.contains('?')) raw.substringAfter('?') else raw.trimStart('&')
        val out = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = pair.substring(0, eq).trim().lowercase()
            val vRaw = pair.substring(eq + 1)
            val v = try {
                cleanText(URLDecoder.decode(vRaw, StandardCharsets.UTF_8))
            } catch (_: IllegalArgumentException) {
                cleanText(vRaw)
            }
            if (v != null) {
                out[k] = v
            }
        }
        return out
    }

    fun fromHeaders(response: HttpResponse, metaint: Int?): StreamMetadata {
        fun header(name: String): String? = cleanText(response.getFirstHeader(name)?.value)
        val br = header("icy-br")?.toIntOrNull()?.takeIf { it > 0 }
        return StreamMetadata(
            icyName = header("icy-name"),
            icyDescription = header("icy-description"),
            icyGenre = header("icy-genre"),
            icyBitrate = br,
            icyUrl = header("icy-url"),
            icyMetaint = metaint?.takeIf { it > 0 }
        )
    }

    /**
     * Merges refreshed ICY response headers after a stream reconnect without
     * wiping the last known track title or artwork metadata.
     */
    fun mergeHeaders(current: StreamMetadata?, headerMeta: StreamMetadata): StreamMetadata {
        if (current == null) return headerMeta
        return current.copy(
            icyName = headerMeta.icyName ?: current.icyName,
            icyDescription = headerMeta.icyDescription ?: current.icyDescription,
            icyGenre = headerMeta.icyGenre ?: current.icyGenre,
            icyBitrate = headerMeta.icyBitrate ?: current.icyBitrate,
            icyUrl = headerMeta.icyUrl ?: current.icyUrl,
            icyMetaint = headerMeta.icyMetaint ?: current.icyMetaint
        )
    }

    fun mergeInline(current: StreamMetadata, rawBytes: ByteArray, length: Int): StreamMetadata? {
        val decoded = decodeBytes(rawBytes, length)
        if (decoded.isBlank()) return null
        val fields = parseInlineBlock(decoded)
        if (fields.isEmpty()) return null

        val rawTitle = fields.entries.firstOrNull { it.key.equals("StreamTitle", ignoreCase = true) }?.value
        val rawUrl = fields.entries.firstOrNull { it.key.equals("StreamUrl", ignoreCase = true) }?.value
        val newTitle = cleanStreamTitle(rawTitle)
        val newUrl = cleanText(rawUrl)
        val extras = parseStreamUrlExtras(newUrl)

        val extraArtist = extras["artist"]
        val extraTitle = extras["title"]
        val resolvedTitle = newTitle ?: if (extraArtist != null && extraTitle != null) "$extraArtist - $extraTitle" else extraTitle
        val titleChanged = resolvedTitle != null && resolvedTitle != current.streamTitle
        val updated = current.copy(
            // Preserve the last non-empty title across empty ad-break metadata blocks.
            streamTitle = resolvedTitle ?: current.streamTitle,
            streamUrl = newUrl ?: if (titleChanged) null else current.streamUrl,
            artist = extraArtist ?: if (titleChanged) null else current.artist,
            album = extras["album"] ?: if (titleChanged) null else current.album,
            artworkUrl = extras["picture"] ?: extras["artwork"] ?: if (titleChanged) null else current.artworkUrl
        )
        return if (updated != current) updated else null
    }
}

/**
 * Strips interleaved Icecast/Shoutcast metadata blocks every [metaint] audio bytes
 * so decoders only receive valid audio bytes while emitting parsed updates.
 */
class IcyStrippingInputStream(
    input: InputStream,
    private val metaint: Int,
    initialMetadata: StreamMetadata,
    private val onMetadata: (StreamMetadata) -> Unit
) : FilterInputStream(input) {
    private var bytesUntilMeta = metaint
    private var currentMeta = initialMetadata
    private val metaBuf = ByteArray(255 * 16)

    override fun read(): Int {
        if (bytesUntilMeta == 0) {
            if (!readMetadataBlock()) return -1
        }
        val b = super.read()
        if (b >= 0) {
            bytesUntilMeta -= 1
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (bytesUntilMeta == 0) {
            if (!readMetadataBlock()) return -1
        }
        val toRead = minOf(len, bytesUntilMeta)
        val n = super.read(b, off, toRead)
        if (n > 0) {
            bytesUntilMeta -= n
        }
        return n
    }

    override fun skip(n: Long): Long {
        if (n <= 0L) return 0L
        val temp = ByteArray(minOf(n, 4096L).toInt())
        var skipped = 0L
        while (skipped < n) {
            val read = read(temp, 0, minOf(temp.size.toLong(), n - skipped).toInt())
            if (read <= 0) break
            skipped += read
        }
        return skipped
    }

    override fun markSupported(): Boolean = false

    private fun readMetadataBlock(): Boolean {
        val lenByte = super.read()
        if (lenByte < 0) return false
        val metaLen = lenByte * 16
        if (metaLen > 0) {
            var offset = 0
            while (offset < metaLen) {
                val n = super.read(metaBuf, offset, metaLen - offset)
                if (n < 0) return false
                offset += n
            }
            val updated = IcyMetadataParser.mergeInline(currentMeta, metaBuf, metaLen)
            if (updated != null) {
                currentMeta = updated
                onMetadata(updated)
            }
        }
        bytesUntilMeta = metaint
        return true
    }
}

internal class LiveIcyPersistentStream(
    private val httpInterface: HttpInterface,
    private val initialUri: URI,
    initialResponse: CloseableHttpResponse,
    contentLength: Long = Units.CONTENT_LENGTH_UNKNOWN,
    private val onMetadata: (StreamMetadata) -> Unit
) : SeekableInputStream(contentLength, 0L) {
    companion object {
        private val log = LoggerFactory.getLogger(LiveIcyPersistentStream::class.java)
        private const val MAX_RECONNECT_ATTEMPTS = 3
        private const val STREAM_BUFFER_BYTES = 8192
    }

    private var position = 0L
    private var currentResponse: CloseableHttpResponse? = null
    private var currentStream: InputStream? = null
    private var lastMetadata: StreamMetadata? = null
    private var consecutiveFailures = 0
    @Volatile
    private var closed = false

    init {
        attachResponse(initialResponse)
    }

    private fun attachResponse(response: CloseableHttpResponse) {
        val rawMetaint = response.getFirstHeader("icy-metaint")?.value?.trim()?.toIntOrNull()
        val metaint = rawMetaint?.takeIf { it in 1..IcyHttpAudioTrack.MAX_ICY_METAINT }
        val hasIcyHeader = response.allHeaders.any { it.name.startsWith("icy-", ignoreCase = true) }
        val headerMeta = IcyMetadataParser.fromHeaders(response, metaint)
        val mergedMeta = IcyMetadataParser.mergeHeaders(lastMetadata, headerMeta)

        val entityStream = response.entity?.content
            ?: run {
                response.close()
                throw IOException("Empty response body for $initialUri")
            }

        if (hasIcyHeader || metaint != null) {
            if (mergedMeta != lastMetadata) {
                lastMetadata = mergedMeta
                onMetadata(mergedMeta)
            }
        }

        val buffered = BufferedInputStream(entityStream, STREAM_BUFFER_BYTES)
        currentResponse = response
        currentStream = if (metaint != null) {
            IcyStrippingInputStream(buffered, metaint, mergedMeta) { updated ->
                lastMetadata = updated
                onMetadata(updated)
            }
        } else {
            buffered
        }
    }

    private fun isRetriable(error: IOException): Boolean {
        return HttpClientTools.isRetriableNetworkException(error) ||
            error is SocketException ||
            error is SocketTimeoutException ||
            error is EOFException ||
            error is ConnectionClosedException
    }

    private fun closeCurrent() {
        try {
            currentStream?.close()
        } catch (_: IOException) {
            // Ignore close errors during reconnect or shutdown.
        } finally {
            currentStream = null
        }
        try {
            currentResponse?.close()
        } catch (_: IOException) {
            // Ignore close errors during reconnect or shutdown.
        } finally {
            currentResponse = null
        }
    }

    private fun reconnect(cause: IOException): Boolean {
        if (closed || !isRetriable(cause)) {
            return false
        }
        var lastError: IOException = cause
        while (!closed && consecutiveFailures < MAX_RECONNECT_ATTEMPTS) {
            consecutiveFailures += 1
            closeCurrent()
            val backoffMs = 250L * consecutiveFailures
            log.debug(
                "Reconnecting live ICY stream {} (attempt {}/{}) after {}: {}",
                initialUri,
                consecutiveFailures,
                MAX_RECONNECT_ATTEMPTS,
                lastError.javaClass.simpleName,
                lastError.message
            )
            try {
                Thread.sleep(backoffMs)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while reconnecting ICY stream $initialUri", ie)
            }
            if (closed) {
                return false
            }
            try {
                val (_, freshResponse) = IcyHttpAudioTrack.openWithRedirects(httpInterface, initialUri, sendIcyHeader = true)
                attachResponse(freshResponse)
                return true
            } catch (e: IOException) {
                lastError = e
                if (!isRetriable(e)) {
                    throw e
                }
            }
        }
        throw lastError
    }

    override fun getPosition(): Long = position

    override fun canSeekHard(): Boolean = false

    override fun seekHard(position: Long) {
        throw IOException("Seeking is not supported on live ICY streams")
    }

    override fun getTrackInfoProviders(): List<AudioTrackInfoProvider> = emptyList()

    override fun read(): Int {
        while (true) {
            val stream = currentStream ?: return -1
            try {
                val b = stream.read()
                if (b >= 0) {
                    consecutiveFailures = 0
                    position += 1L
                }
                return b
            } catch (e: IOException) {
                if (!reconnect(e)) throw e
            }
        }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            val stream = currentStream ?: return -1
            try {
                val n = stream.read(b, off, len)
                if (n > 0) {
                    consecutiveFailures = 0
                    position += n.toLong()
                }
                return n
            } catch (e: IOException) {
                if (!reconnect(e)) throw e
            }
        }
    }

    override fun close() {
        closed = true
        closeCurrent()
    }
}

class IcyHttpAudioTrack(
    trackInfo: AudioTrackInfo,
    containerDescriptor: MediaContainerDescriptor,
    private val icySourceManager: HttpAudioSourceManager
) : HttpAudioTrack(trackInfo, containerDescriptor, icySourceManager) {
    companion object {
        private val log = LoggerFactory.getLogger(IcyHttpAudioTrack::class.java)
        internal const val MAX_ICY_METAINT = 1_048_576
        private const val MAX_REDIRECTS = 5
        private val PLAYLIST_EXT = Regex("\\.(?:m3u8?|mpd|pls|ts)(?:$|[?#])", RegexOption.IGNORE_CASE)
        private val PLAYLIST_CONTENT_TYPES = setOf(
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "audio/mpegurl",
            "audio/x-mpegurl",
            "audio/vnd.apple.mpegurl",
            "audio/x-scpls",
            "application/pls+xml",
            "application/dash+xml"
        )

        internal fun openWithRedirects(
            httpInterface: HttpInterface,
            initialUri: URI,
            sendIcyHeader: Boolean = true
        ): Pair<URI, CloseableHttpResponse> {
            var currentUri = initialUri
            for (hop in 0..MAX_REDIRECTS) {
                val request = HttpGet(currentUri).apply {
                    if (sendIcyHeader) {
                        setHeader("Icy-MetaData", "1")
                    }
                }
                val response = httpInterface.execute(request)
                val redirect = HttpClientTools.getRedirectLocation(currentUri.toString(), response)
                if (redirect != null) {
                    response.close()
                    if (hop == MAX_REDIRECTS) {
                        throw IOException("Too many redirects (>$MAX_REDIRECTS) for $initialUri")
                    }
                    currentUri = URI(redirect)
                    continue
                }
                val statusCode = response.statusLine.statusCode
                if (!HttpClientTools.isSuccessWithContent(statusCode)) {
                    response.close()
                    throw IOException("HTTP stream returned status $statusCode for $currentUri")
                }
                return currentUri to response
            }
            throw IOException("Too many redirects for $initialUri")
        }
    }

    @Volatile
    private var metadataListener: ((StreamMetadata) -> Unit)? = null

    fun setMetadataListener(listener: ((StreamMetadata) -> Unit)?) {
        metadataListener = listener
    }

    override fun process(localExecutor: LocalAudioTrackExecutor) {
        val identifier = trackInfo.identifier
        val uri = URI(identifier)
        val isPlaylistOrSegment = PLAYLIST_EXT.containsMatchIn(identifier)

        icySourceManager.httpInterface.use { httpInterface ->
            if (isPlaylistOrSegment) {
                PersistentHttpStream(httpInterface, uri, Units.CONTENT_LENGTH_UNKNOWN).use { stream ->
                    processDelegate(containerTrackFactory.createTrack(trackInfo, stream) as InternalAudioTrack, localExecutor)
                }
                return
            }

            val (resolvedUri, response) = openWithRedirects(httpInterface, uri, sendIcyHeader = true)

            val contentType = response.getFirstHeader("Content-Type")?.value
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
            if (contentType != null && contentType in PLAYLIST_CONTENT_TYPES) {
                response.close()
                PersistentHttpStream(httpInterface, resolvedUri, Units.CONTENT_LENGTH_UNKNOWN).use { stream ->
                    processDelegate(containerTrackFactory.createTrack(trackInfo, stream) as InternalAudioTrack, localExecutor)
                }
                return
            }

            val rawMetaint = response.getFirstHeader("icy-metaint")?.value?.trim()?.toIntOrNull()
            val metaint = rawMetaint?.takeIf { it in 1..MAX_ICY_METAINT }
            val hasIcyHeader = response.allHeaders.any { it.name.startsWith("icy-", ignoreCase = true) }
            val contentLength = response.getFirstHeader("Content-Length")?.value?.trim()?.toLongOrNull() ?: Units.CONTENT_LENGTH_UNKNOWN

            // Normal seekable HTTP media files fall back to PersistentHttpStream for Range seeking.
            if (metaint == null && !hasIcyHeader && contentLength > 0L) {
                response.close()
                PersistentHttpStream(httpInterface, resolvedUri, contentLength).use { stream ->
                    processDelegate(containerTrackFactory.createTrack(trackInfo, stream) as InternalAudioTrack, localExecutor)
                }
                return
            }

            if (hasIcyHeader || metaint != null) {
                log.debug(
                    "Opened ICY stream url={} resolved={} metaint={} icyName={}",
                    identifier,
                    resolvedUri,
                    metaint,
                    response.getFirstHeader("icy-name")?.value
                )
            }

            LiveIcyPersistentStream(httpInterface, uri, response, contentLength) { updated ->
                metadataListener?.invoke(updated)
            }.use { seekable ->
                processDelegate(containerTrackFactory.createTrack(trackInfo, seekable) as InternalAudioTrack, localExecutor)
            }
        }
    }

    override fun makeShallowClone(): AudioTrack {
        return IcyHttpAudioTrack(trackInfo, containerTrackFactory, icySourceManager).also {
            it.metadataListener = metadataListener
        }
    }
}

class IcyHttpAudioSourceManager(containerRegistry: MediaContainerRegistry) : HttpAudioSourceManager(containerRegistry) {
    companion object {
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36 Edg/159.0.0.0"
    }

    init {
        configureBuilder { it.setUserAgent(DEFAULT_USER_AGENT) }
    }

    override fun createTrack(trackInfo: AudioTrackInfo, containerDescriptor: MediaContainerDescriptor): AudioTrack {
        return IcyHttpAudioTrack(trackInfo, containerDescriptor, this)
    }

    override fun decodeTrack(trackInfo: AudioTrackInfo, input: DataInput): AudioTrack? {
        val containerTrackFactory = decodeTrackFactory(input)
        return if (containerTrackFactory != null) {
            createTrack(trackInfo, containerTrackFactory)
        } else {
            null
        }
    }
}
