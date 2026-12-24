package com.novelr.reader

import com.novelr.reader.model.PlaybackStatus
import com.novelr.reader.model.ReaderUiState
import com.novelr.reader.model.ReadingTheme
import com.novelr.reader.model.TtsEngineType
import com.novelr.reader.model.TtsSettings
import com.novelr.reader.model.VieNeuModelStatus
import com.novelr.reader.service.WarmAudioDspProcessor
import com.novelr.reader.service.vieneu.VieNeuConstants
import com.novelr.reader.service.vieneu.VieNeuEngine
import com.novelr.reader.util.TxtFileLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VieNeuIntegrationTest {

    @Test
    fun `VieNeuConstants should define all 25 v3 Turbo preset voices and 48kHz HD sample rate`() {
        assertEquals(24000, VieNeuConstants.SAMPLE_RATE)
        assertEquals(48000, VieNeuConstants.TURBO_SAMPLE_RATE)
        assertEquals(3840, VieNeuConstants.CODEC_SAMPLES_PER_FRAME)
        assertEquals(25, VieNeuConstants.PRESET_VOICES.size)

        val ngocHuyen = VieNeuConstants.PRESET_VOICES.find { it.id == "ngoc_huyen" }
        assertNotNull(ngocHuyen)
        assertEquals("Ngọc Huyền", ngocHuyen?.name)

        val haiDang = VieNeuConstants.PRESET_VOICES.find { it.id == "hai_dang" }
        assertNotNull(haiDang)
        assertEquals("Hải Đăng", haiDang?.name)

        val ducTri = VieNeuConstants.PRESET_VOICES.find { it.id == "duc_tri" }
        assertNotNull(ducTri)
        assertEquals("Đức Trí", ducTri?.name)

        // Tương thích ngược các ID giọng Nano cũ
        assertEquals("ngoc_huyen", VieNeuConstants.resolveVoiceId("ai_han"))
        assertEquals("mai_anh", VieNeuConstants.resolveVoiceId("linh_dan"))
        assertEquals("hai_dang", VieNeuConstants.resolveVoiceId("quoc_bao"))

        assertEquals(7, VieNeuEngine.MODEL_SPECS.size)
        assertTrue(VieNeuEngine.TOTAL_EXPECTED_BYTES > 190_000_000L)
        assertTrue(VieNeuEngine.MODEL_SPECS.all { it.url.startsWith("https://huggingface.co/") })
    }

    @Test
    fun `WarmAudioDspProcessor should process 48kHz HD PCM without distortion`() {
        val sr = 48000
        val wav = FloatArray(4800) { idx ->
            (0.35 * kotlin.math.sin(2.0 * Math.PI * 440.0 * idx / sr)).toFloat()
        }
        val pcm = WarmAudioDspProcessor.processPcm(
            wav = wav,
            startIdx = 0,
            voiceLength = wav.size,
            fadeInSamples = 480,
            fadeOutSamples = 960,
            leadInSamples = 240,
            totalLength = 240 + wav.size + 480,
            warmEnabled = true,
            sampleRate = sr
        )
        assertEquals(240 + wav.size + 480, pcm.size)
        assertTrue(pcm.any { it.toInt() != 0 })
    }

    @Test
    fun `TtsSettings should support pause customization, background playback and reset to default`() {
        val defaultSettings = TtsSettings()
        assertEquals(TtsEngineType.NATIVE_SYSTEM, defaultSettings.engineType)
        assertEquals("ngoc_huyen", defaultSettings.selectedVieNeuVoice)
        assertEquals(550, defaultSettings.sentencePauseMs)
        assertEquals(240, defaultSettings.clausePauseMs)
        assertTrue(defaultSettings.backgroundPlayback)
        assertTrue(defaultSettings.isDefaultVoiceConfig)

        val customizedSettings = defaultSettings.copy(
            engineType = TtsEngineType.VIENEU_ON_DEVICE,
            selectedVieNeuVoice = "hai_dang",
            lookaheadBufferSize = 4,
            speechRate = 1.4f,
            pitch = 1.15f,
            sentencePauseMs = 800
        )
        assertFalse(customizedSettings.isDefaultVoiceConfig)

        val resetSettings = customizedSettings.resetVoiceToDefault()
        assertEquals(TtsEngineType.VIENEU_ON_DEVICE, resetSettings.engineType)
        assertEquals("ngoc_huyen", resetSettings.selectedVieNeuVoice)
        assertEquals(1.0f, resetSettings.speechRate, 0.001f)
        assertEquals(1.0f, resetSettings.pitch, 0.001f)
        assertEquals(550, resetSettings.sentencePauseMs)
        assertEquals(TtsSettings.DEFAULT_LOOKAHEAD, resetSettings.lookaheadBufferSize)
        assertTrue(resetSettings.isDefaultVoiceConfig)
    }

    @Test
    fun `TxtFileLoader should decode UTF-8 and UTF-8 BOM Vietnamese text`() {
        val sample = "Xin chào Việt Nam! Đọc truyện tiếng Việt."
        val utf8Bytes = sample.toByteArray(Charsets.UTF_8)
        assertEquals(sample, TxtFileLoader.decodeVietnameseBytes(utf8Bytes))

        val bomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + utf8Bytes
        assertEquals(sample, TxtFileLoader.decodeVietnameseBytes(bomBytes))
    }

    @Test
    fun `ReaderUiState should accurately track prebuffered sentence indices, theme and model status`() {
        val state = ReaderUiState(
            currentIndex = 3,
            bookTitle = "TruyenKiemHiep.txt",
            readingTheme = ReadingTheme.SEPIA,
            playbackStatus = PlaybackStatus.PLAYING,
            prebufferedIndices = setOf(2, 3, 4, 5)
        )
        assertEquals(VieNeuModelStatus.NOT_DOWNLOADED, state.vieneuModelStatus)
        assertEquals(ReadingTheme.SEPIA, state.readingTheme)
        assertEquals("TruyenKiemHiep.txt", state.bookTitle)
        assertTrue(state.prebufferedIndices.contains(4))
        assertTrue(state.prebufferedIndices.contains(5))
        assertEquals(4, state.prebufferedIndices.size)
    }

    @Test
    fun `BookPartSplitter should split oversized text into continuation parts with zero content loss`() {
        val paragraph = "Ngày xửa ngày xưa, tại một vùng đất yên bình có chàng thư sinh chăm chỉ đọc sách mỗi tối. " +
            "Gió thu thổi nhẹ qua khung cửa sổ, mang theo hương hoa sữa thoang thoảng khắp gian phòng.\n\n"
        // ~400 paragraphs => ~72,000 chars => exceeds 25,000 limit and must spawn 3+ parts
        val hugeText = buildString {
            repeat(400) { idx ->
                append("Đoạn ").append(idx + 1).append(". ").append(paragraph)
            }
        }
        val parts = com.novelr.reader.util.BookPartSplitter.splitIntoParts(hugeText)
        assertTrue("Expected at least 3 parts, got ${parts.size}", parts.size >= 3)
        parts.forEach { part ->
            assertTrue("Each part must be <= MAX_CHARS_PER_PART", part.length <= com.novelr.reader.util.BookPartSplitter.MAX_CHARS_PER_PART)
            assertTrue(part.isNotBlank())
        }
        val originalWords = hugeText.trim().split(Regex("\\s+"))
        val reconstructedWords = parts.joinToString(" ").trim().split(Regex("\\s+"))
        assertEquals("Zero words should be lost across auto-generated parts", originalWords, reconstructedWords)
    }

    @Test
    fun `BookPartSplitter appendToParts should spawn continuation part when exceeding single record limit`() {
        val chunkA = buildString {
            repeat(120) { append("Câu đầu tiên số $it trong phần một của cuốn truyện dài. ") }
        }
        val chunkB = buildString {
            repeat(120) { append("Nội dung dán nối tiếp số $it vượt quá giới hạn bản ghi. ") }
        }
        val limit = 5_000
        val initialParts = com.novelr.reader.util.BookPartSplitter.splitIntoParts(chunkA, maxCharsPerPart = limit)
        val afterAppend = com.novelr.reader.util.BookPartSplitter.appendToParts(initialParts, chunkB, maxCharsPerPart = limit)

        assertTrue("Appending oversized text must spawn continuation parts", afterAppend.size > initialParts.size)
        afterAppend.forEach { part ->
            assertTrue(part.length <= limit)
        }
        val expectedWords = ("$chunkA $chunkB").trim().split(Regex("\\s+"))
        val actualWords = afterAppend.joinToString(" ").trim().split(Regex("\\s+"))
        assertEquals("Zero words should be lost after appendToParts", expectedWords, actualWords)
    }
}
