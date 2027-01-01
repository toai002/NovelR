package com.novelr.reader.service.vieneu

import android.util.Log

/**
 * Cầu nối JNI trực tiếp sang lõi C++ `ggml` (`libaudiocpp.so` + `libvieneu_gguf_jni.so`)
 * chạy mô hình **VieNeu-TTS v3 Turbo GGUF 4-bit (Q4_K) + MOSS 48kHz Codec (F16)**.
 *
 * Hỗ trợ đầy đủ cả **True Streaming** (~0.32s phát tiếng đầu tiên) và **Prefetch 1-shot**
 * trên cùng 1 phiên làm việc duy nhất (không tốn gấp đôi RAM).
 */
class VieNeuGgufBridge {

    /**
     * Callback nhận từng khối âm thanh 48kHz mono từ lõi C++ ngay khi vừa giải mã xong.
     * Trả về `false` để báo dừng sớm nếu người dùng bấm tạm dừng / chuyển câu.
     */
    abstract class StreamChunkCallback {
        abstract fun onChunk(monoFloat48k: FloatArray): Boolean
    }

    companion object {
        private const val TAG = "VieNeuGgufBridge"

        @Volatile
        private var nativeLoaded: Boolean? = null

        fun isNativeLibraryAvailable(): Boolean {
            nativeLoaded?.let { return it }
            return synchronized(this) {
                nativeLoaded?.let { return it }
                val ok = try {
                    try {
                        System.loadLibrary("c++_shared")
                    } catch (_: Throwable) {
                    }
                    System.loadLibrary("audiocpp")
                    System.loadLibrary("vieneu_gguf_jni")
                    Log.i(TAG, "Đã nạp thành công lõi C++ ggml VieNeu GGUF Q4_K ARMv8.2 (arm64-v8a)")
                    true
                } catch (t: Throwable) {
                    Log.w(TAG, "Không khả dụng lõi C++ GGUF Q4_K trên thiết bị này (${t.message}), dùng fallback ONNX INT8")
                    false
                }
                nativeLoaded = ok
                ok
            }
        }
    }

    @Volatile
    private var nativeHandle: Long = 0L

    val isLoaded: Boolean
        get() = nativeHandle != 0L

    @Synchronized
    fun load(modelPath: String, threads: Int = 3): Boolean {
        if (!isNativeLibraryAvailable()) return false
        if (nativeHandle != 0L) return true
        val handle = nativeInit(modelPath, threads)
        nativeHandle = handle
        return handle != 0L
    }

    fun synthesizeMonoFloat(
        phonemes: String,
        speakerEmbCsv: String,
        refCodesCsv: String,
        temperature: Float = 0.75f,
        topK: Int = 25,
        topP: Float = 0.95f,
        repetitionPenalty: Float = 1.2f
    ): FloatArray {
        val h = nativeHandle
        if (h == 0L || phonemes.isBlank()) return FloatArray(0)
        return nativeSynthesize(
            handle = h,
            phonemes = phonemes,
            speakerEmbCsv = speakerEmbCsv,
            refCodesCsv = refCodesCsv,
            temperature = temperature,
            topK = topK,
            topP = topP,
            repetitionPenalty = repetitionPenalty
        ) ?: FloatArray(0)
    }

    fun synthesizeStreaming(
        phonemes: String,
        speakerEmbCsv: String,
        refCodesCsv: String,
        temperature: Float = 0.75f,
        topK: Int = 25,
        topP: Float = 0.95f,
        repetitionPenalty: Float = 1.2f,
        minChunkSamples: Int = 15_360,
        onChunk: (FloatArray) -> Boolean
    ): Boolean {
        val h = nativeHandle
        if (h == 0L || phonemes.isBlank()) return false
        return nativeSynthesizeStreaming(
            handle = h,
            phonemes = phonemes,
            speakerEmbCsv = speakerEmbCsv,
            refCodesCsv = refCodesCsv,
            temperature = temperature,
            topK = topK,
            topP = topP,
            repetitionPenalty = repetitionPenalty,
            minChunkSamples = minChunkSamples,
            callback = object : StreamChunkCallback() {
                override fun onChunk(monoFloat48k: FloatArray): Boolean = onChunk(monoFloat48k)
            }
        )
    }

    @Synchronized
    fun close() {
        val h = nativeHandle
        if (h != 0L) {
            nativeHandle = 0L
            try {
                nativeRelease(h)
            } catch (t: Throwable) {
                Log.w(TAG, "Lỗi khi giải phóng phiên GGUF Q4_K: ${t.message}")
            }
        }
    }

    private external fun nativeInit(modelPath: String, threads: Int): Long

    private external fun nativeSynthesize(
        handle: Long,
        phonemes: String,
        speakerEmbCsv: String,
        refCodesCsv: String,
        temperature: Float,
        topK: Int,
        topP: Float,
        repetitionPenalty: Float
    ): FloatArray?

    private external fun nativeSynthesizeStreaming(
        handle: Long,
        phonemes: String,
        speakerEmbCsv: String,
        refCodesCsv: String,
        temperature: Float,
        topK: Int,
        topP: Float,
        repetitionPenalty: Float,
        minChunkSamples: Int,
        callback: StreamChunkCallback
    ): Boolean

    private external fun nativeRelease(handle: Long)
}
