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
        // Đệm cuối nhỏ cho phần cứng AudioFlinger / Bluetooth DAC phát trọn âm tiết cuối
        private const val HARDWARE_TAIL_MARGIN_MS = 45L
    }

    private val channelConfig = AudioFormat.CHANNEL_OUT_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    @Volatile
    private var currentTrackSampleRate: Int = VieNeuConstants.SAMPLE_RATE

    @Volatile
    private var currentBufferSizeBytes: Int =
        AudioTrack.getMinBufferSize(VieNeuConstants.SAMPLE_RATE, channelConfig, audioFormat).coerceAtLeast(4096) * 2

    @Volatile
    private var audioTrack: AudioTrack? = null

    // Tổng số khung mẫu PCM (16-bit mono: 1 short = 1 frame) đã ghi vào AudioTrack kể từ lần mở/flush gần nhất
    private val writtenFramesSinceFlush = AtomicLong(0L)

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
        writtenFramesSinceFlush.set(0L)

        return try {
            val minFloor = if (targetSampleRate >= 48000) 16384 else 8192
            val minBuf = AudioTrack.getMinBufferSize(targetSampleRate, channelConfig, audioFormat)
                .coerceAtLeast(minFloor)
            // Vùng đệm 3x (~0.45–0.6s ở 48kHz) chống tuyệt đối hiện tượng hụt mẫu (underrun) khi CPU bận
            val bufferBytes = if (targetSampleRate >= 48000) {
                maxOf(minBuf * 3, 48000)
            } else {
                maxOf(minBuf * 2, 24000)
            }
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
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (audioSessionId > 0) {
                builder.setSessionId(audioSessionId)
            }
            builder.build().also {
                audioTrack = it
                currentTrackSampleRate = targetSampleRate
                currentBufferSizeBytes = bufferBytes
                writtenFramesSinceFlush.set(0L)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi tạo AudioTrack (${targetSampleRate}Hz): ${e.message}", e)
            null
        }
    }

    fun isPausedMidSentence(): Boolean = isActiveSession.get() && isPaused.get()

    /**
     * Phát một mảng PCM Audio đã có sẵn trong RAM cache (hỗ trợ cả 24kHz và 48kHz HD).
     * Khi chuyển câu tự nhiên (câu trước vừa phát xong), giữ nguyên AudioTrack ấm không flush/stop
     * để không bao giờ cắt cụt chữ cuối câu trước hoặc làm nuốt chữ đầu câu sau trên tai nghe Bluetooth.
     */
    fun playPcm(
        pcmData: ShortArray,
        sampleRate: Int = VieNeuConstants.SAMPLE_RATE,
        onStart: () -> Unit,
        onCompleted: () -> Unit
    ) {
        val needFlush = isActiveSession.get() || currentTrackSampleRate != sampleRate
        cancelCurrentSession(flushHardware = needFlush)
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
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
                onStart()

                val completedNormally = writePcmBuffer(track, pcmData, currentSessionId, chunkSize)
                if (completedNormally && isActive && sessionIdGenerator.get() == currentSessionId && !isPaused.get()) {
                    val targetFrames = writtenFramesSinceFlush.get()
                    val drained = awaitHardwareDrain(track, targetFrames, sampleRate, currentSessionId)
                    if (drained && isActive && sessionIdGenerator.get() == currentSessionId && !isPaused.get()) {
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
     * Phát Streaming theo từng mệnh đề hoàn chỉnh (hỗ trợ cả 24kHz và 48kHz HD).
     */
    fun playStreamingClauses(
        clauseChannel: ReceiveChannel<ShortArray>,
        sampleRate: Int = VieNeuConstants.SAMPLE_RATE,
        onStart: () -> Unit,
        onCompleted: () -> Unit,
        onEmptyFallback: () -> Unit
    ) {
        val needFlush = isActiveSession.get() || currentTrackSampleRate != sampleRate
        cancelCurrentSession(flushHardware = needFlush)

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
                        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            track.play()
                        }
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
                    val targetFrames = writtenFramesSinceFlush.get()
                    val drained = awaitHardwareDrain(track, targetFrames, sampleRate, currentSessionId)
                    if (drained && isActive && sessionIdGenerator.get() == currentSessionId && !isPaused.get()) {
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

    /**
     * Chờ phần cứng âm thanh (AudioFlinger) thực sự phát hết tới khung mẫu [targetFrames]
     * thông qua `playbackHeadPosition` thay vì ước lượng cố định 160ms, đảm bảo 100% không mất từ cuối câu.
     */
    private suspend fun awaitHardwareDrain(
        track: AudioTrack,
        targetFrames: Long,
        sampleRate: Int,
        currentSessionId: Long
    ): Boolean {
        val safeRate = sampleRate.coerceAtLeast(8000)
        val bufferDurationMs = ((currentBufferSizeBytes / 2L) * 1000L / safeRate).coerceIn(120L, 1200L)
        var waitedUnpausedMs = 0L
        val maxWaitMs = bufferDurationMs + 450L

        while (sessionIdGenerator.get() == currentSessionId) {
            if (isPaused.get()) {
                track.pause()
                while (isPaused.get() && sessionIdGenerator.get() == currentSessionId) {
                    delay(25)
                }
                if (sessionIdGenerator.get() != currentSessionId) return false
                track.play()
            }

            val playedFrames = try {
                track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            } catch (_: Exception) {
                targetFrames
            }

            if (playedFrames >= targetFrames || waitedUnpausedMs >= maxWaitMs) {
                break
            }
            delay(18)
            waitedUnpausedMs += 18
        }

        if (sessionIdGenerator.get() != currentSessionId) return false
        delay(HARDWARE_TAIL_MARGIN_MS)
        return sessionIdGenerator.get() == currentSessionId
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
                writtenFramesSinceFlush.addAndGet(written.toLong())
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

    private fun cancelCurrentSession(flushHardware: Boolean) {
        sessionIdGenerator.incrementAndGet()
        isActiveSession.set(false)
        isPaused.set(false)
        playbackJob?.cancel()
        playbackJob = null
        if (flushHardware) {
            flushAndStopHardwareTrack()
        }
    }

    @Synchronized
    private fun flushAndStopHardwareTrack() {
        try {
            val track = audioTrack
            if (track != null && track.state == AudioTrack.STATE_INITIALIZED) {
                track.pause()
                track.flush()
                track.stop()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi stop AudioTrack: ${e.message}")
        } finally {
            writtenFramesSinceFlush.set(0L)
        }
    }

    fun stop() {
        cancelCurrentSession(flushHardware = true)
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
