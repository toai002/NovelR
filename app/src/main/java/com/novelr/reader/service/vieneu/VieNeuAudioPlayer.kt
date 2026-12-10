package com.novelr.reader.service.vieneu

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class VieNeuAudioPlayer(
    private val scope: CoroutineScope,
    private val audioSessionId: Int = 0
) {
    companion object {
        private const val TAG = "VieNeuAudioPlayer"
        private const val CHUNK_SIZE_24K = 2048
        private const val CHUNK_SIZE_48K = 4096
    }

    private val channelConfig = AudioFormat.CHANNEL_OUT_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    @Volatile
    private var currentTrackSampleRate: Int = VieNeuConstants.SAMPLE_RATE

    @Volatile
    private var currentMinBufferSize: Int =
        AudioTrack.getMinBufferSize(VieNeuConstants.SAMPLE_RATE, channelConfig, audioFormat).coerceAtLeast(4096)

    @Volatile
    private var audioTrack: AudioTrack? = null

    private var playbackJob: Job? = null
    private val isPaused = AtomicBoolean(false)
    private val isActiveSession = AtomicBoolean(false)
    private val sessionIdGenerator = AtomicLong(0L)

    init {
        ensureAudioTrack(VieNeuConstants.SAMPLE_RATE)
    }

    @Synchronized
    private fun ensureAudioTrack(targetSampleRate: Int = currentTrackSampleRate): AudioTrack? {
        val current = audioTrack
        if (current != null &&
            current.state == AudioTrack.STATE_INITIALIZED &&
            currentTrackSampleRate == targetSampleRate
        ) {
            return current
        }
        try {
            current?.release()
        } catch (_: Exception) {}

        return try {
            val minFloor = if (targetSampleRate >= 48000) 8192 else 4096
            val minBuf = AudioTrack.getMinBufferSize(targetSampleRate, channelConfig, audioFormat)
                .coerceAtLeast(minFloor)
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(audioFormat)
                        .setSampleRate(targetSampleRate)
                        .setChannelMask(channelConfig)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (audioSessionId > 0) {
                builder.setSessionId(audioSessionId)
            }
            builder.build().also {
                audioTrack = it
                currentTrackSampleRate = targetSampleRate
                currentMinBufferSize = minBuf
            }
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi tạo AudioTrack (${targetSampleRate}Hz): ${e.message}", e)
            null
        }
    }

    fun isPausedMidSentence(): Boolean = isActiveSession.get() && isPaused.get()

    /**
     * Phát một mảng PCM Audio đã có sẵn trong RAM cache (hỗ trợ cả 24kHz và 48kHz HD).
     */
    fun playPcm(
        pcmData: ShortArray,
        sampleRate: Int = VieNeuConstants.SAMPLE_RATE,
        onStart: () -> Unit,
        onCompleted: () -> Unit
    ) {
        stop()
        if (pcmData.isEmpty()) {
            onCompleted()
            return
        }

        val currentSessionId = sessionIdGenerator.incrementAndGet()
        isActiveSession.set(true)
        isPaused.set(false)
        val chunkSize = if (sampleRate >= 48000) CHUNK_SIZE_48K else CHUNK_SIZE_24K

        playbackJob = scope.launch(Dispatchers.IO) {
            val track = ensureAudioTrack(sampleRate) ?: return@launch
            try {
                track.play()
                onStart()

                val completedNormally = writePcmBuffer(track, pcmData, currentSessionId, chunkSize)
                if (completedNormally && isActive && sessionIdGenerator.get() == currentSessionId && !isPaused.get()) {
                    val drainMs = (currentMinBufferSize.toFloat() / (sampleRate * 2) * 1000).toLong()
                    delay(drainMs.coerceIn(40L, 160L))
                    if (isActive && sessionIdGenerator.get() == currentSessionId && !isPaused.get()) {
                        isActiveSession.set(false)
                        onCompleted()
                    }
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                Log.e(TAG, "Lỗi trong khi phát AudioTrack: ${e.message}", e)
            } finally {
                if (sessionIdGenerator.get() == currentSessionId) {
                    isActiveSession.set(false)
                }
            }
        }
    }

    /**
     * Phát Streaming theo từng mệnh đề / khung codec (hỗ trợ cả 24kHz và 48kHz HD):
     * Ngay khi gói PCM đầu tiên được gửi vào [clauseChannel] (~0.4–0.7 giây), AudioTrack lập tức phát ra tiếng
     * trong khi các phần sau của câu tiếp tục chảy vào channel mà không cần chờ hết cả câu.
     */
    fun playStreamingClauses(
        clauseChannel: ReceiveChannel<ShortArray>,
        sampleRate: Int = VieNeuConstants.SAMPLE_RATE,
        onStart: () -> Unit,
        onCompleted: () -> Unit,
        onEmptyFallback: () -> Unit
    ) {
        stop()

        val currentSessionId = sessionIdGenerator.incrementAndGet()
        isActiveSession.set(true)
        isPaused.set(false)
        val chunkSize = if (sampleRate >= 48000) CHUNK_SIZE_48K else CHUNK_SIZE_24K

        playbackJob = scope.launch(Dispatchers.IO) {
            val track = ensureAudioTrack(sampleRate) ?: run {
                onEmptyFallback()
                return@launch
            }
            var hasStartedPlaying = false
            var allChunksWritten = true

            try {
                for (clausePcm in clauseChannel) {
                    if (!isActive || sessionIdGenerator.get() != currentSessionId) {
                        allChunksWritten = false
                        break
                    }
                    if (clausePcm.isEmpty()) continue

                    if (!hasStartedPlaying) {
                        hasStartedPlaying = true
                        track.play()
                        onStart()
                    }

                    val finishedChunk = writePcmBuffer(track, clausePcm, currentSessionId, chunkSize)
                    if (!finishedChunk) {
                        allChunksWritten = false
                        break
                    }
                }

                if (!hasStartedPlaying) {
                    if (isActive && sessionIdGenerator.get() == currentSessionId) {
                        isActiveSession.set(false)
                        onEmptyFallback()
                    }
                    return@launch
                }

                if (allChunksWritten && isActive && sessionIdGenerator.get() == currentSessionId && !isPaused.get()) {
                    val drainMs = (currentMinBufferSize.toFloat() / (sampleRate * 2) * 1000).toLong()
                    delay(drainMs.coerceIn(40L, 160L))
                    if (isActive && sessionIdGenerator.get() == currentSessionId && !isPaused.get()) {
                        isActiveSession.set(false)
                        onCompleted()
                    }
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                Log.e(TAG, "Lỗi khi phát Streaming AudioTrack: ${e.message}", e)
            } finally {
                clauseChannel.cancel()
                if (sessionIdGenerator.get() == currentSessionId) {
                    isActiveSession.set(false)
                }
            }
        }
    }

    private suspend fun writePcmBuffer(
        track: AudioTrack,
        pcmData: ShortArray,
        currentSessionId: Long,
        chunkSize: Int
    ): Boolean {
        var offset = 0
        while (offset < pcmData.size && sessionIdGenerator.get() == currentSessionId) {
            if (isPaused.get()) {
                track.pause()
                while (isPaused.get() && sessionIdGenerator.get() == currentSessionId) {
                    delay(25)
                }
                if (sessionIdGenerator.get() == currentSessionId) {
                    track.play()
                } else {
                    return false
                }
            }

            val toWrite = minOf(chunkSize, pcmData.size - offset)
            val written = track.write(pcmData, offset, toWrite, AudioTrack.WRITE_BLOCKING)
            if (written > 0) {
                offset += written
            } else {
                return false
            }
        }
        return offset >= pcmData.size
    }

    fun pause() {
        if (!isActiveSession.get()) return
        isPaused.set(true)
        try {
            audioTrack?.pause()
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi pause: ${e.message}")
        }
    }

    fun resume(): Boolean {
        if (!isActiveSession.get() || !isPaused.get()) return false
        isPaused.set(false)
        return true
    }

    fun stop() {
        sessionIdGenerator.incrementAndGet()
        isActiveSession.set(false)
        isPaused.set(false)
        playbackJob?.cancel()
        playbackJob = null
        try {
            val track = audioTrack
            if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                track.pause()
                track.flush()
                track.stop()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi stop AudioTrack: ${e.message}")
        }
    }

    fun release() {
        stop()
        try {
            audioTrack?.release()
            audioTrack = null
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi giải phóng AudioTrack: ${e.message}")
        }
    }
}
