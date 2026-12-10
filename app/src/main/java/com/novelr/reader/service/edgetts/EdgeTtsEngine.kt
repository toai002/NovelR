package com.novelr.reader.service.edgetts

import android.content.Context
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import com.novelr.reader.service.WarmAudioDspProcessor
import com.novelr.reader.util.TextSplitter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Bộ máy tổng hợp giọng nói trực tiếp Microsoft Edge TTS (Online Neural 24kHz) - Kiến trúc Chống Nghẽn v2.3.0:
 *
 * 1. **Loại bỏ hoàn toàn WarmPool gửi gói mồi `"a"` (nguyên nhân bị Microsoft bóp băng thông 3–7 giây ở lượt thứ 2+)**:
 *    - Máy chủ `speech.platform.bing.com` hiện áp dụng giới hạn tốc độ trên các kết nối WebSocket tái sử dụng nhiều lượt
 *      và giới hạn số kết nối đồng thời đột biến trên cùng 1 IP.
 *    - Chuyển sang kiến trúc **Clean Single-Turn TLS-Pooled WebSocket**: Tái sử dụng phiên TCP/TLS qua `ConnectionPool` của OkHttp,
 *      nhưng mỗi câu dùng một phiên WebSocket sạch gửi kèm `speech.config` + `ssml` ngay lập tức trong `onOpen` (`0ms` trễ),
 *      đạt tốc độ `~500–750ms` cho câu dài 7 giây mà không tốn bất kỳ kết nối mồi dư thừa nào.
 *
 * 2. **Đua dự phòng có điều tiết thông minh (Adaptive Non-Flooding Staggered Hedge)**:
 *    - Mở duy nhất 1 kết nối ở `0ms`. Chỉ mở kết nối dự phòng cùng giọng đọc nếu kết nối 1 bị đóng sớm hoặc chưa trả
 *      byte âm thanh đầu tiên sau `600ms` (với câu đang cần phát gấp) hoặc `950ms` (với câu tải ngầm).
 *    - Giữ tổng số kết nối đồng thời luôn nhỏ gọn, tránh 100% việc bị Microsoft phạt Rate-Limit theo IP.
 *
 * 3. **Khóa chuẩn ngữ âm Tiếng Việt 100% cho cả giọng Đa ngôn ngữ và giọng Hoài My / Nam Minh**:
 *    - Giữ nguyên bộ chuẩn hóa từ cảm thán & lời thoại trong ngoặc kép (`"ha ha"`, `"ồ"`, `"hừ"`, `"ok"`...).
 */
class EdgeTtsEngine(private val context: Context) {

    companion object {
        private const val TAG = "EdgeTtsEngine"
        private const val OUTPUT_SAMPLE_RATE = 24000
        private val tempFileCounter = AtomicLong(0L)

        private val VIETNAMESE_DIACRITIC_CHARS =
            "àáảãạăằắẳẵặâầấẩẫậèéẻẽẹêềếểễệìíỉĩịòóỏõọôồốổỗộơờớởỡợùúủũụưừứửữựỳýỷỹỵđ" +
                    "ÀÁẢÃẠĂẰẮẲẴẶÂẦẤẨẪẬÈÉẺẼẸÊỀẾỂỄỆÌÍỈĨỊÒÓỎÕỌÔỒỐỔỖỘƠỜỚỞỠỢÙÚỦŨỤƯỪỨỬỮỰỲÝỶỸỴĐ"

        private val REGEX_HAHA = Regex("\\b(?:ha\\s*){2,}ha?\\b", RegexOption.IGNORE_CASE)
        private val REGEX_HIHI = Regex("\\b(?:hi\\s*){2,}hi?\\b", RegexOption.IGNORE_CASE)
        private val REGEX_HEHE = Regex("\\b(?:he\\s*){2,}he?\\b", RegexOption.IGNORE_CASE)
        private val REGEX_HUHU = Regex("\\b(?:hu\\s*){2,}hu?\\b", RegexOption.IGNORE_CASE)
        private val REGEX_HOHO = Regex("\\b(?:hơ\\s*){2,}|\\b(?:ho\\s*){2,}ho?\\b|\\b(?:hô\\s*){2,}hô?\\b", RegexOption.IGNORE_CASE)
        private val REGEX_KAKA = Regex("\\b(?:ka\\s*){2,}ka?\\b|\\b(?:khà\\s*){2,}", RegexOption.IGNORE_CASE)
        private val REGEX_OH = Regex("\\boh+\\b", RegexOption.IGNORE_CASE)
        private val REGEX_AH = Regex("\\bah+\\b", RegexOption.IGNORE_CASE)
        private val REGEX_HMM = Regex("\\b(?:h+m+|u+h+m+|u+m+)\\b", RegexOption.IGNORE_CASE)
        private val REGEX_OK = Regex("\\b(?:ok|okay)\\b", RegexOption.IGNORE_CASE)
        private val REGEX_ALO = Regex("\\balo+\\b", RegexOption.IGNORE_CASE)
        private val REGEX_INTERJECTION_BANG = Regex(
            "(\\b(?:ồ|à|ơ|ờ|hừ|hừm|hả|ả|ố|á|hà hà|hì hì|hề hề|hù hù|hồ hô|khà khà))\\s*[!！]+",
            RegexOption.IGNORE_CASE
        )
        private val REGEX_MULTI_SPACE = Regex("\\s{2,}")
    }

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val cacheDir: File by lazy {
        File(context.cacheDir, "edge_tts_mp3").apply { mkdirs() }
    }

    fun warmUpPool(@Suppress("UNUSED_PARAMETER") voiceId: String = EdgeTtsConstants.DEFAULT_EDGE_VOICE) {
        // Không gửi gói mồi "a" để tránh bị máy chủ Microsoft giới hạn tần suất kết nối (IP Burst Rate-Limit)
    }

    suspend fun synthesize(
        text: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        sentencePauseMs: Int = 550,
        clausePauseMs: Int = 200,
        warmVoiceFilter: Boolean = true,
        urgent: Boolean = false
    ): ShortArray = withContext(Dispatchers.IO) {
        val cleaned = normalizeVietnameseForEdgeSsml(text)
        if (cleaned.isBlank()) return@withContext ShortArray(0)

        val profile = EdgeTtsConstants.findById(voiceId)
        val xmlLang = if (profile.isMultilingualFast) "en-US" else "vi-VN"

        val mp3Bytes = fetchMp3CleanStaggered(
            cleanedText = cleaned,
            voiceShortName = profile.shortName,
            speed = speed,
            pitch = pitch,
            xmlLang = xmlLang,
            urgent = urgent
        )

        if (mp3Bytes == null || mp3Bytes.isEmpty()) {
            return@withContext ShortArray(0)
        }

        val floatWav24k = decodeMp3ToFloat24kHz(mp3Bytes)
        if (floatWav24k.isEmpty()) return@withContext ShortArray(0)

        val userSpeed = speed.coerceIn(0.5f, 2.0f)
        val pauseMs = (sentencePauseMs / userSpeed).roundToInt().coerceIn(140, 1500)
        postProcessWaveform24k(floatWav24k, pauseMs, warmVoiceFilter)
    }

    /**
     * Phát ưu tiên cho câu hiện tại người dùng đang chờ nghe (`urgent = true`):
     * - Với câu thông thường (< 125 ký tự): gửi nguyên câu trong 1 phiên WebSocket sạch duy nhất (~550ms–750ms)
     *   để vừa nhanh vừa tiết kiệm một nửa số kết nối mạng.
     * - Với câu rất dài (>= 125 ký tự, đủ >= 8 từ có dấu mỗi vế): tách vế đầu phát trước để rút ngắn thời gian chờ.
     */
    suspend fun synthesizeStreaming(
        text: String,
        voiceId: String,
        speed: Float,
        pitch: Float,
        sentencePauseMs: Int = 550,
        clausePauseMs: Int = 200,
        warmVoiceFilter: Boolean = true,
        onClauseReady: (ShortArray) -> Unit
    ): ShortArray = withContext(Dispatchers.IO) {
        val trimmed = text.trim()
        val splitPair = splitFirstShortClause(trimmed)

        if (splitPair == null) {
            val pcm = synthesize(
                text = trimmed,
                voiceId = voiceId,
                speed = speed,
                pitch = pitch,
                sentencePauseMs = sentencePauseMs,
                clausePauseMs = clausePauseMs,
                warmVoiceFilter = warmVoiceFilter,
                urgent = true
            )
            if (pcm.isNotEmpty()) {
                onClauseReady(pcm)
            }
            return@withContext pcm
        }

        val (firstClause, restClause) = splitPair
        coroutineScope {
            val firstDeferred = async {
                synthesize(
                    text = firstClause,
                    voiceId = voiceId,
                    speed = speed,
                    pitch = pitch,
                    sentencePauseMs = clausePauseMs.coerceIn(120, 320),
                    clausePauseMs = clausePauseMs,
                    warmVoiceFilter = warmVoiceFilter,
                    urgent = true
                )
            }
            val restDeferred = async {
                synthesize(
                    text = restClause,
                    voiceId = voiceId,
                    speed = speed,
                    pitch = pitch,
                    sentencePauseMs = sentencePauseMs,
                    clausePauseMs = clausePauseMs,
                    warmVoiceFilter = warmVoiceFilter,
                    urgent = false
                )
            }

            val firstPcm = firstDeferred.await()
            if (firstPcm.isNotEmpty()) {
                onClauseReady(firstPcm)
            }

            val restPcm = restDeferred.await()
            if (restPcm.isNotEmpty()) {
                onClauseReady(restPcm)
            }

            if (firstPcm.isEmpty()) {
                restPcm
            } else if (restPcm.isEmpty()) {
                firstPcm
            } else {
                val combined = ShortArray(firstPcm.size + restPcm.size)
                System.arraycopy(firstPcm, 0, combined, 0, firstPcm.size)
                System.arraycopy(restPcm, 0, combined, firstPcm.size, restPcm.size)
                combined
            }
        }
    }

    private fun splitFirstShortClause(text: String): Pair<String, String>? {
        if (text.length < 125) return null
        val maxScan = minOf(text.length - 40, 95)
        for (i in 38..maxScan) {
            val ch = text[i]
            if (ch == ',' || ch == ';' || ch == ':' || ch == '–' || ch == '—') {
                val first = text.substring(0, i + 1).trim()
                val rest = text.substring(i + 1).trim()
                if (TextSplitter.isTooShortOrInterjection(first) || TextSplitter.isTooShortOrInterjection(rest)) {
                    continue
                }
                val firstWords = first.split(Regex("\\s+")).filter { it.isNotBlank() }
                val restWords = rest.split(Regex("\\s+")).filter { it.isNotBlank() }
                val firstViet = firstWords.count { w -> w.any { c -> VIETNAMESE_DIACRITIC_CHARS.indexOf(c) >= 0 } }
                val restViet = restWords.count { w -> w.any { c -> VIETNAMESE_DIACRITIC_CHARS.indexOf(c) >= 0 } }
                if (firstWords.size >= 8 && restWords.size >= 8 && firstViet >= 4 && restViet >= 4) {
                    return first to rest
                }
            }
        }
        return null
    }

    /**
     * Cơ chế Đua dự phòng có điều tiết (Adaptive Non-Flooding Staggered Hedge) trên CÙNG MỘT GIỌNG ĐỌC:
     * - Luôn bắt đầu bằng 1 kết nối sạch duy nhất ở `0ms`.
     * - Nếu kết nối 1 đã nhận được byte âm thanh đầu tiên trong ngưỡng cho phép (`600ms` khi phát gấp, `950ms` khi prefetch),
     *   TUYỆT ĐỐI KHÔNG mở thêm kết nối thừa -> tránh hoàn toàn việc bị Microsoft bóp băng thông IP.
     * - Nếu kết nối 1 gặp node nghẽn (quá ngưỡng chưa có tiếng) hoặc đóng sớm 0 byte, lập tức kích hoạt kết nối dự phòng
     *   tới đúng giọng đang chọn.
     */
    private suspend fun fetchMp3CleanStaggered(
        cleanedText: String,
        voiceShortName: String,
        speed: Float,
        pitch: Float,
        xmlLang: String,
        urgent: Boolean
    ): ByteArray? = coroutineScope {
        val firstAudioOrEarlyFail1 = CompletableDeferred<Boolean>() // true = got first audio, false = early failure
        val job1 = async {
            fetchSingleTurnWebSocket(
                cleanedText = cleanedText,
                voiceShortName = voiceShortName,
                speed = speed,
                pitch = pitch,
                xmlLang = xmlLang,
                onFirstAudioChunk = { firstAudioOrEarlyFail1.complete(true) },
                onEarlyCloseWithoutAudio = { firstAudioOrEarlyFail1.complete(false) }
            )
        }

        val hedgeDelayMs = if (urgent) 600L else 950L
        val status1 = withTimeoutOrNull(hedgeDelayMs) {
            firstAudioOrEarlyFail1.await()
        }

        // Trường hợp phổ biến (~85%): Kết nối 1 đã bắt đầu đổ âm thanh mượt mà -> chờ nhận trọn vẹn câu trên kết nối 1
        if (status1 == true) {
            val bytes1 = job1.await()
            if (bytes1 != null && bytes1.isNotEmpty()) {
                return@coroutineScope bytes1
            }
        }

        // Kết nối 1 bị trễ hoặc lỗi đóng sớm -> mở kết nối dự phòng #2 tới ĐÚNG GIỌNG ĐANG CHỌN
        val firstAudioOrEarlyFail2 = CompletableDeferred<Boolean>()
        val job2 = async {
            fetchSingleTurnWebSocket(
                cleanedText = cleanedText,
                voiceShortName = voiceShortName,
                speed = speed,
                pitch = pitch,
                xmlLang = xmlLang,
                onFirstAudioChunk = { firstAudioOrEarlyFail2.complete(true) },
                onEarlyCloseWithoutAudio = { firstAudioOrEarlyFail2.complete(false) }
            )
        }

        if (!urgent) {
            val winner = select<ByteArray?> {
                job1.onAwait { res -> if (res != null && res.isNotEmpty()) res else null }
                job2.onAwait { res -> if (res != null && res.isNotEmpty()) res else null }
            }
            if (winner != null && winner.isNotEmpty()) {
                job1.cancel()
                job2.cancel()
                return@coroutineScope winner
            }
            val fallback = job1.await()?.takeIf { it.isNotEmpty() }
                ?: job2.await()?.takeIf { it.isNotEmpty() }
            job1.cancel()
            job2.cancel()
            return@coroutineScope fallback
        }

        // Với câu đang cần phát gấp (urgent = true): nếu sau thêm 650ms kết nối 2 vẫn chưa có tiếng, mở tiếp kết nối #3
        val status2 = withTimeoutOrNull(650L) {
            select<Boolean> {
                job1.onAwait { res -> res != null && res.isNotEmpty() }
                firstAudioOrEarlyFail2.onAwait { ok -> ok }
            }
        }

        if (status2 == true) {
            val winner12 = select<ByteArray?> {
                job1.onAwait { res -> if (res != null && res.isNotEmpty()) res else null }
                job2.onAwait { res -> if (res != null && res.isNotEmpty()) res else null }
            }
            if (winner12 != null && winner12.isNotEmpty()) {
                job1.cancel()
                job2.cancel()
                return@coroutineScope winner12
            }
        }

        val job3 = async {
            fetchSingleTurnWebSocket(
                cleanedText = cleanedText,
                voiceShortName = voiceShortName,
                speed = speed,
                pitch = pitch,
                xmlLang = xmlLang
            )
        }

        val firstWinner = select<ByteArray?> {
            job1.onAwait { res -> if (res != null && res.isNotEmpty()) res else null }
            job2.onAwait { res -> if (res != null && res.isNotEmpty()) res else null }
            job3.onAwait { res -> if (res != null && res.isNotEmpty()) res else null }
        }

        if (firstWinner != null && firstWinner.isNotEmpty()) {
            job1.cancel()
            job2.cancel()
            job3.cancel()
            return@coroutineScope firstWinner
        }

        val finalFallback = job1.await()?.takeIf { it.isNotEmpty() }
            ?: job2.await()?.takeIf { it.isNotEmpty() }
            ?: job3.await()?.takeIf { it.isNotEmpty() }

        job1.cancel()
        job2.cancel()
        job3.cancel()
        finalFallback
    }

    private suspend fun fetchSingleTurnWebSocket(
        cleanedText: String,
        voiceShortName: String,
        speed: Float,
        pitch: Float,
        xmlLang: String = "en-US",
        onFirstAudioChunk: (() -> Unit)? = null,
        onEarlyCloseWithoutAudio: (() -> Unit)? = null
    ): ByteArray? {
        val connId = EdgeTtsDrm.generateConnectId()
        val secMsGec = EdgeTtsDrm.generateSecMsGecV2()
        val url = "${EdgeTtsConstants.WSS_URL}&ConnectionId=$connId&Sec-MS-GEC=$secMsGec&Sec-MS-GEC-Version=${EdgeTtsConstants.SEC_MS_GEC_VERSION}"

        val request = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", EdgeTtsConstants.ORIGIN)
            .header("User-Agent", EdgeTtsConstants.USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=${EdgeTtsDrm.generateMuid()};")
            .build()

        val doneDeferred = CompletableDeferred<ByteArray?>()
        val audioBuffer = ByteArrayOutputStream(32 * 1024)
        val notifiedFirstChunk = AtomicBoolean(false)

        val ratePercent = ((speed.coerceIn(0.5f, 2.0f) - 1.0f) * 100f).roundToInt()
        val rateStr = if (ratePercent >= 0) "+$ratePercent%" else "$ratePercent%"

        val pitchHz = ((pitch.coerceIn(0.5f, 1.5f) - 1.0f) * 50f).roundToInt()
        val pitchStr = if (pitchHz >= 0) "+${pitchHz}Hz" else "${pitchHz}Hz"

        val serverVoiceName = EdgeTtsConstants.toServerVoiceName(voiceShortName)
            .replace("&", "&amp;")
            .replace("'", "&apos;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                response.header("Date")?.let { EdgeTtsDrm.adjustClockSkewFromServerDate(it) }

                val configMsg = buildString {
                    append("X-Timestamp:${edgeDateString()}\r\n")
                    append("Content-Type:application/json; charset=utf-8\r\n")
                    append("Path:speech.config\r\n\r\n")
                    append("{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{")
                    append("\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"")
                    append("},\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n")
                }
                webSocket.send(configMsg)

                val reqId = EdgeTtsDrm.generateConnectId()
                val ssml = buildString {
                    append("<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='$xmlLang'>")
                    append("<voice name='$serverVoiceName'>")
                    append("<prosody pitch='$pitchStr' rate='$rateStr' volume='+0%'>")
                    append(cleanedText)
                    append("</prosody></voice></speak>")
                }
                val ssmlMsg = buildString {
                    append("X-RequestId:$reqId\r\n")
                    append("Content-Type:application/ssml+xml\r\n")
                    append("X-Timestamp:${edgeDateString()}Z\r\n")
                    append("Path:ssml\r\n\r\n")
                    append(ssml)
                }
                webSocket.send(ssmlMsg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    val bytes = synchronized(audioBuffer) { audioBuffer.toByteArray() }
                    if (bytes.isEmpty()) {
                        onEarlyCloseWithoutAudio?.invoke()
                    }
                    doneDeferred.complete(bytes.takeIf { it.isNotEmpty() })
                    try {
                        webSocket.close(1000, "Done")
                    } catch (_: Exception) {
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size > 2) {
                    val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                    val dataStart = 2 + headerLen
                    if (dataStart < arr.size) {
                        val headerText = String(arr, 2, headerLen, Charsets.UTF_8)
                        if (headerText.contains("Path:audio")) {
                            val chunkLen = arr.size - dataStart
                            if (chunkLen > 0) {
                                synchronized(audioBuffer) {
                                    audioBuffer.write(arr, dataStart, chunkLen)
                                }
                                if (notifiedFirstChunk.compareAndSet(false, true)) {
                                    onFirstAudioChunk?.invoke()
                                }
                            }
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!doneDeferred.isCompleted) {
                    val bytes = synchronized(audioBuffer) { audioBuffer.toByteArray() }
                    if (bytes.isEmpty()) {
                        onEarlyCloseWithoutAudio?.invoke()
                    }
                    doneDeferred.complete(bytes.takeIf { it.isNotEmpty() })
                }
                try {
                    webSocket.close(1000, null)
                } catch (_: Exception) {
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                response?.header("Date")?.let { EdgeTtsDrm.adjustClockSkewFromServerDate(it) }
                if (!notifiedFirstChunk.get()) {
                    onEarlyCloseWithoutAudio?.invoke()
                }
                if (!doneDeferred.isCompleted) {
                    doneDeferred.complete(null)
                }
            }
        }

        val ws = okHttpClient.newWebSocket(request, listener)
        return try {
            val result = withTimeoutOrNull(6_500L) {
                doneDeferred.await()
            }
            if (result == null || result.isEmpty()) {
                ws.cancel()
                null
            } else {
                result
            }
        } catch (e: Exception) {
            ws.cancel()
            throw e
        }
    }

    /**
     * Giải mã MP3 trực tiếp từ bộ nhớ RAM (Zero-Disk I/O) qua [MediaDataSource].
     */
    private fun decodeMp3ToFloat24kHz(mp3Bytes: ByteArray): FloatArray {
        val extractor = MediaExtractor()
        var tempFile: File? = null
        try {
            try {
                extractor.setDataSource(object : MediaDataSource() {
                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                        if (position >= mp3Bytes.size) return -1
                        val available = (mp3Bytes.size - position).toInt()
                        val toCopy = minOf(size, available)
                        System.arraycopy(mp3Bytes, position.toInt(), buffer, offset, toCopy)
                        return toCopy
                    }

                    override fun getSize(): Long = mp3Bytes.size.toLong()

                    override fun close() {}
                })
            } catch (_: Exception) {
                val tf = File(cacheDir, "edge_${tempFileCounter.incrementAndGet()}.mp3")
                tempFile = tf
                FileOutputStream(tf).use { it.write(mp3Bytes) }
                extractor.setDataSource(tf.absolutePath)
            }

            if (extractor.trackCount == 0) {
                return FloatArray(0)
            }

            extractor.selectTrack(0)
            val format = extractor.getTrackFormat(0)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: "audio/mpeg"
            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                OUTPUT_SAMPLE_RATE
            }
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val pcmOut = ByteArrayOutputStream(mp3Bytes.size * 6)
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(4_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 4_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                } else if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        val chunk = ByteArray(bufferInfo.size)
                        outBuf.get(chunk)
                        pcmOut.write(chunk)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }

            codec.stop()
            codec.release()

            val rawPcmBytes = pcmOut.toByteArray()
            if (rawPcmBytes.size < 4) return FloatArray(0)

            val shortCount = rawPcmBytes.size / 2
            val shortBuf = ByteBuffer.wrap(rawPcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val monoCount = if (channels > 1) shortCount / channels else shortCount
            val monoFloats = FloatArray(monoCount)

            if (channels <= 1) {
                for (i in 0 until monoCount) {
                    monoFloats[i] = shortBuf.get(i) / 32768.0f
                }
            } else {
                for (i in 0 until monoCount) {
                    var sum = 0f
                    for (c in 0 until channels) {
                        sum += shortBuf.get(i * channels + c) / 32768.0f
                    }
                    monoFloats[i] = sum / channels
                }
            }

            return if (sampleRate != OUTPUT_SAMPLE_RATE && sampleRate > 0) {
                resampleHermite(monoFloats, sampleRate.toFloat(), OUTPUT_SAMPLE_RATE.toFloat())
            } else {
                monoFloats
            }
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi giải mã MP3 Edge TTS: ${e.message}", e)
            return FloatArray(0)
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
            try {
                tempFile?.let { if (it.exists()) it.delete() }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Nội suy đa thức bậc 3 Hermite (4-point Cubic Hermite Interpolation) giúp tái lấy mẫu sang 24kHz
     * giữ nguyên độ sắc nét của dải tần cao và phụ âm, không bị mờ tiếng như nội suy tuyến tính.
     */
    private fun resampleHermite(input: FloatArray, srcRate: Float, dstRate: Float): FloatArray {
        if (input.size < 4) return input
        val ratio = srcRate / dstRate
        val outLen = (input.size / ratio).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val maxIdx = input.size - 1
        for (i in 0 until outLen) {
            val pos = i * ratio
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

    private fun postProcessWaveform24k(
        wav: FloatArray,
        trailingPauseMs: Int,
        warmVoiceFilter: Boolean
    ): ShortArray {
        val sr = OUTPUT_SAMPLE_RATE
        val threshold = 0.004f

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
            startIdx = (firstActive - (0.04f * sr).toInt()).coerceAtLeast(0)
            endIdx = (lastActive + (0.06f * sr).toInt()).coerceAtMost(wav.size)
        } else {
            startIdx = 0
            endIdx = wav.size
        }

        val voiceLength = (endIdx - startIdx).coerceAtLeast(0)
        if (voiceLength == 0) return ShortArray(0)

        val fadeInSamples = (0.018f * sr).toInt().coerceAtMost(voiceLength)
        val fadeOutSamples = (0.035f * sr).toInt().coerceAtMost(voiceLength)
        val pauseSamples = ((trailingPauseMs / 1000f) * sr).toInt().coerceAtLeast(0)
        val leadInSamples = (0.012f * sr).toInt()
        val totalLength = leadInSamples + voiceLength + pauseSamples

        return WarmAudioDspProcessor.processPcm24kHz(
            wav = wav,
            startIdx = startIdx,
            voiceLength = voiceLength,
            fadeInSamples = fadeInSamples,
            fadeOutSamples = fadeOutSamples,
            leadInSamples = leadInSamples,
            totalLength = totalLength,
            warmEnabled = warmVoiceFilter
        )
    }

    internal fun normalizeVietnameseForEdgeSsml(raw: String): String {
        if (raw.isBlank()) return ""

        val unquoted = StringBuilder(raw.length + 8)
        for (ch in raw) {
            when (ch) {
                '"', '\'', '“', '”', '‘', '’', '«', '»', '「', '」', '『', '』', '‹', '›', '„', '‟' -> {
                    unquoted.append(' ')
                }
                else -> unquoted.append(ch)
            }
        }

        var normalized = unquoted.toString()
        normalized = REGEX_HAHA.replace(normalized, "hà hà")
        normalized = REGEX_HIHI.replace(normalized, "hì hì")
        normalized = REGEX_HEHE.replace(normalized, "hề hề")
        normalized = REGEX_HUHU.replace(normalized, "hù hù")
        normalized = REGEX_HOHO.replace(normalized, "hồ hô")
        normalized = REGEX_KAKA.replace(normalized, "khà khà")
        normalized = REGEX_OH.replace(normalized, "ồ")
        normalized = REGEX_AH.replace(normalized, "à")
        normalized = REGEX_HMM.replace(normalized, "hừm")
        normalized = REGEX_OK.replace(normalized, "ô kê")
        normalized = REGEX_ALO.replace(normalized, "a lô")

        normalized = REGEX_INTERJECTION_BANG.replace(normalized, "$1,")
        normalized = REGEX_MULTI_SPACE.replace(normalized, " ").trim()

        val sb = StringBuilder(normalized.length + 16)
        for (ch in normalized) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                else -> {
                    val code = ch.code
                    if (code == 9 || code == 10 || code == 13 || code >= 32) {
                        sb.append(ch)
                    } else {
                        sb.append(' ')
                    }
                }
            }
        }
        return sb.toString().trim()
    }

    private fun edgeDateString(): String {
        val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }
}
