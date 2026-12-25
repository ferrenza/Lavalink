/*
 * Copyright (c) 2021 Freya Arbjerg and contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package lavalink.server.player

import com.sedmelluq.discord.lavaplayer.format.StandardAudioDataFormats
import com.sedmelluq.discord.lavaplayer.player.AudioPlayer
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager
import com.sedmelluq.discord.lavaplayer.player.event.AudioEventAdapter
import com.sedmelluq.discord.lavaplayer.track.AudioTrack
import com.sedmelluq.discord.lavaplayer.track.AudioTrackEndReason
import com.sedmelluq.discord.lavaplayer.track.playback.MutableAudioFrame
import dev.arbjerg.lavalink.api.AudioPluginInfoModifier
import dev.arbjerg.lavalink.api.IPlayer
import dev.arbjerg.lavalink.protocol.v4.StreamMetadata
import io.netty.buffer.ByteBuf
import lavalink.server.config.ServerConfig
import lavalink.server.io.SocketContext
import lavalink.server.io.SocketServer.Companion.sendPlayerUpdate
import lavalink.server.player.filters.FilterChain
import moe.kyokobot.koe.MediaConnection
import moe.kyokobot.koe.codec.CodecInstance
import moe.kyokobot.koe.media.AudioFrameProvider
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class LavalinkPlayer(
    override val socketContext: SocketContext,
    override val guildId: Long,
    private val serverConfig: ServerConfig,
    audioPlayerManager: AudioPlayerManager,
    pluginInfoModifiers: List<AudioPluginInfoModifier>
) : AudioEventAdapter(), IPlayer {
    companion object {
        private val log = LoggerFactory.getLogger(LavalinkPlayer::class.java)
        private val FRAME_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(20)
        private val KEEPALIVE_TICK_MS = 100L
        private val POLL_IDLE_THRESHOLD_NANOS = TimeUnit.SECONDS.toNanos(3)
        private const val MAX_DRAIN_FRAMES_PER_TICK = 5
    }

    private val dynamicEncoder: DynamicOpusEncoder? =
        if (audioPlayerManager.configuration.outputFormat == StandardAudioDataFormats.DISCORD_PCM_S16_LE && DynamicOpusEncoder.isAvailable) {
            DynamicOpusEncoder(guildId)
        } else {
            null
        }
    private val buffer: ByteBuffer = if (dynamicEncoder != null) {
        ByteBuffer.allocateDirect(StandardAudioDataFormats.DISCORD_PCM_S16_LE.maximumChunkSize())
    } else {
        ByteBuffer.allocate(StandardAudioDataFormats.DISCORD_OPUS.maximumChunkSize())
    }
    private val mutableFrame = MutableAudioFrame().apply { setBuffer(buffer) }
    private val drainBuffer: ByteBuffer = ByteBuffer.allocate(buffer.capacity())
    private val drainFrame = MutableAudioFrame().apply { setBuffer(drainBuffer) }

    private val pollLock = Any()
    @Volatile
    private var lastPollNanos: Long = System.nanoTime()
    @Volatile
    private var activeProvider: Provider? = null
    private var nextDrainNanos: Long = 0L
    private var draining: Boolean = false

    val audioLossCounter = AudioLossCounter()
    var endMarkerHit = false
    var filters: FilterChain = FilterChain()
        set(value) {
            audioPlayer.setFilterFactory(value.takeIf { it.isEnabled })
            field = value
        }

    override val audioPlayer: AudioPlayer = audioPlayerManager.createPlayer().also {
        it.addListener(this)
        it.addListener(EventEmitter(audioPlayerManager, this, pluginInfoModifiers))
        it.addListener(audioLossCounter)
    }

    private var updateFuture: ScheduledFuture<*>? = null
    private var keepAliveFuture: ScheduledFuture<*>? = null
    @Volatile
    private var streamMetadata: StreamMetadata? = null

    override val isPlaying: Boolean
        get() = audioPlayer.playingTrack != null && !audioPlayer.isPaused

    override val track: AudioTrack?
        get() = audioPlayer.playingTrack

    fun applyAudioConfig(
        bitrateBps: Int? = null,
        vbr: Boolean? = null,
        constrained: Boolean? = null,
        encoderComplexity: Int? = null
    ) {
        dynamicEncoder?.configure(bitrateBps, vbr, constrained, encoderComplexity)
    }

    fun audioBandwidthSnapshot(): DynamicOpusEncoder.BandwidthSnapshot? {
        return dynamicEncoder?.snapshot()
    }

    fun streamMetadataSnapshot(): StreamMetadata? {
        return streamMetadata
    }

    private fun handleStreamMetadata(track: AudioTrack, metadata: StreamMetadata) {
        if (audioPlayer.playingTrack !== track) {
            return
        }
        if (metadata != streamMetadata) {
            streamMetadata = metadata
            sendPlayerUpdate(socketContext, this)
        }
    }

    fun destroy() {
        keepAliveFuture?.cancel(false)
        updateFuture?.cancel(false)
        (audioPlayer.playingTrack as? IcyHttpAudioTrack)?.setMetadataListener(null)
        activeProvider = null
        streamMetadata = null
        audioPlayer.destroy()
        dynamicEncoder?.close()
    }

    fun provideTo(connection: MediaConnection) {
        val provider = Provider()
        synchronized(pollLock) {
            activeProvider = provider
            lastPollNanos = System.nanoTime()
            draining = false
            nextDrainNanos = 0L
        }
        connection.audioSender = provider
    }


    override fun play(track: AudioTrack) {
        val previous = audioPlayer.playingTrack
        if (previous is IcyHttpAudioTrack) {
            previous.setMetadataListener(null)
        }
        streamMetadata = null
        if (track is IcyHttpAudioTrack) {
            track.setMetadataListener { meta -> handleStreamMetadata(track, meta) }
        }
        audioPlayer.playTrack(track)
        sendPlayerUpdate(socketContext, this)
    }

    override fun stop() {
        audioPlayer.stopTrack()
    }

    override fun setPause(pause: Boolean) {
        audioPlayer.isPaused = pause
    }

    override fun seekTo(position: Long) {
        val track = audioPlayer.playingTrack ?: throw RuntimeException("Can't seek when not playing anything")
        track.position = position
    }

    override fun setVolume(volume: Int) {
        audioPlayer.volume = volume
    }

    override fun onTrackEnd(player: AudioPlayer, track: AudioTrack, endReason: AudioTrackEndReason) {
        // 2025-07-31 changed from !! to ? due to possible race condition (or general condition) where
        // updateFuture has not be initialised yet somehow.
        updateFuture?.cancel(false)
        keepAliveFuture?.cancel(false)
        if (track is IcyHttpAudioTrack) {
            track.setMetadataListener(null)
        }
        if (endReason != AudioTrackEndReason.REPLACED) {
            streamMetadata = null
        }
        synchronized(pollLock) {
            draining = false
            nextDrainNanos = 0L
        }
    }

    override fun onTrackStart(player: AudioPlayer, track: AudioTrack) {
        synchronized(pollLock) {
            lastPollNanos = System.nanoTime()
            draining = false
            nextDrainNanos = 0L
        }

        if (updateFuture?.isCancelled != false) {
            updateFuture = socketContext.playerUpdateService.scheduleAtFixedRate(
                { sendPlayerUpdate(socketContext, this) },
                0,
                serverConfig.playerUpdateInterval.toLong(),
                TimeUnit.SECONDS
            )
        }

        if (keepAliveFuture?.isCancelled != false) {
            keepAliveFuture = socketContext.playerUpdateService.scheduleAtFixedRate(
                { runKeepAliveTick() },
                KEEPALIVE_TICK_MS,
                KEEPALIVE_TICK_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    /**
     * When Koe pauses frame polling while waiting for a DAVE E2EE key (for example
     * when the bot is alone in a voice channel), advance and discard PCM frames on a
     * paced schedule without running Opus encoding or sending unencrypted audio.
     * This prevents Lavaplayer's 1-minute idle cleanup from aborting the track.
     */
    private fun runKeepAliveTick() {
        try {
            if (audioPlayer.playingTrack == null) {
                return
            }

            val conn = socketContext.koe.getConnection(guildId)
            val provider = activeProvider
            if (conn == null || provider == null || conn.gatewayConnection?.isOpen != true || conn.audioSender !== provider) {
                synchronized(pollLock) {
                    draining = false
                    nextDrainNanos = 0L
                }
                return
            }

            val now = System.nanoTime()
            synchronized(pollLock) {
                if (now - lastPollNanos < POLL_IDLE_THRESHOLD_NANOS) {
                    if (draining) {
                        draining = false
                        nextDrainNanos = 0L
                        log.debug("Frame polling resumed for guild {}; stopping keepalive drain", guildId)
                    }
                    return
                }

                if (!draining) {
                    draining = true
                    nextDrainNanos = now - FRAME_INTERVAL_NANOS
                    log.debug("Frame polling idle for guild {} (DAVE pending); starting keepalive drain", guildId)
                }

                if (audioPlayer.isPaused) {
                    // Updating lastRequestTime keeps paused tracks alive without advancing audio.
                    audioPlayer.provide(drainFrame)
                    nextDrainNanos = now + FRAME_INTERVAL_NANOS
                    return
                }

                var drained = 0
                while (drained < MAX_DRAIN_FRAMES_PER_TICK && now >= nextDrainNanos) {
                    nextDrainNanos += FRAME_INTERVAL_NANOS
                    drained += 1
                    drainBuffer.clear()
                    if (!audioPlayer.provide(drainFrame)) {
                        break
                    }
                }

                if (now - nextDrainNanos > FRAME_INTERVAL_NANOS * MAX_DRAIN_FRAMES_PER_TICK) {
                    nextDrainNanos = now
                }
            }
        } catch (t: Throwable) {
            log.debug("Keepalive drain tick warning for guild {}: {}", guildId, t.message)
        }
    }

    private inner class Provider : AudioFrameProvider {

        override fun onCodecChanged(codec: CodecInstance) {
        }

        override fun dispose() {}

        override fun canProvide(): Boolean {
            synchronized(pollLock) {
                lastPollNanos = System.nanoTime()
                draining = false
                nextDrainNanos = 0L
                return audioPlayer.provide(mutableFrame).also { provided ->
                    if (!provided) {
                        audioLossCounter.onLoss()
                    }
                }
            }
        }

        override fun provideFrame(buf: ByteBuf): Boolean {
            val encoder = dynamicEncoder
            return if (encoder != null) {
                val pcm = buffer.flip()
                if (pcm.remaining() == 0) {
                    audioLossCounter.onLoss()
                    false
                } else if (encoder.encode(pcm, buf) > 0) {
                    audioLossCounter.onSuccess()
                    true
                } else {
                    audioLossCounter.onLoss()
                    false
                }
            } else {
                audioLossCounter.onSuccess()
                buf.writeBytes(buffer.flip())
                true
            }
        }
    }
}
