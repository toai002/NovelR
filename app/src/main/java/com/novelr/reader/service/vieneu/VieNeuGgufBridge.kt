package com.novelr.reader.service.vieneu

import android.util.Log

/**
 * Cầu nối JNI trực tiếp sang lõi C++ `ggml` (`libaudiocpp.so` + `libvieneu_gguf_jni.so`)
 * chạy mô hình **VieNeu-TTS v3 Turbo GGUF 4-bit (Q4_K) + MOSS 48kHz Codec (F16)**.
 *
 * Ưu điểm so với ONNX INT8 qua Kotlin:
 * - Giảm ~50% băng thông đọc RAM mỗi token (4-bit Q4_K thay vì 8-bit INT8) → nhanh hơn & mát máy/tiết kiệm pin rõ rệt.
 * - 1 lần gọi JNI duy nhất cho toàn bộ mệnh đề (0 JNI crossing trong vòng lặp 16 codebook, 0 rác JVM/GC).
 * - Chỉ cần 1 file model duy nhất (~127 MB thay vì 7 file ONNX ~210 MB).
 */
class VieNeuGgufBridge {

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
                    Log.i(TAG, "Đã nạp thành công lõi C++ ggml VieNeu GGUF Q4_K (arm64-v8a)")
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

    private external fun nativeRelease(handle: Long)
}
