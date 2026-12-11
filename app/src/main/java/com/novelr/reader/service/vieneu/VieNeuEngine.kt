package com.novelr.reader.service.vieneu

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.util.Log
import com.novelr.reader.model.VieNeuModelStatus
import com.novelr.reader.service.WarmAudioDspProcessor
import com.novelr.reader.util.TextSplitter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.Random
import java.util.zip.ZipInputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Engine suy luận giọng đọc AI On-Device cho **VieNeu-TTS v3 Turbo (48kHz HD • 25 Giọng • ONNX INT8)**
 * (`pnnbao-ump/VieNeu-TTS-v3-Turbo` + `OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano-ONNX`).
 *
 * Tối ưu hóa chống vấp tiếng & chống mất từ (v2.5.1):
 * 1. **Giữ trọn câu liền mạch (tới 165 ký tự/lượt)**: Không cắt vụn câu theo dấu phẩy ngắn và không phát mảnh 0.35s non
 *    trước khi bộ giải mã hoàn tất mệnh đề, loại bỏ 100% hiện tượng cạn bộ đệm AudioTrack giữa từ (buffer underrun).
 * 2. **Chuẩn hóa dấu kết thúc mệnh đề (`punc_norm`)**: Mọi mệnh đề dài khi tách đều được chốt dấu chấm kết thúc chuẩn
 *    giống `sea_g2p` để mô hình Autoregressive đọc trọn vẹn âm tiết cuối cùng trước khi bắn `EOS`.
 * 3. **Tăng tốc ~3x phép chiếu 16 Codebook (`dot768` 4-accumulator unrolled + tái sử dụng Tensor vị trí tĩnh)**
 *    kết hợp Pre-Buffer tái sử dụng tiến trình ngầm đang chạy, giúp từ câu thứ 2 trở đi phát nối tiếp 0ms độ trễ.
 */
class VieNeuEngine(private val context: Context) {

    data class ModelFileSpec(
        val fileName: String,
        val url: String,
        val expectedBytes: Long,
        val minValidBytes: Long
    )

    class TurboVoicePreset(
        val id: String,
        val spk: FloatArray,      // [192]
        val tRef: Int,
        val refCodes: ShortArray  // [tRef * 16]
    )

    private data class CodecOffsetSpec(
        val inputName: String,
        val outputName: String,
        val size: Int
    )

    private data class CodecAttnCacheSpec(
        val offsetInputName: String,
        val offsetOutputName: String,
        val keysInputName: String,
        val keysOutputName: String,
        val valuesInputName: String,
        val valuesOutputName: String,
        val positionsInputName: String,
        val positionsOutputName: String,
        val cacheShape: LongArray,
        val positionsShape: LongArray
    )

    private class SlidingChannelWindow(private val windowSize: Int) {
        private val counts = IntArray(AUDIO_VOCAB_SIZE)
        private val ring = IntArray(windowSize)
        private var size = 0
        private var head = 0
        var distinctActive = 0
            private set

        fun add(code: Int) {
            if (code !in 0 until AUDIO_VOCAB_SIZE) return
            if (size == windowSize) {
                val evicted = ring[head]
                val prevCount = counts[evicted]
                if (prevCount <= 1) {
                    counts[evicted] = 0
                    distinctActive--
                } else {
                    counts[evicted] = prevCount - 1
                }
                ring[head] = code
                head = (head + 1) % windowSize
            } else {
                val insertPos = (head + size) % windowSize
                ring[insertPos] = code
                size++
            }
            if (counts[code] == 0) distinctActive++
            counts[code]++
        }

        fun isSeen(code: Int): Boolean = code in 0 until AUDIO_VOCAB_SIZE && counts[code] > 0
    }

    /**
     * Bộ vùng nhớ đệm & Tensor vị trí tĩnh dùng chung xuyên suốt các frame của 1 mệnh đề,
     * loại bỏ ~1.000 lượt cấp phát JNI `OnnxTensor` + `HashMap` trên mỗi câu.
     */
    private class AcousticFrameResources(env: OrtEnvironment) : AutoCloseable {
        val emptyAcTensor: OnnxTensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(FloatArray(0)),
            longArrayOf(1L, LOCAL_NUM_HEADS.toLong(), 0L, LOCAL_HEAD_DIM.toLong())
        )
        val pos01Tensor: OnnxTensor = OnnxTensor.createTensor(
            env,
            LongBuffer.wrap(longArrayOf(0L, 1L)),
            longArrayOf(1L, 2L)
        )
        val stepPosTensors: Array<OnnxTensor> = Array(N_VQ) { ch ->
            OnnxTensor.createTensor(
                env,
                LongBuffer.wrap(longArrayOf((ch + 1).toLong())),
                longArrayOf(1L, 1L)
            )
        }
        val tok0 = FloatArray(2 * HIDDEN_SIZE)
        val slot0 = FloatArray(HIDDEN_SIZE)
        val slotVec = FloatArray(HIDDEN_SIZE)
        val stepInBuf = FloatArray(HIDDEN_SIZE)
        val acFeed0 = HashMap<String, OnnxTensor>(8)
        val acFeedStep = HashMap<String, OnnxTensor>(8)

        override fun close() {
            for (t in stepPosTensors) {
                try {
                    t.close()
                } catch (_: Exception) {}
            }
            try {
                pos01Tensor.close()
            } catch (_: Exception) {}
            try {
                emptyAcTensor.close()
            } catch (_: Exception) {}
        }
    }

    private inner class CodecStreamState(env: OrtEnvironment) : AutoCloseable {
        private val initialOwnedTensors = ArrayList<OnnxTensor>(56)
        private var activeStepResult: OrtSession.Result? = null
        val stateFeed = HashMap<String, OnnxTensor>(64)

        init {
            for (tSpec in codecTransformerOffsets) {
                val arr = IntArray(tSpec.size)
                val tensor = OnnxTensor.createTensor(env, IntBuffer.wrap(arr), longArrayOf(tSpec.size.toLong()))
                initialOwnedTensors.add(tensor)
                stateFeed[tSpec.inputName] = tensor
            }
            for (aSpec in codecAttentionCaches) {
                val offTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(IntArray(1)), longArrayOf(1L))
                initialOwnedTensors.add(offTensor)
                stateFeed[aSpec.offsetInputName] = offTensor

                val cacheElems = (aSpec.cacheShape[0] * aSpec.cacheShape[1] * aSpec.cacheShape[2] * aSpec.cacheShape[3]).toInt()
                val keysTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(cacheElems)), aSpec.cacheShape)
                val valsTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(cacheElems)), aSpec.cacheShape)
                initialOwnedTensors.add(keysTensor)
                initialOwnedTensors.add(valsTensor)
                stateFeed[aSpec.keysInputName] = keysTensor
                stateFeed[aSpec.valuesInputName] = valsTensor

                val posElems = (aSpec.positionsShape[0] * aSpec.positionsShape[1]).toInt()
                val posInit = IntArray(posElems) { -1 }
                val posTensor = OnnxTensor.createTensor(env, IntBuffer.wrap(posInit), aSpec.positionsShape)
                initialOwnedTensors.add(posTensor)
                stateFeed[aSpec.positionsInputName] = posTensor
            }
        }

        fun decodeFrames(sCodec: OrtSession, env: OrtEnvironment, flatCodes: IntArray, numFrames: Int): FloatArray {
            if (numFrames <= 0) return FloatArray(0)
            OnnxTensor.createTensor(
                env,
                IntBuffer.wrap(flatCodes, 0, numFrames * N_VQ),
                longArrayOf(1L, numFrames.toLong(), N_VQ.toLong())
            ).use { codesTensor ->
                OnnxTensor.createTensor(
                    env,
                    IntBuffer.wrap(intArrayOf(numFrames)),
                    longArrayOf(1L)
                ).use { lenTensor ->
                    val feed = HashMap<String, OnnxTensor>(stateFeed.size + 4)
                    feed.putAll(stateFeed)
                    feed["audio_codes"] = codesTensor
                    feed["audio_code_lengths"] = lenTensor

                    val nextRes = sCodec.run(feed)
                    val outIdxByName = codecOutputIndexMap

                    val audioTensor = nextRes[outIdxByName["audio"] ?: 0] as OnnxTensor
                    val lenOutTensor = nextRes[outIdxByName["audio_lengths"] ?: 1] as OnnxTensor
                    val rawValidLen = lenOutTensor.intBuffer.get(0)

                    val audioShape = (audioTensor.info as TensorInfo).shape
                    val perChannel = if (audioShape.size >= 3) audioShape[2].toInt() else rawValidLen
                    val validLen = rawValidLen.coerceIn(0, perChannel)
                    val fb = audioTensor.floatBuffer
                    val mono = FloatArray(validLen)
                    if (audioShape.size >= 3 && audioShape[1] >= 2L) {
                        for (i in 0 until validLen) {
                            mono[i] = 0.5f * (fb.get(i) + fb.get(perChannel + i))
                        }
                    } else {
                        for (i in 0 until validLen) {
                            mono[i] = fb.get(i)
                        }
                    }

                    for (tSpec in codecTransformerOffsets) {
                        val idx = outIdxByName[tSpec.outputName] ?: continue
                        stateFeed[tSpec.inputName] = nextRes[idx] as OnnxTensor
                    }
                    for (aSpec in codecAttentionCaches) {
                        outIdxByName[aSpec.offsetOutputName]?.let {
                            stateFeed[aSpec.offsetInputName] = nextRes[it] as OnnxTensor
                        }
                        outIdxByName[aSpec.keysOutputName]?.let {
                            stateFeed[aSpec.keysInputName] = nextRes[it] as OnnxTensor
                        }
                        outIdxByName[aSpec.valuesOutputName]?.let {
                            stateFeed[aSpec.valuesInputName] = nextRes[it] as OnnxTensor
                        }
                        outIdxByName[aSpec.positionsOutputName]?.let {
                            stateFeed[aSpec.positionsInputName] = nextRes[it] as OnnxTensor
                        }
                    }

                    if (initialOwnedTensors.isNotEmpty()) {
                        for (t in initialOwnedTensors) {
                            try {
                                t.close()
                            } catch (_: Exception) {
                            }
                        }
                        initialOwnedTensors.clear()
                    }
                    activeStepResult?.close()
                    activeStepResult = nextRes
                    return mono
                }
            }
        }

        override fun close() {
            for (t in initialOwnedTensors) {
                try {
                    t.close()
                } catch (_: Exception) {
                }
            }
            initialOwnedTensors.clear()
            try {
                activeStepResult?.close()
            } catch (_: Exception) {
            }
            activeStepResult = null
            stateFeed.clear()
        }
    }

    companion object {
        private const val TAG = "VieNeuEngine"
        private const val LEGACY_NANO_DIR = "vieneu_v3_nano"
        private const val MODEL_DIR = "vieneu_v3_turbo"

        private const val HF_TURBO_INT8_URL =
            "https://huggingface.co/pnnbao-ump/VieNeu-TTS-v3-Turbo/resolve/main/onnx_int8"
        private const val HF_MOSS_CODEC_URL =
            "https://huggingface.co/OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano-ONNX/resolve/main"

        private const val CODEC_META_ASSET_PATH = "vieneu_v3_turbo/codec_browser_onnx_meta.json"
        private const val VOICES_ASSET_PATH = "vieneu_v3_turbo/turbo_voices.bin"

        private const val PREFILL_FILE = "vieneu_prefill.onnx"
        private const val DECODE_STEP_FILE = "vieneu_decode_step.onnx"
        private const val ACOUSTIC_CACHED_FILE = "vieneu_acoustic_cached.onnx"
        private const val BACKBONE_SHARED_DATA_FILE = "vieneu_backbone_shared.data"
        private const val HEADS_NPZ_FILE = "vieneu_v3_heads.npz"
        private const val MOSS_DECODE_STEP_FILE = "moss_audio_tokenizer_decode_step.onnx"
        private const val MOSS_DECODE_SHARED_DATA_FILE = "moss_audio_tokenizer_decode_shared.data"

        val MODEL_SPECS = listOf(
            ModelFileSpec(
                fileName = PREFILL_FILE,
                url = "$HF_TURBO_INT8_URL/$PREFILL_FILE",
                expectedBytes = 1_090_626L,
                minValidBytes = 900_000L
            ),
            ModelFileSpec(
                fileName = DECODE_STEP_FILE,
                url = "$HF_TURBO_INT8_URL/$DECODE_STEP_FILE",
                expectedBytes = 1_055_895L,
                minValidBytes = 900_000L
            ),
            ModelFileSpec(
                fileName = ACOUSTIC_CACHED_FILE,
                url = "$HF_TURBO_INT8_URL/$ACOUSTIC_CACHED_FILE",
                expectedBytes = 7_199_499L,
                minValidBytes = 6_000_000L
            ),
            ModelFileSpec(
                fileName = BACKBONE_SHARED_DATA_FILE,
                url = "$HF_TURBO_INT8_URL/$BACKBONE_SHARED_DATA_FILE",
                expectedBytes = 103_890_944L,
                minValidBytes = 95_000_000L
            ),
            ModelFileSpec(
                fileName = HEADS_NPZ_FILE,
                url = "$HF_TURBO_INT8_URL/$HEADS_NPZ_FILE",
                expectedBytes = 52_219_828L,
                minValidBytes = 48_000_000L
            ),
            ModelFileSpec(
                fileName = MOSS_DECODE_STEP_FILE,
                url = "$HF_MOSS_CODEC_URL/$MOSS_DECODE_STEP_FILE",
                expectedBytes = 351_400L,
                minValidBytes = 280_000L
            ),
            ModelFileSpec(
                fileName = MOSS_DECODE_SHARED_DATA_FILE,
                url = "$HF_MOSS_CODEC_URL/$MOSS_DECODE_SHARED_DATA_FILE",
                expectedBytes = 44_198_912L,
                minValidBytes = 40_000_000L
            )
        )

        val TOTAL_EXPECTED_BYTES = MODEL_SPECS.sumOf { it.expectedBytes }

        // Kiến trúc VieNeu-TTS v3 Turbo
        private const val HIDDEN_SIZE = 768
        private const val SPEAKER_DIM = 192
        private const val TEXT_VOCAB_SIZE = 419
        private const val AUDIO_VOCAB_SIZE = 1024
        private const val N_VQ = 16
        private const val NUM_LAYERS = 12
        private const val LOCAL_NUM_HEADS = 8
        private const val LOCAL_HEAD_DIM = 96

        private const val TOKEN_TPS = 3
        private const val TOKEN_TPE = 4
        private const val TOKEN_SGS = 5
        private const val TOKEN_EOS_SPEECH = 6
        private const val TOKEN_REF_SLOT = 7
        private const val DEFAULT_STYLE_ID = 16

        // Tham số lấy mẫu chuẩn rõ chữ của v3 Turbo
        private const val SAMPLE_TEMPERATURE = 0.75f
        private const val SAMPLE_TOP_K = 25
        private const val SAMPLE_TOP_P = 0.95f
        private const val REPETITION_PENALTY = 1.2f
        private const val REPETITION_WINDOW = 64
        private const val MAX_NEW_FRAMES_HARD = 300

        // Giải mã streaming MOSS 48kHz theo cửa sổ 25 frame chuẩn PR #241 (khớp 100% full decode, tiết kiệm RAM)
        private const val BATCH_DECODE_WINDOW_FRAMES = 25

        // Giữ nguyên câu tới 165 ký tự như chuẩn v3 Turbo (chỉ tách những câu siêu dài > 165 ký tự thành các vế cân đối ~115–165 ký tự)
        private const val STREAM_CLAUSE_MIN_SPLIT_LEN = 165
        private const val STREAM_CLAUSE_TARGET_LEN = 115
        private const val STREAM_CLAUSE_MAX_LEN = 170
        private const val MIN_CLAUSE_WORDS = 7
        private val CLAUSE_BOUNDARY_REGEX = Regex("(?<=[,;:])\\s+|\\s+(?=[—–-])")
        private val SPECIAL_TAG_REGEX = Regex("<\\|[^|]+\\|>")
        private val IPA_VOWEL_SYLLABLE_REGEX = Regex("[aɐɑæɛeəɜɪiɔoʊuʌy]+")

        /**
         * Tích vô hướng 768 chiều unroll 8 phần tử với 4 thanh ghi cộng độc lập (`s0..s3`),
         * phá vỡ chuỗi phụ thuộc lệnh FMA trên nhân ARM64 Cortex-A725/X4 giúp nhanh gấp ~3 lần vòng lặp đơn.
         */
        @Suppress("NOTHING_TO_INLINE")
        private inline fun dot768(a: FloatArray, aOff: Int, b: FloatArray, bOff: Int): Float {
            var s0 = 0f
            var s1 = 0f
            var s2 = 0f
            var s3 = 0f
            var d = 0
            while (d < HIDDEN_SIZE) {
                val ai = aOff + d
                val bi = bOff + d
                s0 += a[ai] * b[bi] + a[ai + 4] * b[bi + 4]
                s1 += a[ai + 1] * b[bi + 1] + a[ai + 5] * b[bi + 5]
                s2 += a[ai + 2] * b[bi + 2] + a[ai + 6] * b[bi + 6]
                s3 += a[ai + 3] * b[bi + 3] + a[ai + 7] * b[bi + 7]
                d += 8
            }
            return (s0 + s1) + (s2 + s3)
        }
    }

    private var ortEnv: OrtEnvironment? = null
    private var prefillSession: OrtSession? = null
    private var decodeStepSession: OrtSession? = null
    private var acousticSession: OrtSession? = null
    private var codecStepSession: OrtSession? = null

    private val g2p = VietnameseG2P(context)

    @Volatile
    private var bpeTokenizer: VieNeuBpeTokenizer? = null

    @Volatile
    private var voiceMap: Map<String, TurboVoicePreset> = emptyMap()

    @Volatile
    private var textEmb: FloatArray? = null            // [419 * 768]
    @Volatile
    private var audioEmb: Array<FloatArray>? = null    // [16][1024 * 768]
    @Volatile
    private var xvecW: FloatArray? = null              // [768 * 192]
    @Volatile
    private var xvecB: FloatArray? = null              // [768]
    @Volatile
    private var xvecLnW: FloatArray? = null            // [768]
    @Volatile
    private var xvecLnB: FloatArray? = null            // [768]
    @Volatile
    private var xvecLnEps: Float = 1e-5f

    private var codecTransformerOffsets: List<CodecOffsetSpec> = emptyList()
    private var codecAttentionCaches: List<CodecAttnCacheSpec> = emptyList()
    private var codecOutputIndexMap: Map<String, Int> = emptyMap()

    private val _modelStatus = MutableStateFlow(VieNeuModelStatus.NOT_DOWNLOADED)
    val modelStatus: StateFlow<VieNeuModelStatus> = _modelStatus.asStateFlow()

    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()

    init {
        cleanupLegacyNanoWeightsAsync()
        loadBundledAssets()
        checkAndInitModels()
    }

    private fun cleanupLegacyNanoWeightsAsync() {
        Thread {
            try {
                val oldDir = File(context.filesDir, LEGACY_NANO_DIR)
                if (oldDir.exists()) {
                    oldDir.deleteRecursively()
                    Log.i(TAG, "Đã dọn sạch thư mục VieNeu v3 Nano cũ (~256MB) để giải phóng bộ nhớ")
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun getModelsDir(): File {
        val dir = File(context.filesDir, MODEL_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun loadBundledAssets() {
        try {
            bpeTokenizer = VieNeuBpeTokenizer(context)

            val metaStr = context.assets.open(CODEC_META_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val metaRoot = JSONObject(metaStr)
            val onnxObj = metaRoot.getJSONObject("onnx")
            val outNamesArr = onnxObj.getJSONArray("decode_step_output_names")
            val outMap = HashMap<String, Int>(outNamesArr.length() * 2)
            for (i in 0 until outNamesArr.length()) {
                outMap[outNamesArr.getString(i)] = i
            }
            codecOutputIndexMap = outMap

            val sdObj = metaRoot.getJSONObject("streaming_decode")
            val tArr = sdObj.getJSONArray("transformer_offsets")
            val tList = ArrayList<CodecOffsetSpec>(tArr.length())
            for (i in 0 until tArr.length()) {
                val item = tArr.getJSONObject(i)
                val shapeArr = item.getJSONArray("shape")
                val sz = if (shapeArr.length() > 0) shapeArr.getInt(0) else 1
                tList.add(
                    CodecOffsetSpec(
                        inputName = item.getString("input_name"),
                        outputName = item.getString("output_name"),
                        size = sz
                    )
                )
            }
            codecTransformerOffsets = tList

            val aArr = sdObj.getJSONArray("attention_caches")
            val aList = ArrayList<CodecAttnCacheSpec>(aArr.length())
            for (i in 0 until aArr.length()) {
                val item = aArr.getJSONObject(i)
                val cShapeJson = item.getJSONArray("cache_shape")
                val cShape = LongArray(cShapeJson.length()) { idx -> cShapeJson.getLong(idx) }
                val pShapeJson = item.getJSONArray("positions_shape")
                val pShape = LongArray(pShapeJson.length()) { idx -> pShapeJson.getLong(idx) }
                aList.add(
                    CodecAttnCacheSpec(
                        offsetInputName = item.getString("offset_input_name"),
                        offsetOutputName = item.getString("offset_output_name"),
                        keysInputName = item.getString("cached_keys_input_name"),
                        keysOutputName = item.getString("cached_keys_output_name"),
                        valuesInputName = item.getString("cached_values_input_name"),
                        valuesOutputName = item.getString("cached_values_output_name"),
                        positionsInputName = item.getString("cached_positions_input_name"),
                        positionsOutputName = item.getString("cached_positions_output_name"),
                        cacheShape = cShape,
                        positionsShape = pShape
                    )
                )
            }
            codecAttentionCaches = aList

            val bytes = context.assets.open(VOICES_ASSET_PATH).use { it.readBytes() }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val voiceCount = buf.int
            val voices = HashMap<String, TurboVoicePreset>(voiceCount * 2)
            for (v in 0 until voiceCount) {
                val idLen = buf.int
                val idBytes = ByteArray(idLen)
                buf.get(idBytes)
                val voiceId = String(idBytes, Charsets.UTF_8)

                val spk = FloatArray(SPEAKER_DIM)
                for (i in 0 until SPEAKER_DIM) {
                    spk[i] = buf.float
                }

                val tRef = buf.int
                val refCodes = ShortArray(tRef * N_VQ)
                for (i in 0 until (tRef * N_VQ)) {
                    refCodes[i] = buf.short
                }
                voices[voiceId] = TurboVoicePreset(voiceId, spk, tRef, refCodes)
            }
            voiceMap = voices
            Log.i(TAG, "Đã nạp cấu hình VieNeu-TTS v3 Turbo 48kHz (${voices.size} giọng đọc chuẩn)")
        } catch (e: Exception) {
            Log.e(TAG, "Không thể nạp assets VieNeu v3 Turbo: ${e.message}", e)
        }
    }

    fun areAllModelsDownloaded(): Boolean {
        val dir = getModelsDir()
        return MODEL_SPECS.all { spec ->
            val f = File(dir, spec.fileName)
            f.exists() && f.length() >= spec.minValidBytes
        }
    }

    fun checkAndInitModels() {
        if (areAllModelsDownloaded()) {
            loadSessions()
        } else {
            _modelStatus.value = VieNeuModelStatus.NOT_DOWNLOADED
        }
    }

    @Synchronized
    private fun loadSessions() {
        if (prefillSession != null && decodeStepSession != null &&
            acousticSession != null && codecStepSession != null &&
            textEmb != null && audioEmb != null && xvecW != null
        ) {
            _modelStatus.value = VieNeuModelStatus.READY
            return
        }

        val dir = getModelsDir()
        try {
            loadHeadsFromNpz(File(dir, HEADS_NPZ_FILE))

            val env = OrtEnvironment.getEnvironment()
            ortEnv = env
            OrtSession.SessionOptions().use { opts ->
                val cores = Runtime.getRuntime().availableProcessors()
                val threads = (cores - 1).coerceIn(4, 6)
                opts.setIntraOpNumThreads(threads)
                opts.setInterOpNumThreads(1)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                opts.setMemoryPatternOptimization(true)
                opts.setCPUArenaAllocator(true)
                try {
                    opts.addConfigEntry("session.intra_op.allow_spinning", "0")
                } catch (_: Exception) {
                }

                prefillSession = env.createSession(File(dir, PREFILL_FILE).absolutePath, opts)
                decodeStepSession = env.createSession(File(dir, DECODE_STEP_FILE).absolutePath, opts)
                acousticSession = env.createSession(File(dir, ACOUSTIC_CACHED_FILE).absolutePath, opts)
                codecStepSession = env.createSession(File(dir, MOSS_DECODE_STEP_FILE).absolutePath, opts)
            }
            _modelStatus.value = VieNeuModelStatus.READY
            _downloadProgress.value = 1f
            Log.i(TAG, "Đã khởi tạo thành công VieNeu-TTS v3 Turbo (ONNX INT8 + MOSS 48kHz Streaming)!")
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi khởi tạo phiên ONNX VieNeu v3 Turbo: ${e.message}", e)
            unloadSessions()
            _modelStatus.value = VieNeuModelStatus.ERROR
        }
    }

    private fun loadHeadsFromNpz(npzFile: File) {
        if (textEmb != null && audioEmb != null && xvecW != null) return

        var loadedTextEmb: FloatArray? = null
        var loadedAudioEmb: Array<FloatArray>? = null
        var loadedXvecW: FloatArray? = null
        var loadedXvecB: FloatArray? = null
        var loadedXvecLnW: FloatArray? = null
        var loadedXvecLnB: FloatArray? = null
        var loadedEps = 1e-5f

        val ioBuf = ByteArray(64 * 1024)
        ZipInputStream(BufferedInputStream(FileInputStream(npzFile), 64 * 1024)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryName = entry.name.substringAfterLast('/')
                when (entryName) {
                    "text_emb.npy" -> {
                        skipNpyHeader(zis)
                        val arr = FloatArray(TEXT_VOCAB_SIZE * HIDDEN_SIZE)
                        readFloatsLE(zis, arr, ioBuf)
                        loadedTextEmb = arr
                    }
                    "audio_emb.npy" -> {
                        skipNpyHeader(zis)
                        val table = Array(N_VQ) { FloatArray(AUDIO_VOCAB_SIZE * HIDDEN_SIZE) }
                        for (ch in 0 until N_VQ) {
                            readFloatsLE(zis, table[ch], ioBuf)
                        }
                        loadedAudioEmb = table
                    }
                    "xvec_w.npy" -> {
                        skipNpyHeader(zis)
                        val arr = FloatArray(HIDDEN_SIZE * SPEAKER_DIM)
                        readFloatsLE(zis, arr, ioBuf)
                        loadedXvecW = arr
                    }
                    "xvec_b.npy" -> {
                        skipNpyHeader(zis)
                        val arr = FloatArray(HIDDEN_SIZE)
                        readFloatsLE(zis, arr, ioBuf)
                        loadedXvecB = arr
                    }
                    "xvec_ln_w.npy" -> {
                        skipNpyHeader(zis)
                        val arr = FloatArray(HIDDEN_SIZE)
                        readFloatsLE(zis, arr, ioBuf)
                        loadedXvecLnW = arr
                    }
                    "xvec_ln_b.npy" -> {
                        skipNpyHeader(zis)
                        val arr = FloatArray(HIDDEN_SIZE)
                        readFloatsLE(zis, arr, ioBuf)
                        loadedXvecLnB = arr
                    }
                    "xvec_ln_eps.npy" -> {
                        skipNpyHeader(zis)
                        val arr = FloatArray(1)
                        readFloatsLE(zis, arr, ioBuf)
                        loadedEps = arr[0]
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        if (loadedTextEmb == null || loadedAudioEmb == null || loadedXvecW == null ||
            loadedXvecB == null || loadedXvecLnW == null || loadedXvecLnB == null
        ) {
            throw IllegalStateException("File vieneu_v3_heads.npz thiếu bảng trọng số bắt buộc")
        }

        textEmb = loadedTextEmb
        audioEmb = loadedAudioEmb
        xvecW = loadedXvecW
        xvecB = loadedXvecB
        xvecLnW = loadedXvecLnW
        xvecLnB = loadedXvecLnB
        xvecLnEps = loadedEps
    }

    private fun skipNpyHeader(input: InputStream) {
        val prefix = ByteArray(10)
        readFully(input, prefix, 0, 10)
        if (prefix[0] != 0x93.toByte() || prefix[1] != 'N'.code.toByte()) {
            throw IllegalStateException("Định dạng .npy không hợp lệ")
        }
        val major = prefix[6].toInt() and 0xFF
        val headerLen = if (major <= 1) {
            (prefix[8].toInt() and 0xFF) or ((prefix[9].toInt() and 0xFF) shl 8)
        } else {
            val ext = ByteArray(2)
            readFully(input, ext, 0, 2)
            (prefix[8].toInt() and 0xFF) or
                ((prefix[9].toInt() and 0xFF) shl 8) or
                ((ext[0].toInt() and 0xFF) shl 16) or
                ((ext[1].toInt() and 0xFF) shl 24)
        }
        var remaining = headerLen
        val scratch = ByteArray(minOf(remaining, 4096))
        while (remaining > 0) {
            val toRead = minOf(remaining, scratch.size)
            readFully(input, scratch, 0, toRead)
            remaining -= toRead
        }
    }

    private fun readFloatsLE(input: InputStream, dest: FloatArray, ioBuf: ByteArray) {
        val bb = ByteBuffer.wrap(ioBuf).order(ByteOrder.LITTLE_ENDIAN)
        var offsetFloats = 0
        val maxFloatsPerChunk = ioBuf.size / 4
        while (offsetFloats < dest.size) {
            val chunkFloats = minOf(maxFloatsPerChunk, dest.size - offsetFloats)
            val chunkBytes = chunkFloats * 4
            readFully(input, ioBuf, 0, chunkBytes)
            bb.position(0)
            bb.limit(chunkBytes)
            bb.asFloatBuffer().get(dest, offsetFloats, chunkFloats)
            offsetFloats += chunkFloats
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray, offset: Int, len: Int) {
        var total = 0
        while (total < len) {
            val n = input.read(buf, offset + total, len - total)
            if (n < 0) throw EOFException("Kết thúc luồng .npz bất ngờ ($total / $len bytes)")
            total += n
        }
    }

    suspend fun downloadModelWeights(onProgress: (Float) -> Unit = {}) = withContext(Dispatchers.IO) {
        if (_modelStatus.value == VieNeuModelStatus.DOWNLOADING) return@withContext
        if (areAllModelsDownloaded()) {
            loadSessions()
            onProgress(1f)
            return@withContext
        }

        _modelStatus.value = VieNeuModelStatus.DOWNLOADING
        _downloadProgress.value = 0f

        val dir = getModelsDir()
        var completedBytes = 0L

        try {
            for (spec in MODEL_SPECS) {
                val targetFile = File(dir, spec.fileName)
                if (targetFile.exists() && targetFile.length() >= spec.minValidBytes) {
                    completedBytes += targetFile.length()
                }
            }
            val initialProgress = (completedBytes.toFloat() / TOTAL_EXPECTED_BYTES).coerceIn(0f, 0.99f)
            _downloadProgress.value = initialProgress
            onProgress(initialProgress)

            for (spec in MODEL_SPECS) {
                val targetFile = File(dir, spec.fileName)
                if (targetFile.exists() && targetFile.length() >= spec.minValidBytes) {
                    continue
                }

                val tempFile = File(dir, "${spec.fileName}.tmp")
                if (tempFile.exists()) tempFile.delete()

                Log.i(TAG, "Đang tải mô hình VieNeu v3 Turbo: ${spec.url}")

                downloadFileWithRedirects(
                    urlStr = spec.url,
                    destination = tempFile,
                    maxExpectedBytes = spec.expectedBytes,
                    onBytesRead = { bytesDelta ->
                        completedBytes += bytesDelta
                        val progress = (completedBytes.toFloat() / TOTAL_EXPECTED_BYTES).coerceIn(0.01f, 0.99f)
                        _downloadProgress.value = progress
                        onProgress(progress)
                    }
                )

                if (tempFile.length() < spec.minValidBytes) {
                    tempFile.delete()
                    throw IllegalStateException("File ${spec.fileName} tải về không đầy đủ (${tempFile.length()} bytes)")
                }

                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
            }

            loadSessions()
            if (_modelStatus.value == VieNeuModelStatus.READY) {
                _downloadProgress.value = 1f
                onProgress(1f)
                Log.i(TAG, "Hoàn tất tải và nạp bộ model VieNeu-TTS v3 Turbo 48kHz!")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi khi tải mô hình VieNeu-TTS v3 Turbo từ HuggingFace: ${e.message}", e)
            _modelStatus.value = VieNeuModelStatus.ERROR
        }
    }

    private fun downloadFileWithRedirects(
        urlStr: String,
        destination: File,
        maxExpectedBytes: Long,
        onBytesRead: (Int) -> Unit
    ) {
        var currentUrl = urlStr
        var redirects = 0

        while (redirects < 8) {
            val parsedUrl = URL(currentUrl)
            if (!parsedUrl.protocol.equals("https", ignoreCase = true)) {
                throw SecurityException("Chỉ cho phép tải mô hình qua giao thức bảo mật HTTPS: $currentUrl")
            }
            val conn = (parsedUrl.openConnection() as HttpsURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "NovelR-Android/2.5.1")
            }

            try {
                val status = conn.responseCode
                if (status in listOf(
                        HttpURLConnection.HTTP_MOVED_PERM,
                        HttpURLConnection.HTTP_MOVED_TEMP,
                        HttpURLConnection.HTTP_SEE_OTHER,
                        307,
                        308
                    )
                ) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IllegalStateException("Redirect không có Location header")
                    val redirectedUrl = URL(parsedUrl, location)
                    if (!redirectedUrl.protocol.equals("https", ignoreCase = true)) {
                        throw SecurityException("Chặn chuyển hướng (redirect) sang giao thức không mã hóa HTTP")
                    }
                    currentUrl = redirectedUrl.toString()
                    conn.disconnect()
                    redirects++
                    continue
                }

                if (status != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("HTTP $status khi tải $currentUrl")
                }

                val maxAllowedBytes = (maxExpectedBytes * 1.15).toLong()
                var totalWritten = 0L
                BufferedInputStream(conn.inputStream, 64 * 1024).use { input ->
                    FileOutputStream(destination).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            totalWritten += read
                            if (totalWritten > maxAllowedBytes) {
                                throw SecurityException("Dung lượng tải về vượt quá giới hạn an toàn")
                            }
                            output.write(buffer, 0, read)
                            onBytesRead(read)
                        }
                        output.flush()
                    }
                }
                return
            } finally {
                conn.disconnect()
            }
        }
        throw IllegalStateException("Quá nhiều lần chuyển hướng (redirect) khi tải $urlStr")
    }

    /**
     * Giữ nguyên câu thông thường (<= 165 ký tự) thành 1 lượt tổng hợp liền mạch chuẩn v3 Turbo;
     * chỉ chia các câu siêu dài (> 165 ký tự) thành các vế cân đối (>= 7 từ, ~115–165 ký tự)
     * để mỗi vế tạo ra 3.8–5.5 giây âm thanh đệm dư dả, triệt tiêu hoàn toàn lỗi cạn bộ đệm.
     */
    internal fun splitIntoStreamingClauses(sentence: String): List<String> {
        val trimmed = sentence.trim()
        if (trimmed.length <= STREAM_CLAUSE_MIN_SPLIT_LEN) {
            return listOf(trimmed)
        }

        val rawParts = trimmed.split(CLAUSE_BOUNDARY_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (rawParts.size <= 1) {
            return if (trimmed.length <= STREAM_CLAUSE_MAX_LEN) {
                listOf(trimmed)
            } else {
                splitByWordCount(trimmed, maxChars = STREAM_CLAUSE_TARGET_LEN)
            }
        }

        val clauses = ArrayList<String>()
        val current = StringBuilder()

        for (part in rawParts) {
            if (current.isEmpty()) {
                current.append(part)
            } else {
                val curStr = current.toString()
                val curWords = TextSplitter.countWords(curStr)
                val limit = if (clauses.isEmpty()) STREAM_CLAUSE_TARGET_LEN else STREAM_CLAUSE_MAX_LEN
                if (curWords < MIN_CLAUSE_WORDS ||
                    TextSplitter.isTooShortOrInterjection(curStr) ||
                    current.length + 1 + part.length <= limit
                ) {
                    current.append(" ").append(part)
                } else {
                    clauses.add(curStr)
                    current.clear()
                    current.append(part)
                }
            }
        }
        if (current.isNotEmpty()) {
            val tailStr = current.toString()
            if (clauses.isNotEmpty() &&
                (TextSplitter.countWords(tailStr) < MIN_CLAUSE_WORDS || TextSplitter.isTooShortOrInterjection(tailStr))
            ) {
                val lastIdx = clauses.lastIndex
                clauses[lastIdx] = "${clauses[lastIdx]} $tailStr"
            } else {
                clauses.add(tailStr)
            }
        }

        return clauses.flatMap { clause ->
            if (clause.length > STREAM_CLAUSE_MAX_LEN + 25) {
                splitByWordCount(clause, maxChars = STREAM_CLAUSE_TARGET_LEN)
            } else {
                listOf(clause)
            }
        }
    }

    private fun splitByWordCount(text: String, maxChars: Int): List<String> {
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val chunks = ArrayList<String>()
        val sb = StringBuilder()
        for (w in words) {
            if (sb.isEmpty()) {
                sb.append(w)
            } else if (sb.length + 1 + w.length <= maxChars) {
                sb.append(" ").append(w)
            } else {
                chunks.add("$sb.")
                sb.clear()
                sb.append(w)
            }
        }
        if (sb.isNotEmpty()) {
            chunks.add(sb.toString())
        }
        return chunks
    }

    /**
     * Đảm bảo mỗi mệnh đề đưa vào mô hình Autoregressive v3 Turbo luôn kết thúc bằng dấu kết câu (`.` / `!` / `?`),
     * tuân thủ đúng `punc_norm` của `sea_g2p` để mô hình không nuốt âm tiết cuối cùng của mệnh đề.
     */
    private fun ensureClauseEndPunctuation(clause: String): String {
        val t = clause.trim()
        if (t.isEmpty()) return t
        val last = t.last()
        return when {
            last == '.' || last == '!' || last == '?' -> t
            last == ',' || last == ';' || last == ':' -> t.dropLast(1).trimEnd() + "."
            else -> "$t."
        }
    }

    suspend fun synthesizeStreaming(
        text: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        sentencePauseMs: Int = 550,
        clausePauseMs: Int = 240,
        warmVoiceFilter: Boolean = true,
        onClauseReady: (ShortArray) -> Unit
    ): ShortArray = synthesizeInternal(
        text = text,
        voiceId = voiceId,
        speed = speed,
        pitch = pitch,
        sentencePauseMs = sentencePauseMs,
        clausePauseMs = clausePauseMs,
        warmVoiceFilter = warmVoiceFilter,
        onClauseReady = onClauseReady
    )

    suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        sentencePauseMs: Int = 550,
        clausePauseMs: Int = 240,
        warmVoiceFilter: Boolean = true
    ): ShortArray = synthesizeInternal(
        text = text,
        voiceId = voiceId,
        speed = speed,
        pitch = pitch,
        sentencePauseMs = sentencePauseMs,
        clausePauseMs = clausePauseMs,
        warmVoiceFilter = warmVoiceFilter,
        onClauseReady = {}
    )

    private suspend fun synthesizeInternal(
        text: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        sentencePauseMs: Int,
        clausePauseMs: Int,
        warmVoiceFilter: Boolean,
        onClauseReady: (ShortArray) -> Unit
    ): ShortArray = withContext(Dispatchers.Default) {
        if (text.isBlank()) return@withContext ShortArray(0)

        if (_modelStatus.value != VieNeuModelStatus.READY ||
            prefillSession == null || decodeStepSession == null ||
            acousticSession == null || codecStepSession == null ||
            textEmb == null || audioEmb == null
        ) {
            if (areAllModelsDownloaded()) {
                loadSessions()
            }
            if (prefillSession == null || decodeStepSession == null ||
                acousticSession == null || codecStepSession == null ||
                textEmb == null || audioEmb == null
            ) {
                return@withContext ShortArray(0)
            }
        }

        val clauses = splitIntoStreamingClauses(text)
        val generatedChunks = ArrayList<ShortArray>(clauses.size)
        var totalSamples = 0
        val speedFactor = speed.coerceIn(0.65f, 1.75f)
        val pitchFactor = pitch.coerceIn(0.75f, 1.35f)

        for ((idx, rawClause) in clauses.withIndex()) {
            if (!coroutineContext.isActive) break
            val isLastClause = (idx == clauses.lastIndex)

            val basePauseMs = if (isLastClause) {
                val trimmed = rawClause.trimEnd()
                val multiplier = when {
                    trimmed.endsWith("?") || trimmed.endsWith("!") || trimmed.endsWith("…") || trimmed.endsWith("...") -> 1.25f
                    else -> 1.0f
                }
                (sentencePauseMs * multiplier / speedFactor).roundToInt().coerceIn(180, 1500)
            } else {
                val trimmed = rawClause.trimEnd()
                val multiplier =
                    if (trimmed.endsWith(";") || trimmed.endsWith(":") || trimmed.endsWith("—") || trimmed.endsWith("–")) 1.25f else 1.0f
                (clausePauseMs * multiplier / speedFactor).roundToInt().coerceIn(140, 600)
            }

            val normalizedClause = ensureClauseEndPunctuation(rawClause)

            try {
                val clausePcm = runTurboClauseInference(
                    clauseText = normalizedClause,
                    voiceId = voiceId,
                    speed = speedFactor,
                    pitch = pitchFactor,
                    trailingPauseMs = basePauseMs,
                    warmVoiceFilter = warmVoiceFilter,
                    shouldContinue = { coroutineContext.isActive }
                )
                if (clausePcm.isNotEmpty()) {
                    onClauseReady(clausePcm)
                    generatedChunks.add(clausePcm)
                    totalSamples += clausePcm.size
                }
            } catch (e: Exception) {
                Log.e(TAG, "Lỗi suy luận VieNeu v3 Turbo mệnh đề (độ dài ${rawClause.length}): ${e.message}", e)
            }
        }

        if (generatedChunks.isEmpty()) return@withContext ShortArray(0)
        if (generatedChunks.size == 1) return@withContext generatedChunks[0]

        val combined = ShortArray(totalSamples)
        var offset = 0
        for (chunk in generatedChunks) {
            System.arraycopy(chunk, 0, combined, offset, chunk.size)
            offset += chunk.size
        }
        combined
    }

    /**
     * Pipeline suy luận chuẩn của **VieNeu-TTS v3 Turbo**:
     * G2P (IPA) -> Byte-Level BPE -> Speaker Anchor + Prompt Embeds -> Backbone Prefill (INT8)
     * -> Autoregressive Cached Acoustic (16 RVQ) + Backbone Decode Step -> MOSS 48kHz Streaming Codec (25-frame windows).
     */
    private fun runTurboClauseInference(
        clauseText: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        trailingPauseMs: Int,
        warmVoiceFilter: Boolean,
        shouldContinue: () -> Boolean
    ): ShortArray {
        val env = ortEnv ?: return ShortArray(0)
        val sPre = prefillSession ?: return ShortArray(0)
        val sDec = decodeStepSession ?: return ShortArray(0)
        val sAc = acousticSession ?: return ShortArray(0)
        val sCodec = codecStepSession ?: return ShortArray(0)

        if (bpeTokenizer == null || voiceMap.isEmpty()) {
            loadBundledAssets()
        }
        val tokenizer = bpeTokenizer ?: return ShortArray(0)
        val tEmb = textEmb ?: return ShortArray(0)
        val aEmb = audioEmb ?: return ShortArray(0)

        var phonemes = g2p.textToPhonemes(clauseText).trim()
        if (phonemes.isEmpty()) return ShortArray(0)
        if (phonemes.endsWith(",") || phonemes.endsWith(";") || phonemes.endsWith(":")) {
            phonemes = phonemes.dropLast(1) + "."
        }
        val phoneIds = tokenizer.encode(phonemes)
        if (phoneIds.isEmpty()) return ShortArray(0)

        val resolvedId = VieNeuConstants.resolveVoiceId(voiceId)
        val voice = voiceMap[resolvedId]
            ?: voiceMap[VieNeuConstants.DEFAULT_TURBO_VOICE]
            ?: voiceMap.values.firstOrNull()
            ?: return ShortArray(0)

        val anchor = computeSpeakerAnchor(voice.spk)
        val promptEmbeds = buildPromptEmbeddings(phoneIds, voice, anchor, tEmb, aEmb)
        val tPrompt = (phoneIds.size + 3) + voice.tRef
        val maxNewFrames = computeMaxExpectedFrames(phonemes)

        val rng = Random(42L + clauseText.hashCode().toLong())
        val repHistory = Array(N_VQ) { SlidingChannelWindow(REPETITION_WINDOW) }
        val stepEmbedBuf = FloatArray(HIDDEN_SIZE)
        val frameCodes = IntArray(N_VQ)
        val decFeed = HashMap<String, OnnxTensor>(2 + NUM_LAYERS * 2)

        var activeBackboneResult: OrtSession.Result? = null
        CodecStreamState(env).use { codecState ->
            AcousticFrameResources(env).use { acRes ->
                try {
                    val h = FloatArray(HIDDEN_SIZE)
                    val pastK = arrayOfNulls<OnnxTensor>(NUM_LAYERS)
                    val pastV = arrayOfNulls<OnnxTensor>(NUM_LAYERS)

                    OnnxTensor.createTensor(
                        env,
                        FloatBuffer.wrap(promptEmbeds),
                        longArrayOf(1L, tPrompt.toLong(), HIDDEN_SIZE.toLong())
                    ).use { promptTensor ->
                        val preRes = sPre.run(mapOf("inputs_embeds" to promptTensor))
                        activeBackboneResult = preRes
                        val preHiddenFb = (preRes[0] as OnnxTensor).floatBuffer
                        preHiddenFb.position((tPrompt - 1) * HIDDEN_SIZE)
                        preHiddenFb.get(h, 0, HIDDEN_SIZE)

                        for (layer in 0 until NUM_LAYERS) {
                            pastK[layer] = preRes[1 + layer] as OnnxTensor
                            pastV[layer] = preRes[1 + NUM_LAYERS + layer] as OnnxTensor
                        }
                    }

                    val pendingWindowFrames = IntArray(BATCH_DECODE_WINDOW_FRAMES * N_VQ)
                    var pendingCount = 0
                    val fullClauseWavParts = ArrayList<FloatArray>(8)

                    for (t in 0 until maxNewFrames) {
                        if (!shouldContinue()) return ShortArray(0)

                        val isEos = sampleAcousticFrame(
                            env = env,
                            sAc = sAc,
                            acRes = acRes,
                            h = h,
                            tEmb = tEmb,
                            aEmb = aEmb,
                            repHistory = repHistory,
                            rng = rng,
                            outCodes = frameCodes
                        )

                        System.arraycopy(frameCodes, 0, pendingWindowFrames, pendingCount * N_VQ, N_VQ)
                        pendingCount++

                        val isLastAllowedStep = isEos || (t == maxNewFrames - 1)

                        if (!isEos && t < maxNewFrames - 1) {
                            buildGeneratedSlotEmbedding(frameCodes, anchor, tEmb, aEmb, stepEmbedBuf)
                            OnnxTensor.createTensor(
                                env,
                                FloatBuffer.wrap(stepEmbedBuf),
                                longArrayOf(1L, 1L, HIDDEN_SIZE.toLong())
                            ).use { seTensor ->
                                OnnxTensor.createTensor(
                                    env,
                                    LongBuffer.wrap(longArrayOf((tPrompt + t).toLong())),
                                    longArrayOf(1L, 1L)
                                ).use { posTensor ->
                                    decFeed.clear()
                                    decFeed["inputs_embeds"] = seTensor
                                    decFeed["position_ids"] = posTensor
                                    for (layer in 0 until NUM_LAYERS) {
                                        decFeed["past_k_$layer"] = pastK[layer]!!
                                        decFeed["past_v_$layer"] = pastV[layer]!!
                                    }

                                    val nextRes = sDec.run(decFeed)
                                    val nextHiddenFb = (nextRes[0] as OnnxTensor).floatBuffer
                                    nextHiddenFb.position(0)
                                    nextHiddenFb.get(h, 0, HIDDEN_SIZE)
                                    for (layer in 0 until NUM_LAYERS) {
                                        pastK[layer] = nextRes[1 + layer] as OnnxTensor
                                        pastV[layer] = nextRes[1 + NUM_LAYERS + layer] as OnnxTensor
                                    }
                                    activeBackboneResult?.close()
                                    activeBackboneResult = nextRes
                                }
                            }
                        }

                        if (pendingCount >= BATCH_DECODE_WINDOW_FRAMES || isLastAllowedStep) {
                            val wavPart = codecState.decodeFrames(sCodec, env, pendingWindowFrames, pendingCount)
                            pendingCount = 0
                            if (wavPart.isNotEmpty()) {
                                fullClauseWavParts.add(wavPart)
                            }
                        }

                        if (isEos) break
                    }

                    if (fullClauseWavParts.isEmpty()) return ShortArray(0)
                    val totalWavLen = fullClauseWavParts.sumOf { it.size }
                    val mergedWav = if (fullClauseWavParts.size == 1) {
                        fullClauseWavParts[0]
                    } else {
                        val dst = FloatArray(totalWavLen)
                        var pos = 0
                        for (p in fullClauseWavParts) {
                            System.arraycopy(p, 0, dst, pos, p.size)
                            pos += p.size
                        }
                        dst
                    }
                    val tempoAdjusted = applySpeedAndPitch48k(mergedWav, speed, pitch)
                    return postProcessWaveform48k(
                        wav = tempoAdjusted,
                        trailingPauseMs = trailingPauseMs,
                        warmVoiceFilter = warmVoiceFilter
                    )
                } finally {
                    try {
                        activeBackboneResult?.close()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun computeSpeakerAnchor(spk: FloatArray): FloatArray {
        val w = xvecW ?: return FloatArray(HIDDEN_SIZE)
        val b = xvecB ?: return FloatArray(HIDDEN_SIZE)
        val lnW = xvecLnW ?: return FloatArray(HIDDEN_SIZE)
        val lnB = xvecLnB ?: return FloatArray(HIDDEN_SIZE)

        val proj = FloatArray(HIDDEN_SIZE)
        var sum = 0.0
        for (o in 0 until HIDDEN_SIZE) {
            val rowOff = o * SPEAKER_DIM
            var acc = b[o]
            var i = 0
            while (i < SPEAKER_DIM) {
                acc += w[rowOff + i] * spk[i] +
                    w[rowOff + i + 1] * spk[i + 1] +
                    w[rowOff + i + 2] * spk[i + 2] +
                    w[rowOff + i + 3] * spk[i + 3]
                i += 4
            }
            proj[o] = acc
            sum += acc.toDouble()
        }
        val mean = (sum / HIDDEN_SIZE.toDouble()).toFloat()
        var varAcc = 0.0
        for (o in 0 until HIDDEN_SIZE) {
            val d = proj[o] - mean
            varAcc += (d * d).toDouble()
        }
        val invStd = (1.0 / sqrt(varAcc / HIDDEN_SIZE.toDouble() + xvecLnEps.toDouble())).toFloat()
        for (o in 0 until HIDDEN_SIZE) {
            proj[o] = (proj[o] - mean) * invStd * lnW[o] + lnB[o]
        }
        return proj
    }

    private fun buildPromptEmbeddings(
        phoneIds: IntArray,
        voice: TurboVoicePreset,
        anchor: FloatArray,
        tEmb: FloatArray,
        aEmb: Array<FloatArray>
    ): FloatArray {
        val tText = phoneIds.size + 3
        val tTotal = tText + voice.tRef
        val out = FloatArray(tTotal * HIDDEN_SIZE)

        for (r in 0 until tText) {
            val textToken = when (r) {
                0 -> DEFAULT_STYLE_ID
                1 -> TOKEN_TPS
                tText - 1 -> TOKEN_TPE
                else -> phoneIds[r - 2]
            }.coerceIn(0, TEXT_VOCAB_SIZE - 1)

            val dstOff = r * HIDDEN_SIZE
            val srcOff = textToken * HIDDEN_SIZE
            for (d in 0 until HIDDEN_SIZE) {
                out[dstOff + d] = tEmb[srcOff + d] + anchor[d]
            }
        }

        val refTextOff = TOKEN_REF_SLOT * HIDDEN_SIZE
        val refCodes = voice.refCodes
        for (r in 0 until voice.tRef) {
            val dstOff = (tText + r) * HIDDEN_SIZE
            for (d in 0 until HIDDEN_SIZE) {
                out[dstOff + d] = tEmb[refTextOff + d] + anchor[d]
            }
            val codeRowOff = r * N_VQ
            for (ch in 0 until N_VQ) {
                val code = refCodes[codeRowOff + ch].toInt() and 0xFFFF
                if (code in 0 until AUDIO_VOCAB_SIZE) {
                    val chTable = aEmb[ch]
                    val codeOff = code * HIDDEN_SIZE
                    for (d in 0 until HIDDEN_SIZE) {
                        out[dstOff + d] += chTable[codeOff + d]
                    }
                }
            }
        }
        return out
    }

    private fun buildGeneratedSlotEmbedding(
        codes: IntArray,
        anchor: FloatArray,
        tEmb: FloatArray,
        aEmb: Array<FloatArray>,
        outEmbed: FloatArray
    ) {
        val sgsOff = TOKEN_SGS * HIDDEN_SIZE
        for (d in 0 until HIDDEN_SIZE) {
            outEmbed[d] = tEmb[sgsOff + d] + anchor[d]
        }
        for (ch in 0 until N_VQ) {
            val code = codes[ch]
            if (code in 0 until AUDIO_VOCAB_SIZE) {
                val chTable = aEmb[ch]
                val codeOff = code * HIDDEN_SIZE
                for (d in 0 until HIDDEN_SIZE) {
                    outEmbed[d] += chTable[codeOff + d]
                }
            }
        }
    }

    /**
     * Sinh 16 mã RVQ cho 1 frame âm thanh bằng `vieneu_acoustic_cached.onnx` với Tensor vị trí tái sử dụng và `dot768` unrolled.
     */
    private fun sampleAcousticFrame(
        env: OrtEnvironment,
        sAc: OrtSession,
        acRes: AcousticFrameResources,
        h: FloatArray,
        tEmb: FloatArray,
        aEmb: Array<FloatArray>,
        repHistory: Array<SlidingChannelWindow>,
        rng: Random,
        outCodes: IntArray
    ): Boolean {
        val tok0 = acRes.tok0
        val slot0 = acRes.slot0
        val slotVec = acRes.slotVec
        val stepInBuf = acRes.stepInBuf

        System.arraycopy(h, 0, tok0, 0, HIDDEN_SIZE)
        System.arraycopy(tEmb, TOKEN_SGS * HIDDEN_SIZE, tok0, HIDDEN_SIZE, HIDDEN_SIZE)

        var activeAcRes: OrtSession.Result? = null
        try {
            var pk0: OnnxTensor
            var pv0: OnnxTensor

            OnnxTensor.createTensor(env, FloatBuffer.wrap(tok0), longArrayOf(1L, 2L, HIDDEN_SIZE.toLong())).use { tokTensor ->
                val feed0 = acRes.acFeed0
                feed0.clear()
                feed0["token_emb"] = tokTensor
                feed0["position_ids"] = acRes.pos01Tensor
                feed0["past_k_0"] = acRes.emptyAcTensor
                feed0["past_v_0"] = acRes.emptyAcTensor

                val res0 = sAc.run(feed0)
                activeAcRes = res0
                val fb0 = (res0[0] as OnnxTensor).floatBuffer
                fb0.position(0)
                fb0.get(slot0, 0, HIDDEN_SIZE)
                fb0.get(slotVec, 0, HIDDEN_SIZE)
                pk0 = res0[1] as OnnxTensor
                pv0 = res0[2] as OnnxTensor
            }

            var bestTextToken = 0
            var bestTextLogit = Float.NEGATIVE_INFINITY
            for (v in 0 until TEXT_VOCAB_SIZE) {
                val dot = dot768(slot0, 0, tEmb, v * HIDDEN_SIZE)
                if (dot > bestTextLogit) {
                    bestTextLogit = dot
                    bestTextToken = v
                }
            }
            val isEos = (bestTextToken == TOKEN_EOS_SPEECH)

            val c0 = sampleCodebookToken(slotVec, aEmb[0], repHistory[0], rng)
            repHistory[0].add(c0)
            outCodes[0] = c0

            val feedStep = acRes.acFeedStep
            for (ch in 1 until N_VQ) {
                val prevCode = outCodes[ch - 1]
                System.arraycopy(aEmb[ch - 1], prevCode * HIDDEN_SIZE, stepInBuf, 0, HIDDEN_SIZE)

                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(stepInBuf),
                    longArrayOf(1L, 1L, HIDDEN_SIZE.toLong())
                ).use { stepTokTensor ->
                    feedStep.clear()
                    feedStep["token_emb"] = stepTokTensor
                    feedStep["position_ids"] = acRes.stepPosTensors[ch]
                    feedStep["past_k_0"] = pk0
                    feedStep["past_v_0"] = pv0

                    val nextAcRes = sAc.run(feedStep)
                    val fb = (nextAcRes[0] as OnnxTensor).floatBuffer
                    fb.position(0)
                    fb.get(slotVec, 0, HIDDEN_SIZE)
                    pk0 = nextAcRes[1] as OnnxTensor
                    pv0 = nextAcRes[2] as OnnxTensor
                    activeAcRes?.close()
                    activeAcRes = nextAcRes
                }

                val ck = sampleCodebookToken(slotVec, aEmb[ch], repHistory[ch], rng)
                repHistory[ch].add(ck)
                outCodes[ch] = ck
            }

            return isEos
        } finally {
            try {
                activeAcRes?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun sampleCodebookToken(
        vec: FloatArray,
        chEmb: FloatArray,
        history: SlidingChannelWindow,
        rng: Random
    ): Int {
        val invTemp = 1.0f / SAMPLE_TEMPERATURE
        val hasHistory = history.distinctActive > 0

        val topIdx = IntArray(SAMPLE_TOP_K) { -1 }
        val topVal = FloatArray(SAMPLE_TOP_K) { Float.NEGATIVE_INFINITY }
        var minSlot = 0
        var minVal = Float.NEGATIVE_INFINITY

        for (code in 0 until AUDIO_VOCAB_SIZE) {
            var dot = dot768(vec, 0, chEmb, code * HIDDEN_SIZE)
            if (hasHistory && history.isSeen(code)) {
                dot = if (dot < 0f) dot * REPETITION_PENALTY else dot / REPETITION_PENALTY
            }
            val scaled = dot * invTemp

            if (scaled > minVal) {
                topIdx[minSlot] = code
                topVal[minSlot] = scaled
                var newMinSlot = 0
                var newMinVal = topVal[0]
                for (k in 1 until SAMPLE_TOP_K) {
                    if (topVal[k] < newMinVal) {
                        newMinVal = topVal[k]
                        newMinSlot = k
                    }
                }
                minSlot = newMinSlot
                minVal = newMinVal
            }
        }

        for (i in 1 until SAMPLE_TOP_K) {
            val keyVal = topVal[i]
            val keyIdx = topIdx[i]
            var j = i - 1
            while (j >= 0 && topVal[j] < keyVal) {
                topVal[j + 1] = topVal[j]
                topIdx[j + 1] = topIdx[j]
                j--
            }
            topVal[j + 1] = keyVal
            topIdx[j + 1] = keyIdx
        }

        val maxLogit = topVal[0]
        val probs = FloatArray(SAMPLE_TOP_K)
        var sumExp = 0f
        for (k in 0 until SAMPLE_TOP_K) {
            val e = exp((topVal[k] - maxLogit).toDouble()).toFloat()
            probs[k] = e
            sumExp += e
        }
        if (sumExp <= 0f) return topIdx[0].coerceAtLeast(0)

        var cumProb = 0f
        var keptSum = 0f
        var keptCount = 0
        for (k in 0 until SAMPLE_TOP_K) {
            val p = probs[k] / sumExp
            if (k == 0 || cumProb < SAMPLE_TOP_P) {
                probs[k] = p
                keptSum += p
                keptCount = k + 1
            } else {
                probs[k] = 0f
            }
            cumProb += p
        }

        val r = rng.nextFloat() * keptSum
        var acc = 0f
        for (k in 0 until keptCount) {
            acc += probs[k]
            if (r <= acc) {
                return topIdx[k].coerceAtLeast(0)
            }
        }
        return topIdx[(keptCount - 1).coerceAtLeast(0)].coerceAtLeast(0)
    }

    /**
     * Đếm số âm tiết trực tiếp trên chuỗi âm vị IPA đã mở rộng số (`phonemes`) theo chuẩn `core_utils.py`,
     * đảm bảo các câu chứa con số lớn ("Năm 1995, có 125.000 người") luôn có trần frame rộng rãi không bị cắt mất từ.
     */
    private fun computeMaxExpectedFrames(phonemes: String): Int {
        val hasEmotionTag = phonemes.contains("<|emotion_")
        val stripped = phonemes.replace(SPECIAL_TAG_REGEX, "").trim()
        var cap = minOf(MAX_NEW_FRAMES_HARD, 32 + ceil(2.2 * stripped.length).toInt())
        if (!hasEmotionTag) {
            val syllableCount = IPA_VOWEL_SYLLABLE_REGEX.findAll(stripped).count().coerceAtLeast(1)
            if (syllableCount <= 4 && stripped.length <= 24 * syllableCount) {
                val shortCap = 26 + 14 * (syllableCount - 1)
                cap = minOf(cap, shortCap)
            }
        }
        return cap.coerceAtLeast(20)
    }

    private fun applySpeedAndPitch48k(wav: FloatArray, speed: Float, pitch: Float): FloatArray {
        if (wav.isEmpty()) return wav
        val wsolaTempo = (speed / pitch).coerceIn(0.55f, 2.2f)
        var current = if (abs(wsolaTempo - 1.0f) > 0.02f) {
            wsolaTimeStretch48k(wav, VieNeuConstants.TURBO_SAMPLE_RATE, wsolaTempo)
        } else {
            wav
        }
        if (abs(pitch - 1.0f) > 0.015f) {
            current = resampleHermiteByRatio(current, pitch)
        }
        return current
    }

    private fun wsolaTimeStretch48k(input: FloatArray, sampleRate: Int, tempo: Float): FloatArray {
        val windowSize = (0.024f * sampleRate).toInt()
        val halfWin = windowSize / 2
        val searchRange = (0.006f * sampleRate).toInt()

        if (input.size < windowSize * 2) return input

        val targetOutSamples = (input.size / tempo).roundToInt().coerceAtLeast(windowSize)
        val out = FloatArray(targetOutSamples + windowSize)

        val hann = FloatArray(windowSize) { i ->
            (0.5 * (1.0 - cos(2.0 * PI * i / (windowSize - 1)))).toFloat()
        }

        var prevChosenInPos = 0
        var outPos = 0
        var frameIdx = 0

        for (i in 0 until windowSize) {
            out[i] = input[i] * hann[i]
        }
        for (i in 0 until halfWin) {
            out[i] = input[i]
        }

        val naturalNext = FloatArray(halfWin)
        while (outPos + halfWin < targetOutSamples) {
            frameIdx++
            val targetInPos = (frameIdx * halfWin * tempo).roundToInt()
            if (targetInPos + windowSize >= input.size) break

            val prevNaturalStart = prevChosenInPos + halfWin
            val bestPos = if (prevNaturalStart + halfWin <= input.size) {
                var normA = 0f
                for (i in 0 until halfWin) {
                    val v = input[prevNaturalStart + i]
                    naturalNext[i] = v
                    if ((i and 3) == 0) normA += v * v
                }

                val minCandidate = (targetInPos - searchRange).coerceAtLeast(0)
                val maxCandidate = (targetInPos + searchRange).coerceAtMost(input.size - windowSize)

                if (normA < 1e-6f || minCandidate >= maxCandidate) {
                    targetInPos.coerceIn(0, input.size - windowSize)
                } else {
                    var chosen = targetInPos.coerceIn(minCandidate, maxCandidate)
                    var bestScore = Float.NEGATIVE_INFINITY
                    var cand = minCandidate
                    while (cand <= maxCandidate) {
                        var dot = 0f
                        var normB = 0f
                        var i = 0
                        while (i < halfWin) {
                            val b = input[cand + i]
                            dot += naturalNext[i] * b
                            normB += b * b
                            i += 4
                        }
                        val denom = sqrt((normA * normB).toDouble()).toFloat() + 1e-6f
                        val ncc = dot / denom
                        if (ncc > bestScore) {
                            bestScore = ncc
                            chosen = cand
                        }
                        cand += 4
                    }
                    chosen
                }
            } else {
                targetInPos.coerceIn(0, input.size - windowSize)
            }

            prevChosenInPos = bestPos
            outPos += halfWin
            if (outPos + windowSize > out.size) break

            for (i in 0 until windowSize) {
                out[outPos + i] += input[bestPos + i] * hann[i]
            }
        }

        val validLen = (outPos + halfWin).coerceIn(1, minOf(targetOutSamples, out.size))
        return out.copyOf(validLen)
    }

    private fun resampleHermiteByRatio(input: FloatArray, stepRatio: Float): FloatArray {
        if (input.size < 4) return input
        val outLen = (input.size / stepRatio).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val maxIdx = input.size - 1
        for (i in 0 until outLen) {
            val pos = i * stepRatio
            val idx = pos.toInt()
            val frac = pos - idx

            val y0 = input[(idx - 1).coerceIn(0, maxIdx)]
            val y1 = input[idx.coerceIn(0, maxIdx)]
            val y2 = input[(idx + 1).coerceIn(0, maxIdx)]
            val y3 = input[(idx + 2).coerceIn(0, maxIdx)]

            val c0 = y1
            val c1 = 0.5f * (y2 - y0)
            val c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3
            val c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2)

            out[i] = ((c3 * frac + c2) * frac + c1) * frac + c0
        }
        return out
    }

    /**
     * Hậu xử lý toàn mệnh đề 48.000 Hz HD với ngưỡng im lặng rất nhẹ (-56 dB = 0.0016f)
     * và biên an toàn rộng (75ms đầu / 125ms đuôi) để giữ trọn 100% âm gió đầu và phụ âm cuối từ.
     */
    private fun postProcessWaveform48k(
        wav: FloatArray,
        trailingPauseMs: Int,
        warmVoiceFilter: Boolean
    ): ShortArray {
        if (wav.isEmpty()) return ShortArray(0)
        val sr = VieNeuConstants.TURBO_SAMPLE_RATE
        val threshold = 0.0016f

        var firstActive = -1
        var lastActive = -1
        for (i in wav.indices) {
            if (abs(wav[i]) > threshold) {
                if (firstActive == -1) firstActive = i
                lastActive = i
            }
        }

        val startIdx: Int
        val endIdx: Int
        if (firstActive != -1 && lastActive >= firstActive) {
            startIdx = (firstActive - (0.075f * sr).toInt()).coerceAtLeast(0)
            endIdx = (lastActive + (0.125f * sr).toInt()).coerceAtMost(wav.size)
        } else {
            startIdx = 0
            endIdx = wav.size
        }

        val voiceLength = (endIdx - startIdx).coerceAtLeast(0)
        if (voiceLength == 0) return ShortArray(0)

        val fadeInSamples = (0.018f * sr).toInt().coerceAtMost(voiceLength / 2)
        val fadeOutSamples = (0.036f * sr).toInt().coerceAtMost(voiceLength / 2)
        val pauseSamples = ((trailingPauseMs / 1000f) * sr).toInt().coerceAtLeast(0)
        val leadInSamples = (0.020f * sr).toInt()
        val totalLength = leadInSamples + voiceLength + pauseSamples

        return WarmAudioDspProcessor.processPcm(
            wav = wav,
            startIdx = startIdx,
            voiceLength = voiceLength,
            fadeInSamples = fadeInSamples,
            fadeOutSamples = fadeOutSamples,
            leadInSamples = leadInSamples,
            totalLength = totalLength,
            warmEnabled = warmVoiceFilter,
            sampleRate = sr
        )
    }

    @Synchronized
    fun unloadSessions() {
        try {
            prefillSession?.close()
            decodeStepSession?.close()
            acousticSession?.close()
            codecStepSession?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi giải phóng phiên ONNX VieNeu v3 Turbo: ${e.message}")
        } finally {
            prefillSession = null
            decodeStepSession = null
            acousticSession = null
            codecStepSession = null
            textEmb = null
            audioEmb = null
            xvecW = null
            xvecB = null
            xvecLnW = null
            xvecLnB = null
        }
    }

    fun release() {
        unloadSessions()
        ortEnv = null
    }
}
