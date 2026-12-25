package lavalink.server.player

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import io.netty.buffer.ByteBuf
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Per-guild libopus encoder backed by system libopus via JNA so bitrate, VBR,
 * and complexity can be changed live without restarting playback or recompiling
 * LavaPlayer native libraries.
 */
class DynamicOpusEncoder(private val guildId: Long) : Closeable {

    data class BandwidthSnapshot(
        val targetBitrateBps: Int,
        val opusKbps: Double,
        val wireKbps: Double
    )

    private interface OpusLib : Library {
        fun opus_encoder_create(fs: Int, channels: Int, application: Int, error: IntByReference): Pointer?
        fun opus_encoder_destroy(st: Pointer)
        fun opus_encode(st: Pointer, pcm: ByteBuffer, frameSize: Int, data: ByteBuffer, maxDataBytes: Int): Int
        fun opus_encoder_ctl(st: Pointer, request: Int, value: Int): Int
    }

    companion object {
        private val log = LoggerFactory.getLogger(DynamicOpusEncoder::class.java)

        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
        const val FRAME_SIZE = 960
        const val FRAME_BYTES = FRAME_SIZE * CHANNELS * 2
        const val MAX_PACKET_SIZE = 4_000

        const val DEFAULT_BITRATE_BPS = 96_000
        const val MIN_BITRATE_BPS = 8_000
        const val MAX_DISCORD_BITRATE_BPS = 510_000

        private const val OPUS_OK = 0
        private const val OPUS_APPLICATION_AUDIO = 2049
        private const val OPUS_SET_BITRATE_REQUEST = 4002
        private const val OPUS_SET_VBR_REQUEST = 4006
        private const val OPUS_SET_BANDWIDTH_REQUEST = 4008
        private const val OPUS_SET_COMPLEXITY_REQUEST = 4010
        private const val OPUS_SET_INBAND_FEC_REQUEST = 4012
        private const val OPUS_SET_PACKET_LOSS_PERC_REQUEST = 4014
        private const val OPUS_SET_VBR_CONSTRAINT_REQUEST = 4020
        private const val OPUS_SET_SIGNAL_REQUEST = 4024
        private const val OPUS_BANDWIDTH_FULLBAND = 1105
        private const val OPUS_SIGNAL_MUSIC = 3002

        // Estimated RTP + AEAD tag + nonce overhead for Discord rtpsize transport.
        private const val ESTIMATED_WIRE_OVERHEAD_BYTES = 32
        private const val STATS_MIN_WINDOW_NS = 400_000_000L
        private const val STATS_RESET_WINDOW_NS = 2_000_000_000L

        private val opusLib: OpusLib? by lazy { loadOpusLibrary() }

        val isAvailable: Boolean
            get() = opusLib != null

        private fun loadOpusLibrary(): OpusLib? {
            val candidates = listOf("opus", "libopus.so.0", "libopus.so", "libopus-0")
            for (name in candidates) {
                try {
                    val lib = Native.load(name, OpusLib::class.java)
                    val err = IntByReference(0)
                    val testPtr = lib.opus_encoder_create(SAMPLE_RATE, CHANNELS, OPUS_APPLICATION_AUDIO, err)
                    if (testPtr != null && err.value == OPUS_OK) {
                        val rc = lib.opus_encoder_ctl(testPtr, OPUS_SET_BITRATE_REQUEST, DEFAULT_BITRATE_BPS)
                        lib.opus_encoder_destroy(testPtr)
                        if (rc == OPUS_OK) {
                            log.info("Loaded system libopus ({}) for dynamic per-guild bitrate control", name)
                            return lib
                        }
                    } else if (testPtr != null) {
                        lib.opus_encoder_destroy(testPtr)
                    }
                } catch (_: Throwable) {
                    // Try next candidate name.
                }
            }
            log.warn("System libopus not found; falling back to default LavaPlayer Opus encoder")
            return null
        }

        fun normalizeBitrate(rawBps: Int): Int {
            if (rawBps == -1) return MAX_DISCORD_BITRATE_BPS
            return rawBps.coerceIn(MIN_BITRATE_BPS, MAX_DISCORD_BITRATE_BPS)
        }
    }

    private val lib: OpusLib = opusLib ?: error("libopus is not available")
    private var state: Pointer?
    private val outBuffer: ByteBuffer = ByteBuffer.allocateDirect(MAX_PACKET_SIZE)
    private val paddedPcmBuffer: ByteBuffer = ByteBuffer.allocateDirect(FRAME_BYTES)

    @Volatile
    private var targetBitrateBps: Int = DEFAULT_BITRATE_BPS
    private var vbrEnabled: Boolean = true
    private var vbrConstrained: Boolean = true
    private var complexity: Int = 10

    private var windowStartNs: Long = System.nanoTime()
    private var windowOpusBytes: Long = 0
    private var windowWireBytes: Long = 0
    private var windowFrames: Long = 0
    private var lastOpusKbps: Double = 0.0
    private var lastWireKbps: Double = 0.0

    init {
        val err = IntByReference(0)
        val ptr = lib.opus_encoder_create(SAMPLE_RATE, CHANNELS, OPUS_APPLICATION_AUDIO, err)
        if (ptr == null || err.value != OPUS_OK) {
            error("Failed to create libopus encoder for guild $guildId (error=${err.value})")
        }
        state = ptr
        applyAllSettings(ptr)
    }

    private fun applyAllSettings(ptr: Pointer) {
        lib.opus_encoder_ctl(ptr, OPUS_SET_SIGNAL_REQUEST, OPUS_SIGNAL_MUSIC)
        lib.opus_encoder_ctl(ptr, OPUS_SET_BANDWIDTH_REQUEST, OPUS_BANDWIDTH_FULLBAND)
        lib.opus_encoder_ctl(ptr, OPUS_SET_INBAND_FEC_REQUEST, 1)
        lib.opus_encoder_ctl(ptr, OPUS_SET_PACKET_LOSS_PERC_REQUEST, 5)
        lib.opus_encoder_ctl(ptr, OPUS_SET_VBR_REQUEST, if (vbrEnabled) 1 else 0)
        lib.opus_encoder_ctl(ptr, OPUS_SET_VBR_CONSTRAINT_REQUEST, if (vbrConstrained) 1 else 0)
        lib.opus_encoder_ctl(ptr, OPUS_SET_COMPLEXITY_REQUEST, complexity)
        lib.opus_encoder_ctl(ptr, OPUS_SET_BITRATE_REQUEST, targetBitrateBps)
    }

    @Synchronized
    fun configure(
        bitrateBps: Int? = null,
        vbr: Boolean? = null,
        constrained: Boolean? = null,
        encoderComplexity: Int? = null
    ) {
        val ptr = state ?: return
        var resetStats = false

        if (bitrateBps != null) {
            val normalized = normalizeBitrate(bitrateBps)
            if (normalized != targetBitrateBps) {
                val rc = lib.opus_encoder_ctl(ptr, OPUS_SET_BITRATE_REQUEST, normalized)
                if (rc == OPUS_OK) {
                    val prev = targetBitrateBps
                    targetBitrateBps = normalized
                    resetStats = true
                    log.info("Updated Opus bitrate for guild {}: {} bps -> {} bps", guildId, prev, normalized)
                } else {
                    log.warn("OPUS_SET_BITRATE failed for guild {} (value={}, rc={})", guildId, normalized, rc)
                }
            }
        }

        if (vbr != null && vbr != vbrEnabled) {
            val rc = lib.opus_encoder_ctl(ptr, OPUS_SET_VBR_REQUEST, if (vbr) 1 else 0)
            if (rc == OPUS_OK) {
                vbrEnabled = vbr
                resetStats = true
            }
        }

        if (constrained != null && constrained != vbrConstrained) {
            val rc = lib.opus_encoder_ctl(ptr, OPUS_SET_VBR_CONSTRAINT_REQUEST, if (constrained) 1 else 0)
            if (rc == OPUS_OK) {
                vbrConstrained = constrained
                resetStats = true
            }
        }

        if (encoderComplexity != null) {
            val clamped = encoderComplexity.coerceIn(0, 10)
            if (clamped != complexity) {
                val rc = lib.opus_encoder_ctl(ptr, OPUS_SET_COMPLEXITY_REQUEST, clamped)
                if (rc == OPUS_OK) {
                    complexity = clamped
                }
            }
        }

        if (resetStats) {
            windowStartNs = System.nanoTime()
            windowOpusBytes = 0
            windowWireBytes = 0
            windowFrames = 0
        }
    }

    @Synchronized
    fun encode(pcm: ByteBuffer, output: ByteBuf): Int {
        val ptr = state ?: return -1
        val input: ByteBuffer = if (pcm.isDirect && pcm.remaining() == FRAME_BYTES && pcm.position() == 0) {
            pcm
        } else {
            paddedPcmBuffer.clear()
            val copyLen = minOf(pcm.remaining(), FRAME_BYTES)
            val savedLimit = pcm.limit()
            pcm.limit(pcm.position() + copyLen)
            paddedPcmBuffer.put(pcm)
            pcm.limit(savedLimit)
            while (paddedPcmBuffer.position() < FRAME_BYTES) {
                paddedPcmBuffer.put(0.toByte())
            }
            paddedPcmBuffer.flip()
            paddedPcmBuffer
        }

        outBuffer.clear()
        val encodedBytes = lib.opus_encode(ptr, input, FRAME_SIZE, outBuffer, MAX_PACKET_SIZE)
        if (encodedBytes <= 0) {
            log.warn("opus_encode failed for guild {} (rc={})", guildId, encodedBytes)
            return encodedBytes
        }

        outBuffer.position(0)
        outBuffer.limit(encodedBytes)
        output.writeBytes(outBuffer)

        windowOpusBytes += encodedBytes
        windowWireBytes += encodedBytes + ESTIMATED_WIRE_OVERHEAD_BYTES
        windowFrames += 1
        return encodedBytes
    }

    @Synchronized
    fun snapshot(): BandwidthSnapshot {
        val now = System.nanoTime()
        val elapsedNs = now - windowStartNs
        if (elapsedNs >= STATS_MIN_WINDOW_NS && windowFrames > 0) {
            val elapsedSec = elapsedNs / 1_000_000_000.0
            lastOpusKbps = ((windowOpusBytes * 8.0) / elapsedSec / 1000.0 * 10.0).roundToInt() / 10.0
            lastWireKbps = ((windowWireBytes * 8.0) / elapsedSec / 1000.0 * 10.0).roundToInt() / 10.0
            if (elapsedNs >= STATS_RESET_WINDOW_NS) {
                windowStartNs = now
                windowOpusBytes = 0
                windowWireBytes = 0
                windowFrames = 0
            }
        } else if (elapsedNs >= STATS_RESET_WINDOW_NS && windowFrames == 0L) {
            lastOpusKbps = 0.0
            lastWireKbps = 0.0
            windowStartNs = now
        }
        return BandwidthSnapshot(
            targetBitrateBps = targetBitrateBps,
            opusKbps = lastOpusKbps,
            wireKbps = lastWireKbps
        )
    }

    @Synchronized
    override fun close() {
        val ptr = state ?: return
        state = null
        lib.opus_encoder_destroy(ptr)
    }
}
