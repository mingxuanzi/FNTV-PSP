package com.qiaokes.fntv.spatial.ui.player.stereo2d3d

import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.pico.spatial.audio.SpatialAudioTrackExtension
import com.pico.spatial.core.ecs.Entity
import android.media.AudioFormat as PlatformAudioFormat

/**
 * Routes multichannel (5.1/7.1) playback PCM to PICO's spatial AudioTrack
 * renderer anchored to the current spatial container. Stereo/mono tracks stay
 * on the normal stereo path so existing headset playback is unchanged.
 */
@OptIn(UnstableApi::class)
internal class PicoSpatialAudioOutput {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile var enabled: Boolean = true

    @Volatile private var targetEntity: Entity? = null
    private var activeExtension: SpatialAudioTrackExtension? = null
    private var activeTrack: AudioTrack? = null
    private var attachedEntity: Entity? = null
    private var attachedTrack: AudioTrack? = null

    private val trackProvider = object : DefaultAudioSink.AudioTrackProvider {
        override fun getAudioTrack(
            config: AudioSink.AudioTrackConfig,
            attributes: AudioAttributes,
            sessionId: Int,
            context: android.content.Context?,
        ): AudioTrack {
            if (!enabled) {
                return DefaultAudioSink.AudioTrackProvider.DEFAULT
                    .getAudioTrack(config, attributes, sessionId, context)
            }
            val channels = Integer.bitCount(config.channelConfig)
            if (channels <= 2 || config.tunneling || config.offload) {
                return DefaultAudioSink.AudioTrackProvider.DEFAULT
                    .getAudioTrack(config, attributes, sessionId, context)
            }
            return createSpatialTrack(config, attributes, sessionId, channels) ?: run {
                Log.w(TAG, "Spatial track unavailable; using default AudioTrack channels=$channels")
                DefaultAudioSink.AudioTrackProvider.DEFAULT
                    .getAudioTrack(config, attributes, sessionId, context)
            }
        }
    }

    fun audioTrackProvider(): DefaultAudioSink.AudioTrackProvider = trackProvider

    private fun createSpatialTrack(
        config: AudioSink.AudioTrackConfig,
        attributes: AudioAttributes,
        sessionId: Int,
        channels: Int,
    ): AudioTrack? {
        val extension = SpatialAudioTrackExtension()
        return try {
            val platformAttributes = attributes.audioAttributesV21?.audioAttributes
                ?: android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            val builder = AudioTrack.Builder()
                .setAudioAttributes(platformAttributes)
                .setAudioFormat(
                    PlatformAudioFormat.Builder()
                        .setEncoding(config.encoding)
                        .setSampleRate(config.sampleRate)
                        .setChannelMask(config.channelConfig)
                        .build(),
                )
                .setBufferSizeInBytes(config.bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setSessionId(sessionId)
            extension.spatialAudioTrackExtensionConfig(
                SpatialAudioTrackExtension.SpatialAudioMode.OBJECT,
                false,
                builder,
            )
            val track = builder.build()
            mainHandler.post {
                runCatching { activeExtension?.release() }
                activeExtension = extension
                activeTrack = track
                attachedEntity = null
                attachedTrack = null
                attachActiveTrackIfReady()
            }
            track
        } catch (error: Throwable) {
            Log.w(TAG, "PICO spatial audio track creation failed", error)
            null
        }
    }

    fun setTargetEntity(entity: Entity?) {
        targetEntity = entity
        if (Looper.myLooper() == Looper.getMainLooper()) {
            attachActiveTrackIfReady()
        } else {
            mainHandler.post { attachActiveTrackIfReady() }
        }
    }

    private fun attachActiveTrackIfReady() {
        val track = activeTrack ?: return
        val extension = activeExtension ?: return
        val entity = targetEntity
        if (track.state != AudioTrack.STATE_INITIALIZED) return
        if (entity == null) return
        if (attachedEntity === entity && attachedTrack === track) return
        runCatching {
            extension.attachToEntityWithAudioTrack(entity, track)
            val spatialOk = extension.enableSpatialAudio(true, track)
            attachedEntity = entity
            attachedTrack = track
            Log.i(TAG, "PICO spatial audio attached to video entity mode=OBJECT enabled=$spatialOk")
        }.onFailure { error ->
            attachedEntity = null
            attachedTrack = null
            Log.w(TAG, "PICO spatial audio attach failed; channel track continues", error)
        }
    }

    fun release() {
        val finish = {
            runCatching { activeExtension?.release() }
            activeExtension = null
            activeTrack = null
            attachedEntity = null
            attachedTrack = null
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            finish()
        } else {
            mainHandler.post(finish)
        }
    }

    private companion object {
        private const val TAG = "FntvSpatialAudio"
    }
}
