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
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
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
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Engine suy luận giọng đọc AI On-Device tốc độ cao cho **VieNeu-TTS v3 Turbo (48kHz HD • 25 Giọng • ONNX INT8)**
 * (`pnnbao-ump/VieNeu-TTS-v3-Turbo` + `OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano-ONNX`).
 *
 * Bộ 4 tối ưu hóa tăng tốc đột phá trên di động (v2.5.2):
 * 1. **C++ ARM64 NEON SIMD Pre-Packed INT8 Head Sessions (`turbo_heads_graphs.bin`)**: Chuyển toàn bộ phép nhân 16 tầng
 *    Codebook (50.3 MB) và Text EOS Head khỏi vòng lặp Kotlin JVM sang 17 đồ thị `MatMulInteger` Pre-Packed chạy trực tiếp
 *    bằng tập lệnh phần cứng C++ SIMD (Zero-Copy nối thẳng Tensor `[1, 1, 768]` ở các kênh `1..15`), giảm ~38 MB RAM JVM.
 * 2. **Fast Energy-Valley Reference Trimming (`turbo_voices.bin`)**: Rút gọn `ref_codes` của 25 giọng về đúng điểm lặng
 *    tự nhiên ~26 frame (~2.1s), giảm hơn 55% token tham chiếu trong Prefill và bộ nhớ KV-Cache ở mọi bước giải mã.
 * 3. **Dual Thread-Pool Architecture + XNNPACK**: Ghim `2–3 luồng nhân xung cao (Prime/Big Cores)` cho các mạng bước nhỏ
 *    `1x1x768` (`acoustic`, `decode_step`, `heads`) để không bị kẹt rào chắn bởi nhân tiết kiệm điện, và mở `4–6 luồng + XNNPACK`
 *    cho mạng tính theo lô lớn (`prefill`, `MOSS 48kHz Codec`).
 * 4. **Single-Shot 64-Frame MOSS Codec Window**: Giải mã trọn câu thông thường (<= 5.1 giây) chỉ trong 1 lượt gọi JNI duy nhất.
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
    ) {
        val speakerEmbCsv: String by lazy {
            spk.joinToString(",") { String.format(java.util.Locale.US, "%.6f", it) }
        }
        val refCodesCsv: String by lazy {
            buildString(refCodes.size * 5) {
                for (i in refCodes.indices) {
                    if (i > 0) append(' ')
                    append(refCodes[i].toInt())
                }
            }
        }
    }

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
        val slot1 = FloatArray(HIDDEN_SIZE)
        val stepInBuf = FloatArray(HIDDEN_SIZE)
        val logitsBuf = FloatArray(AUDIO_VOCAB_SIZE)
        val acFeed0 = HashMap<String, OnnxTensor>(8)
        val acFeedStep = HashMap<String, OnnxTensor>(8)
        val headFeed = HashMap<String, OnnxTensor>(2)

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
        private const val GGUF_Q4_FILE = "vieneu-v3-turbo-q4_k.gguf"
        private const val GGUF_Q4_URL =
            "https://github.com/toai002/NovelR/releases/download/vieneu-v3-turbo-q4_k/$GGUF_Q4_FILE"

        val GGUF_Q4_SPEC = ModelFileSpec(
            fileName = GGUF_Q4_FILE,
            url = GGUF_Q4_URL,
            expectedBytes = 133_169_152L,
            minValidBytes = 100_000_000L
        )

        private const val CODEC_META_ASSET_PATH = "vieneu_v3_turbo/codec_browser_onnx_meta.json"
        private const val VOICES_ASSET_PATH = "vieneu_v3_turbo/turbo_voices.bin"
        private const val HEADS_GRAPHS_ASSET_PATH = "vieneu_v3_turbo/turbo_heads_graphs.bin"

        private const val PREFILL_FILE = "vieneu_prefill.onnx"
        private const val DECODE_STEP_FILE = "vieneu_decode_step.onnx"
        private const val ACOUSTIC_CACHED_FILE = "vieneu_acoustic_cached.onnx"
        private const val BACKBONE_SHARED_DATA_FILE = "vieneu_backbone_shared.data"
        private const val HEADS_NPZ_FILE = "vieneu_v3_heads.npz"
        private const val MOSS_DECODE_STEP_FILE = "moss_audio_tokenizer_decode_step.onnx"
        private const val MOSS_DECODE_SHARED_DATA_FILE = "moss_audio_tokenizer_decode_shared.data"

        // Bộ nhớ đệm INT8 chuyển đổi một lần ngay trên máy từ vieneu_v3_heads.npz (không cần tải thêm từ mạng)
        private const val HEADS_INT8_EXT_DATA_FILE = "vieneu_heads_v2_int8.data"
        private const val HEADS_JVM_CACHE_FILE = "vieneu_heads_v2_jvm.bin"
        private const val EXPECTED_HEADS_INT8_DATA_BYTES = 12_971_916L
        private const val EXPECTED_HEADS_JVM_CACHE_BYTES = 14_534_660L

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

        private const val SAMPLE_TEMPERATURE = 0.75f
        private const val SAMPLE_TOP_K = 25
        private const val SAMPLE_TOP_P = 0.95f
        private const val REPETITION_PENALTY = 1.2f
        private const val REPETITION_WINDOW = 64
        private const val MAX_NEW_FRAMES_HARD = 300

        // Cửa sổ giải mã MOSS 48kHz 64 frame (~5.12s/lượt): giải mã trọn 1 câu thông thường chỉ trong 1 lần gọi JNI!
        private const val BATCH_DECODE_WINDOW_FRAMES = 64

        private const val STREAM_CLAUSE_MIN_SPLIT_LEN = 165
        private const val STREAM_CLAUSE_TARGET_LEN = 115
        private const val STREAM_CLAUSE_MAX_LEN = 170
        private const val MIN_CLAUSE_WORDS = 7
        private val CLAUSE_BOUNDARY_REGEX = Regex("(?<=[,;:])\\s+|\\s+(?=[—–-])")
        private val SPECIAL_TAG_REGEX = Regex("<\\|[^|]+\\|>")
        private val IPA_VOWEL_SYLLABLE_REGEX = Regex("[aɐɑæɛeəɜɪiɔoʊuʌy]+")
    }

    private val ggufBridge = VieNeuGgufBridge()

    val isGgufQ4Supported: Boolean
        get() = VieNeuGgufBridge.isNativeLibraryAvailable()

    private var ortEnv: OrtEnvironment? = null
    private var prefillSession: OrtSession? = null
    private var decodeStepSession: OrtSession? = null
    private var acousticSession: OrtSession? = null
    private var codecStepSession: OrtSession? = null
    private var textHeadSession: OrtSession? = null
    private var audioHeadSessions: Array<OrtSession?> = arrayOfNulls(N_VQ)

    private val g2p = VietnameseG2P(context)

    @Volatile
    private var bpeTokenizer: VieNeuBpeTokenizer? = null

    @Volatile
    private var voiceMap: Map<String, TurboVoicePreset> = emptyMap()

    @Volatile
    private var textEmb: FloatArray? = null            // [419 * 768]
    @Volatile
    private var audioEmbQ: Array<ByteArray>? = null    // [16][1024 * 768] INT8 (nhẹ hơn 38MB so với FP32)
    @Volatile
    private var audioEmbScale: FloatArray? = null      // [16 * 1024]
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
            Log.i(TAG, "Đã nạp cấu hình VieNeu-TTS v3 Turbo Fast 48kHz (${voices.size} giọng đọc)")
        } catch (e: Exception) {
            Log.e(TAG, "Không thể nạp assets VieNeu v3 Turbo: ${e.message}", e)
        }
    }

    private fun activeModelSpecs(): List<ModelFileSpec> {
        return if (isGgufQ4Supported) listOf(GGUF_Q4_SPEC) else MODEL_SPECS
    }

    fun areAllModelsDownloaded(): Boolean {
        val dir = getModelsDir()
        return activeModelSpecs().all { spec ->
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
        val dir = getModelsDir()
        if (isGgufQ4Supported) {
            if (ggufBridge.isLoaded) {
                _modelStatus.value = VieNeuModelStatus.READY
                return
            }
            val ggufFile = File(dir, GGUF_Q4_FILE)
            if (ggufFile.exists() && ggufFile.length() >= GGUF_Q4_SPEC.minValidBytes) {
                val cores = Runtime.getRuntime().availableProcessors()
                val ggufThreads = if (cores >= 8) 3 else 2
                if (ggufBridge.load(ggufFile.absolutePath, threads = ggufThreads)) {
                    _modelStatus.value = VieNeuModelStatus.READY
                    cleanupLegacyOnnxFilesAsync(dir)
                    Log.i(TAG, "Đã nạp thành công VieNeu-TTS v3 Turbo GGUF Q4_K C++ ggml ($ggufThreads luồng, 127MB)")
                    return
                } else {
                    Log.e(TAG, "Không thể nạp file GGUF Q4_K: ${ggufFile.absolutePath}")
                    _modelStatus.value = VieNeuModelStatus.ERROR
                    return
                }
            }
        }

        if (prefillSession != null && decodeStepSession != null &&
            acousticSession != null && codecStepSession != null &&
            textHeadSession != null && audioHeadSessions.all { it != null } &&
            textEmb != null && audioEmbQ != null && audioEmbScale != null && xvecW != null
        ) {
            _modelStatus.value = VieNeuModelStatus.READY
            return
        }

        try {
            loadOrBuildQuantizedHeads(dir)
            unpackHeadGraphFilesIfNeeded(dir)

            val env = OrtEnvironment.getEnvironment()
            ortEnv = env

            val cores = Runtime.getRuntime().availableProcessors()
            // Chế độ Eco Mát Máy (v2.5.3):
            // - Gỡ bỏ XNNPACK spin-pool trùng lặp (tránh 8–12 luồng quay vòng gây nóng máy).
            // - Giới hạn 2 luồng cho các bước nhỏ lặp nhiều (acoustic, decode_step, 17 heads) và 2–3 luồng cho Prefill/Codec,
            //   tắt hoàn toàn allow_spinning để CPU chạy trong vùng điện năng tối ưu mà tốc độ vẫn giữ nguyên mượt mà.
            val fastStepThreads = 2
            val heavyBatchThreads = if (cores >= 8) 3 else 2

            OrtSession.SessionOptions().use { fastOpts ->
                fastOpts.setIntraOpNumThreads(fastStepThreads)
                fastOpts.setInterOpNumThreads(1)
                fastOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                fastOpts.setMemoryPatternOptimization(true)
                fastOpts.setCPUArenaAllocator(true)
                try {
                    fastOpts.addConfigEntry("session.intra_op.allow_spinning", "0")
                } catch (_: Exception) {}

                decodeStepSession = env.createSession(File(dir, DECODE_STEP_FILE).absolutePath, fastOpts)
                acousticSession = env.createSession(File(dir, ACOUSTIC_CACHED_FILE).absolutePath, fastOpts)
                textHeadSession = env.createSession(File(dir, "head_text.onnx").absolutePath, fastOpts)
                for (ch in 0 until N_VQ) {
                    audioHeadSessions[ch] = env.createSession(File(dir, "head_ch_$ch.onnx").absolutePath, fastOpts)
                }
            }

            OrtSession.SessionOptions().use { heavyOpts ->
                heavyOpts.setIntraOpNumThreads(heavyBatchThreads)
                heavyOpts.setInterOpNumThreads(1)
                heavyOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                heavyOpts.setMemoryPatternOptimization(true)
                heavyOpts.setCPUArenaAllocator(true)
                try {
                    heavyOpts.addConfigEntry("session.intra_op.allow_spinning", "0")
                } catch (_: Exception) {}

                prefillSession = env.createSession(File(dir, PREFILL_FILE).absolutePath, heavyOpts)
                codecStepSession = env.createSession(File(dir, MOSS_DECODE_STEP_FILE).absolutePath, heavyOpts)
            }

            _modelStatus.value = VieNeuModelStatus.READY
            _downloadProgress.value = 1f
            Log.i(
                TAG,
                "Đã khởi tạo VieNeu-TTS v3 Turbo Eco (C++ SIMD INT8 Pre-Packed Heads • fastThreads=$fastStepThreads, batchThreads=$heavyBatchThreads)!"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi khởi tạo phiên ONNX VieNeu v3 Turbo: ${e.message}", e)
            unloadSessions()
            _modelStatus.value = VieNeuModelStatus.ERROR
        }
    }

    private fun unpackHeadGraphFilesIfNeeded(dir: File) {
        val bytes = context.assets.open(HEADS_GRAPHS_ASSET_PATH).use { it.readBytes() }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val count = buf.int
        for (i in 0 until count) {
            val nameLen = buf.int
            val nameBytes = ByteArray(nameLen)
            buf.get(nameBytes)
            val fileName = String(nameBytes, Charsets.UTF_8)
            val contentLen = buf.int
            val content = ByteArray(contentLen)
            buf.get(content)

            val target = File(dir, fileName)
            if (!target.exists() || target.length() != contentLen.toLong()) {
                FileOutputStream(target).use { it.write(content) }
            }
        }
    }

    /**
     * Nạp nhanh từ cache nhị phân INT8 (`~35ms`), hoặc lượng tử hóa 1 lần duy nhất từ `vieneu_v3_heads.npz`
     * sang `vieneu_heads_v2_int8.data` (cho C++ ONNX MatMulInteger) + `vieneu_heads_v2_jvm.bin` (tiết kiệm 38MB RAM).
     */
    private fun loadOrBuildQuantizedHeads(dir: File) {
        if (textEmb != null && audioEmbQ != null && audioEmbScale != null && xvecW != null) return

        val extDataFile = File(dir, HEADS_INT8_EXT_DATA_FILE)
        val jvmCacheFile = File(dir, HEADS_JVM_CACHE_FILE)

        if (extDataFile.exists() && extDataFile.length() == EXPECTED_HEADS_INT8_DATA_BYTES &&
            jvmCacheFile.exists() && jvmCacheFile.length() == EXPECTED_HEADS_JVM_CACHE_BYTES
        ) {
            try {
                loadFromFastJvmCache(jvmCacheFile)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Cache INT8 cũ không khớp, tiến hành tạo lại: ${e.message}")
            }
        }

        val npzFile = File(dir, HEADS_NPZ_FILE)
        buildQuantizedCachesFromNpz(npzFile, extDataFile, jvmCacheFile)
    }

    private fun loadFromFastJvmCache(jvmCacheFile: File) {
        val ioBuf = ByteArray(64 * 1024)
        BufferedInputStream(FileInputStream(jvmCacheFile), 64 * 1024).use { input ->
            val tEmb = FloatArray(TEXT_VOCAB_SIZE * HIDDEN_SIZE)
            readFloatsLE(input, tEmb, ioBuf)

            val w = FloatArray(HIDDEN_SIZE * SPEAKER_DIM)
            readFloatsLE(input, w, ioBuf)

            val b = FloatArray(HIDDEN_SIZE)
            readFloatsLE(input, b, ioBuf)

            val lnW = FloatArray(HIDDEN_SIZE)
            readFloatsLE(input, lnW, ioBuf)

            val lnB = FloatArray(HIDDEN_SIZE)
            readFloatsLE(input, lnB, ioBuf)

            val epsArr = FloatArray(1)
            readFloatsLE(input, epsArr, ioBuf)

            val aScales = FloatArray(N_VQ * AUDIO_VOCAB_SIZE)
            readFloatsLE(input, aScales, ioBuf)

            val aQ = Array(N_VQ) { ByteArray(AUDIO_VOCAB_SIZE * HIDDEN_SIZE) }
            for (ch in 0 until N_VQ) {
                readFully(input, aQ[ch], 0, aQ[ch].size)
            }

            textEmb = tEmb
            xvecW = w
            xvecB = b
            xvecLnW = lnW
            xvecLnB = lnB
            xvecLnEps = epsArr[0]
            audioEmbScale = aScales
            audioEmbQ = aQ
        }
    }

    private fun buildQuantizedCachesFromNpz(npzFile: File, extDataFile: File, jvmCacheFile: File) {
        var loadedTextEmb: FloatArray? = null
        var loadedXvecW: FloatArray? = null
        var loadedXvecB: FloatArray? = null
        var loadedXvecLnW: FloatArray? = null
        var loadedXvecLnB: FloatArray? = null
        var loadedEps = 1e-5f
        var loadedAudioQ: Array<ByteArray>? = null
        val loadedAudioScales = FloatArray(N_VQ * AUDIO_VOCAB_SIZE)

        val extTmp = File(extDataFile.parentFile, "${extDataFile.name}.tmp")
        val jvmTmp = File(jvmCacheFile.parentFile, "${jvmCacheFile.name}.tmp")
        if (extTmp.exists()) extTmp.delete()
        if (jvmTmp.exists()) jvmTmp.delete()

        val ioBuf = ByteArray(64 * 1024)

        // Lượt 1: Đọc các bảng nhỏ (text_emb, xvec_*) trước và ghi trực tiếp khối chuyển vị INT8 của audio_emb ra extTmp
        // theo từng kênh 3.1MB để đỉnh bộ nhớ tạm trên Heap không bao giờ vượt quá 4MB!
        BufferedOutputStream(FileOutputStream(extTmp), 64 * 1024).use { extOut ->
            ZipInputStream(BufferedInputStream(FileInputStream(npzFile), 64 * 1024)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    when (entry.name.substringAfterLast('/')) {
                        "text_emb.npy" -> {
                            skipNpyHeader(zis)
                            val arr = FloatArray(TEXT_VOCAB_SIZE * HIDDEN_SIZE)
                            readFloatsLE(zis, arr, ioBuf)
                            loadedTextEmb = arr
                        }
                        "audio_emb.npy" -> {
                            skipNpyHeader(zis)
                            val aQ = Array(N_VQ) { ByteArray(AUDIO_VOCAB_SIZE * HIDDEN_SIZE) }
                            val singleChannelFloats = FloatArray(AUDIO_VOCAB_SIZE * HIDDEN_SIZE)
                            val transposedChannelBytes = ByteArray(HIDDEN_SIZE * AUDIO_VOCAB_SIZE)

                            for (ch in 0 until N_VQ) {
                                readFloatsLE(zis, singleChannelFloats, ioBuf)
                                val qCh = aQ[ch]
                                val scaleBase = ch * AUDIO_VOCAB_SIZE

                                for (code in 0 until AUDIO_VOCAB_SIZE) {
                                    val rowOff = code * HIDDEN_SIZE
                                    var maxAbs = 1e-8f
                                    for (d in 0 until HIDDEN_SIZE) {
                                        val av = abs(singleChannelFloats[rowOff + d])
                                        if (av > maxAbs) maxAbs = av
                                    }
                                    val sc = maxAbs / 127.0f
                                    loadedAudioScales[scaleBase + code] = sc
                                    val invSc = 1.0f / sc
                                    for (d in 0 until HIDDEN_SIZE) {
                                        val q = (singleChannelFloats[rowOff + d] * invSc).roundToInt().coerceIn(-127, 127).toByte()
                                        qCh[rowOff + d] = q
                                        transposedChannelBytes[d * AUDIO_VOCAB_SIZE + code] = q
                                    }
                                }
                                extOut.write(transposedChannelBytes)
                            }
                            loadedAudioQ = aQ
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

            val tEmb = loadedTextEmb ?: throw IllegalStateException("Thiếu text_emb.npy")
            if (loadedAudioQ == null || loadedXvecW == null || loadedXvecB == null ||
                loadedXvecLnW == null || loadedXvecLnB == null
            ) {
                throw IllegalStateException("File vieneu_v3_heads.npz thiếu bảng trọng số bắt buộc")
            }

            // Ghi tiếp: a_scales [16 * 1024 float32] + t_wT [768 * 419 int8] + t_scales [419 float32] vào cuối extTmp
            // Lưu ý: nếu trong .npz mà text_emb nằm trước audio_emb thì ở trên extOut đã ghi đúng 16 kênh aw_b trước,
            // nên thứ tự trong extTmp luôn chuẩn 100%: aw_b -> as_b -> tw_b -> ts_b!
            writeFloatsLE(extOut, loadedAudioScales, ioBuf)

            val textScales = FloatArray(TEXT_VOCAB_SIZE)
            val textTransposed = ByteArray(HIDDEN_SIZE * TEXT_VOCAB_SIZE)
            for (v in 0 until TEXT_VOCAB_SIZE) {
                val rowOff = v * HIDDEN_SIZE
                var maxAbs = 1e-8f
                for (d in 0 until HIDDEN_SIZE) {
                    val av = abs(tEmb[rowOff + d])
                    if (av > maxAbs) maxAbs = av
                }
                val sc = maxAbs / 127.0f
                textScales[v] = sc
                val invSc = 1.0f / sc
                for (d in 0 until HIDDEN_SIZE) {
                    val q = (tEmb[rowOff + d] * invSc).roundToInt().coerceIn(-127, 127).toByte()
                    textTransposed[d * TEXT_VOCAB_SIZE + v] = q
                }
            }
            extOut.write(textTransposed)
            writeFloatsLE(extOut, textScales, ioBuf)
            extOut.flush()
        }

        // Ghi cache JVM nhanh cho các lần mở app sau (~35ms load)
        val aQFinal = loadedAudioQ!!
        BufferedOutputStream(FileOutputStream(jvmTmp), 64 * 1024).use { jvmOut ->
            writeFloatsLE(jvmOut, loadedTextEmb!!, ioBuf)
            writeFloatsLE(jvmOut, loadedXvecW!!, ioBuf)
            writeFloatsLE(jvmOut, loadedXvecB!!, ioBuf)
            writeFloatsLE(jvmOut, loadedXvecLnW!!, ioBuf)
            writeFloatsLE(jvmOut, loadedXvecLnB!!, ioBuf)
            writeFloatsLE(jvmOut, floatArrayOf(loadedEps), ioBuf)
            writeFloatsLE(jvmOut, loadedAudioScales, ioBuf)
            for (ch in 0 until N_VQ) {
                jvmOut.write(aQFinal[ch])
            }
            jvmOut.flush()
        }

        if (extDataFile.exists()) extDataFile.delete()
        if (!extTmp.renameTo(extDataFile)) {
            extTmp.copyTo(extDataFile, overwrite = true)
            extTmp.delete()
        }

        if (jvmCacheFile.exists()) jvmCacheFile.delete()
        if (!jvmTmp.renameTo(jvmCacheFile)) {
            jvmTmp.copyTo(jvmCacheFile, overwrite = true)
            jvmTmp.delete()
        }

        textEmb = loadedTextEmb
        audioEmbQ = aQFinal
        audioEmbScale = loadedAudioScales
        xvecW = loadedXvecW
        xvecB = loadedXvecB
        xvecLnW = loadedXvecLnW
        xvecLnB = loadedXvecLnB
        xvecLnEps = loadedEps
        Log.i(TAG, "Đã tạo xong bộ đệm INT8 C++ SIMD cho 17 Head Graphs (${extDataFile.length()} bytes)")
    }

    private fun writeFloatsLE(out: OutputStream, src: FloatArray, ioBuf: ByteArray) {
        val bb = ByteBuffer.wrap(ioBuf).order(ByteOrder.LITTLE_ENDIAN)
        val maxFloats = ioBuf.size / 4
        var off = 0
        while (off < src.size) {
            val count = minOf(maxFloats, src.size - off)
            bb.clear()
            bb.asFloatBuffer().put(src, off, count)
            out.write(ioBuf, 0, count * 4)
            off += count
        }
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
            if (n < 0) throw EOFException("Kết thúc luồng bất ngờ ($total / $len bytes)")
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
        val specs = activeModelSpecs()
        val totalExpectedBytes = specs.sumOf { it.expectedBytes }.coerceAtLeast(1L)
        var completedBytes = 0L

        try {
            for (spec in specs) {
                val targetFile = File(dir, spec.fileName)
                if (targetFile.exists() && targetFile.length() >= spec.minValidBytes) {
                    completedBytes += targetFile.length()
                }
            }
            val initialProgress = (completedBytes.toFloat() / totalExpectedBytes).coerceIn(0f, 0.99f)
            _downloadProgress.value = initialProgress
            onProgress(initialProgress)

            for (spec in specs) {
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
                        val progress = (completedBytes.toFloat() / totalExpectedBytes).coerceIn(0.01f, 0.99f)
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
                setRequestProperty("User-Agent", "NovelR-Android/2.5.2")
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
        isBackgroundPrefetch = false,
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
        isBackgroundPrefetch = true,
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
        isBackgroundPrefetch: Boolean,
        onClauseReady: (ShortArray) -> Unit
    ): ShortArray = withContext(Dispatchers.Default) {
        if (text.isBlank()) return@withContext ShortArray(0)

        // Khi chạy nạp đệm ngầm (Prefetch), hạ nhẹ độ ưu tiên luồng để bộ lập lịch EAS của Android
        // giữ xung nhịp CPU ở mức tiết kiệm điện & mát máy thay vì ép xung Turbo đỉnh.
        val prevPriority = if (isBackgroundPrefetch) {
            try {
                val p = android.os.Process.getThreadPriority(android.os.Process.myTid())
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                p
            } catch (_: Throwable) {
                Int.MIN_VALUE
            }
        } else {
            Int.MIN_VALUE
        }
        try {
        val isEngineReady = if (isGgufQ4Supported) {
            ggufBridge.isLoaded
        } else {
            prefillSession != null && decodeStepSession != null &&
                acousticSession != null && codecStepSession != null &&
                textHeadSession != null && audioEmbQ != null && textEmb != null
        }
        if (_modelStatus.value != VieNeuModelStatus.READY || !isEngineReady) {
            if (areAllModelsDownloaded()) {
                loadSessions()
            }
            val readyAfterLoad = if (isGgufQ4Supported) {
                ggufBridge.isLoaded
            } else {
                prefillSession != null && decodeStepSession != null &&
                    acousticSession != null && codecStepSession != null &&
                    textHeadSession != null && audioEmbQ != null && textEmb != null
            }
            if (!readyAfterLoad) {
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
                if (isGgufQ4Supported && ggufBridge.isLoaded && !isBackgroundPrefetch) {
                    val streamedClausePcm = runGgufQ4ClauseStreaming(
                        clauseText = normalizedClause,
                        voiceId = voiceId,
                        speed = speedFactor,
                        pitch = pitchFactor,
                        trailingPauseMs = basePauseMs,
                        warmVoiceFilter = warmVoiceFilter,
                        shouldContinue = { coroutineContext.isActive },
                        onChunkReady = onClauseReady
                    )
                    if (streamedClausePcm.isNotEmpty()) {
                        generatedChunks.add(streamedClausePcm)
                        totalSamples += streamedClausePcm.size
                    }
                } else {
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
        } finally {
            if (prevPriority != Int.MIN_VALUE) {
                try {
                    android.os.Process.setThreadPriority(prevPriority)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun runTurboClauseInference(
        clauseText: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        trailingPauseMs: Int,
        warmVoiceFilter: Boolean,
        shouldContinue: () -> Boolean
    ): ShortArray {
        if (isGgufQ4Supported && ggufBridge.isLoaded) {
            return runGgufQ4ClauseInference(
                clauseText = clauseText,
                voiceId = voiceId,
                speed = speed,
                pitch = pitch,
                trailingPauseMs = trailingPauseMs,
                warmVoiceFilter = warmVoiceFilter
            )
        }

        val env = ortEnv ?: return ShortArray(0)
        val sPre = prefillSession ?: return ShortArray(0)
        val sDec = decodeStepSession ?: return ShortArray(0)
        val sAc = acousticSession ?: return ShortArray(0)
        val sCodec = codecStepSession ?: return ShortArray(0)
        val sTextHead = textHeadSession ?: return ShortArray(0)
        val sAudioHeads = audioHeadSessions
        if (sAudioHeads.any { it == null }) return ShortArray(0)

        if (bpeTokenizer == null || voiceMap.isEmpty()) {
            loadBundledAssets()
        }
        val tokenizer = bpeTokenizer ?: return ShortArray(0)
        val tEmb = textEmb ?: return ShortArray(0)
        val aQ = audioEmbQ ?: return ShortArray(0)
        val aScale = audioEmbScale ?: return ShortArray(0)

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
        val promptEmbeds = buildPromptEmbeddingsQuantized(phoneIds, voice, anchor, tEmb, aQ, aScale)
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
                    val fullClauseWavParts = ArrayList<FloatArray>(4)

                    for (t in 0 until maxNewFrames) {
                        if (!shouldContinue()) return ShortArray(0)

                        val isEos = sampleAcousticFrameFastSimd(
                            env = env,
                            sAc = sAc,
                            sTextHead = sTextHead,
                            sAudioHeads = sAudioHeads,
                            acRes = acRes,
                            h = h,
                            tEmb = tEmb,
                            aQ = aQ,
                            aScale = aScale,
                            repHistory = repHistory,
                            rng = rng,
                            outCodes = frameCodes
                        )

                        System.arraycopy(frameCodes, 0, pendingWindowFrames, pendingCount * N_VQ, N_VQ)
                        pendingCount++

                        val isLastAllowedStep = isEos || (t == maxNewFrames - 1)

                        if (!isEos && t < maxNewFrames - 1) {
                            buildGeneratedSlotEmbeddingQuantized(frameCodes, anchor, tEmb, aQ, aScale, stepEmbedBuf)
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

    private fun buildPromptEmbeddingsQuantized(
        phoneIds: IntArray,
        voice: TurboVoicePreset,
        anchor: FloatArray,
        tEmb: FloatArray,
        aQ: Array<ByteArray>,
        aScale: FloatArray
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
                    val chQ = aQ[ch]
                    val sc = aScale[ch * AUDIO_VOCAB_SIZE + code]
                    val codeOff = code * HIDDEN_SIZE
                    for (d in 0 until HIDDEN_SIZE) {
                        out[dstOff + d] += chQ[codeOff + d] * sc
                    }
                }
            }
        }
        return out
    }

    private fun buildGeneratedSlotEmbeddingQuantized(
        codes: IntArray,
        anchor: FloatArray,
        tEmb: FloatArray,
        aQ: Array<ByteArray>,
        aScale: FloatArray,
        outEmbed: FloatArray
    ) {
        val sgsOff = TOKEN_SGS * HIDDEN_SIZE
        for (d in 0 until HIDDEN_SIZE) {
            outEmbed[d] = tEmb[sgsOff + d] + anchor[d]
        }
        for (ch in 0 until N_VQ) {
            val code = codes[ch]
            if (code in 0 until AUDIO_VOCAB_SIZE) {
                val chQ = aQ[ch]
                val sc = aScale[ch * AUDIO_VOCAB_SIZE + code]
                val codeOff = code * HIDDEN_SIZE
                for (d in 0 until HIDDEN_SIZE) {
                    outEmbed[d] += chQ[codeOff + d] * sc
                }
            }
        }
    }

    private fun dequantizeAudioRow(
        chQ: ByteArray,
        scale: Float,
        code: Int,
        dst: FloatArray
    ) {
        val off = code * HIDDEN_SIZE
        for (d in 0 until HIDDEN_SIZE) {
            dst[d] = chQ[off + d] * scale
        }
    }

    /**
     * Sinh 16 mã RVQ bằng C++ ARM64 NEON SIMD Pre-Packed INT8 Head Sessions:
     * - Không quét 50.3 MB dữ liệu trên JVM.
     * - Từ kênh 1..15, truyền thẳng con trỏ `OnnxTensor` `[1, 1, 768]` trong C++ vào `sAudioHeads[ch]` (Zero-Copy!).
     */
    private fun sampleAcousticFrameFastSimd(
        env: OrtEnvironment,
        sAc: OrtSession,
        sTextHead: OrtSession,
        sAudioHeads: Array<OrtSession?>,
        acRes: AcousticFrameResources,
        h: FloatArray,
        tEmb: FloatArray,
        aQ: Array<ByteArray>,
        aScale: FloatArray,
        repHistory: Array<SlidingChannelWindow>,
        rng: Random,
        outCodes: IntArray
    ): Boolean {
        val tok0 = acRes.tok0
        val slot0 = acRes.slot0
        val slot1 = acRes.slot1
        val stepInBuf = acRes.stepInBuf
        val logitsBuf = acRes.logitsBuf
        val headFeed = acRes.headFeed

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
                fb0.get(slot1, 0, HIDDEN_SIZE)
                pk0 = res0[1] as OnnxTensor
                pv0 = res0[2] as OnnxTensor
            }

            // 1. Kiểm tra EOS bằng C++ SIMD INT8 ArgMax (`head_text.onnx`)
            val isEos = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(slot0),
                longArrayOf(1L, HIDDEN_SIZE.toLong())
            ).use { s0Tensor ->
                headFeed.clear()
                headFeed["vec"] = s0Tensor
                sTextHead.run(headFeed).use { tOut ->
                    val bestId = (tOut[0] as OnnxTensor).longBuffer.get(0)
                    bestId == TOKEN_EOS_SPEECH.toLong()
                }
            }

            // 2. Lấy mẫu kênh 0 bằng C++ SIMD INT8 Pre-packed (`head_ch_0.onnx`)
            val c0 = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(slot1),
                longArrayOf(1L, HIDDEN_SIZE.toLong())
            ).use { s1Tensor ->
                headFeed.clear()
                headFeed["vec"] = s1Tensor
                sAudioHeads[0]!!.run(headFeed).use { hOut ->
                    val fb = (hOut[0] as OnnxTensor).floatBuffer
                    fb.position(0)
                    fb.get(logitsBuf, 0, AUDIO_VOCAB_SIZE)
                    sampleFromLogits1024(logitsBuf, repHistory[0], rng)
                }
            }
            repHistory[0].add(c0)
            outCodes[0] = c0

            // 3. Lấy mẫu kênh 1..15 nối thẳng Zero-Copy Tensor C++ `[1, 1, 768]` vào `head_ch_{1..15}.onnx`
            val feedStep = acRes.acFeedStep
            for (ch in 1 until N_VQ) {
                val prevCode = outCodes[ch - 1]
                dequantizeAudioRow(
                    chQ = aQ[ch - 1],
                    scale = aScale[(ch - 1) * AUDIO_VOCAB_SIZE + prevCode],
                    code = prevCode,
                    dst = stepInBuf
                )

                val ck: Int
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
                    val hidden3dTensor = nextAcRes[0] as OnnxTensor

                    headFeed.clear()
                    headFeed["vec"] = hidden3dTensor
                    ck = sAudioHeads[ch]!!.run(headFeed).use { hOut ->
                        val fb = (hOut[0] as OnnxTensor).floatBuffer
                        fb.position(0)
                        fb.get(logitsBuf, 0, AUDIO_VOCAB_SIZE)
                        sampleFromLogits1024(logitsBuf, repHistory[ch], rng)
                    }

                    pk0 = nextAcRes[1] as OnnxTensor
                    pv0 = nextAcRes[2] as OnnxTensor
                    activeAcRes?.close()
                    activeAcRes = nextAcRes
                }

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

    /**
     * Chọn mẫu Top-K (25) + Top-P (0.95) + Sliding Repetition Penalty (1.2) trực tiếp trên 1.024 logits đã tính từ C++ (~4 µs).
     */
    private fun sampleFromLogits1024(
        rawLogits: FloatArray,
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
            var logit = rawLogits[code]
            if (hasHistory && history.isSeen(code)) {
                logit = if (logit < 0f) logit * REPETITION_PENALTY else logit / REPETITION_PENALTY
            }
            val scaled = logit * invTemp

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

    private fun computeMaxExpectedFrames(phonemes: String): Int {
        val hasEmotionTag = phonemes.contains("<|emotion_")
        val stripped = phonemes.replace(SPECIAL_TAG_REGEX, "").trim()
        var cap = minOf(MAX_NEW_FRAMES_HARD, 32 + ceil(2.2 * stripped.length).toInt())
        if (!hasEmotionTag) {
            val syllableCount = max(1, IPA_VOWEL_SYLLABLE_REGEX.findAll(stripped).count())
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

    private fun runGgufQ4ClauseInference(
        clauseText: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        trailingPauseMs: Int,
        warmVoiceFilter: Boolean
    ): ShortArray {
        if (voiceMap.isEmpty()) {
            loadBundledAssets()
        }
        var phonemes = g2p.textToPhonemes(clauseText).trim()
        if (phonemes.isEmpty()) return ShortArray(0)
        if (phonemes.endsWith(",") || phonemes.endsWith(";") || phonemes.endsWith(":")) {
            phonemes = phonemes.dropLast(1) + "."
        }

        val resolvedId = VieNeuConstants.resolveVoiceId(voiceId)
        val voice = voiceMap[resolvedId]
            ?: voiceMap[VieNeuConstants.DEFAULT_TURBO_VOICE]
            ?: voiceMap.values.firstOrNull()
            ?: return ShortArray(0)

        val rawWav = ggufBridge.synthesizeMonoFloat(
            phonemes = phonemes,
            speakerEmbCsv = voice.speakerEmbCsv,
            refCodesCsv = voice.refCodesCsv,
            temperature = SAMPLE_TEMPERATURE,
            topK = SAMPLE_TOP_K,
            topP = SAMPLE_TOP_P,
            repetitionPenalty = REPETITION_PENALTY
        )
        if (rawWav.isEmpty()) return ShortArray(0)

        val tempoAdjusted = applySpeedAndPitch48k(rawWav, speed, pitch)
        return postProcessWaveform48k(
            wav = tempoAdjusted,
            trailingPauseMs = trailingPauseMs,
            warmVoiceFilter = warmVoiceFilter
        )
    }

    /**
     * Chế độ **True Streaming** cho VieNeu GGUF Q4_K:
     * Đẩy từng gói âm thanh ~320ms (48kHz) ra [onChunkReady] ngay khi C++ `ggml` vừa giải mã xong
     * để người dùng nghe được tiếng đầu tiên chỉ sau ~0.3–0.4 giây thay vì chờ hết cả mệnh đề.
     */
    private fun runGgufQ4ClauseStreaming(
        clauseText: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        trailingPauseMs: Int,
        warmVoiceFilter: Boolean,
        shouldContinue: () -> Boolean,
        onChunkReady: (ShortArray) -> Unit
    ): ShortArray {
        if (voiceMap.isEmpty()) {
            loadBundledAssets()
        }
        var phonemes = g2p.textToPhonemes(clauseText).trim()
        if (phonemes.isEmpty()) return ShortArray(0)
        if (phonemes.endsWith(",") || phonemes.endsWith(";") || phonemes.endsWith(":")) {
            phonemes = phonemes.dropLast(1) + "."
        }

        val resolvedId = VieNeuConstants.resolveVoiceId(voiceId)
        val voice = voiceMap[resolvedId]
            ?: voiceMap[VieNeuConstants.DEFAULT_TURBO_VOICE]
            ?: voiceMap.values.firstOrNull()
            ?: return ShortArray(0)

        val sr = VieNeuConstants.TURBO_SAMPLE_RATE
        val isDefaultSpeedPitch = abs(speed - 1.0f) < 0.02f && abs(pitch - 1.0f) < 0.02f
        val minChunkSamples = if (isDefaultSpeedPitch) 15_360 else 28_800 // ~320ms or ~600ms

        val emittedPcmChunks = ArrayList<ShortArray>()
        var totalSamples = 0
        var chunkIdx = 0

        ggufBridge.synthesizeStreaming(
            phonemes = phonemes,
            speakerEmbCsv = voice.speakerEmbCsv,
            refCodesCsv = voice.refCodesCsv,
            temperature = SAMPLE_TEMPERATURE,
            topK = SAMPLE_TOP_K,
            topP = SAMPLE_TOP_P,
            repetitionPenalty = REPETITION_PENALTY,
            minChunkSamples = minChunkSamples,
            onChunk = { rawChunk ->
                if (!shouldContinue()) return@synthesizeStreaming false
                if (rawChunk.isEmpty()) return@synthesizeStreaming true

                val adjusted = if (isDefaultSpeedPitch) {
                    rawChunk
                } else {
                    applySpeedAndPitch48k(rawChunk, speed, pitch)
                }
                if (adjusted.isEmpty()) return@synthesizeStreaming true

                val fadeIn = if (chunkIdx == 0) (0.012f * sr).toInt().coerceAtMost(adjusted.size / 2) else 0
                val leadIn = if (chunkIdx == 0) (0.010f * sr).toInt() else 0
                val pcmChunk = WarmAudioDspProcessor.processPcm(
                    wav = adjusted,
                    startIdx = 0,
                    voiceLength = adjusted.size,
                    fadeInSamples = fadeIn,
                    fadeOutSamples = 0,
                    leadInSamples = leadIn,
                    totalLength = leadIn + adjusted.size,
                    warmEnabled = warmVoiceFilter,
                    sampleRate = sr
                )
                if (pcmChunk.isNotEmpty()) {
                    onChunkReady(pcmChunk)
                    emittedPcmChunks.add(pcmChunk)
                    totalSamples += pcmChunk.size
                    chunkIdx++
                }
                shouldContinue()
            }
        )

        if (emittedPcmChunks.isEmpty()) return ShortArray(0)

        val pauseSamples = ((trailingPauseMs / 1000f) * sr).toInt().coerceAtLeast(0)
        if (pauseSamples > 0 && shouldContinue()) {
            val silence = ShortArray(pauseSamples)
            onChunkReady(silence)
            emittedPcmChunks.add(silence)
            totalSamples += pauseSamples
        }

        if (emittedPcmChunks.size == 1) return emittedPcmChunks[0]
        val merged = ShortArray(totalSamples)
        var offset = 0
        for (c in emittedPcmChunks) {
            System.arraycopy(c, 0, merged, offset, c.size)
            offset += c.size
        }
        return merged
    }

    private fun cleanupLegacyOnnxFilesAsync(dir: File) {
        Thread {
            try {
                for (spec in MODEL_SPECS) {
                    val f = File(dir, spec.fileName)
                    if (f.exists()) f.delete()
                }
                File(dir, HEADS_INT8_EXT_DATA_FILE).delete()
                File(dir, HEADS_JVM_CACHE_FILE).delete()
                File(dir, "head_text.onnx").delete()
                for (ch in 0 until N_VQ) {
                    File(dir, "head_ch_$ch.onnx").delete()
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    @Synchronized
    fun unloadSessions() {
        ggufBridge.close()
        try {
            prefillSession?.close()
            decodeStepSession?.close()
            acousticSession?.close()
            codecStepSession?.close()
            textHeadSession?.close()
            for (i in audioHeadSessions.indices) {
                audioHeadSessions[i]?.close()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi giải phóng phiên ONNX VieNeu v3 Turbo: ${e.message}")
        } finally {
            prefillSession = null
            decodeStepSession = null
            acousticSession = null
            codecStepSession = null
            textHeadSession = null
            for (i in audioHeadSessions.indices) {
                audioHeadSessions[i] = null
            }
            textEmb = null
            audioEmbQ = null
            audioEmbScale = null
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
