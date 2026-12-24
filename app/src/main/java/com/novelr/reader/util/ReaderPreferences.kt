package com.novelr.reader.util

import android.content.Context
import com.novelr.reader.model.ReadingTheme
import com.novelr.reader.model.TtsEngineType
import com.novelr.reader.model.TtsSettings
import com.novelr.reader.service.edgetts.EdgeTtsConstants
import com.novelr.reader.service.googletts.GoogleTtsConstants
import com.novelr.reader.service.vieneu.VieNeuConstants
import java.io.File

object ReaderPreferences {
    private const val PREF_NAME = "novelr_reader_prefs"

    private const val KEY_ENGINE_TYPE = "engine_type"
    private const val KEY_VIENEU_VOICE = "vieneu_voice"
    private const val KEY_PIPER_VOICE = "piper_voice"
    private const val KEY_EDGE_VOICE = "edge_voice"
    private const val KEY_GOOGLE_VOICE = "google_voice"
    private const val KEY_EDGE_FAST_MIGRATED = "edge_fast_v225_migrated"
    private const val KEY_GOOGLE_V240_MIGRATED = "google_clear_v240_migrated"
    private const val KEY_SYSTEM_VOICE = "system_voice"
    private const val KEY_SPEECH_RATE = "speech_rate"
    private const val KEY_PITCH = "pitch"
    private const val KEY_SENTENCE_PAUSE = "sentence_pause_ms"
    private const val KEY_CLAUSE_PAUSE = "clause_pause_ms"
    private const val KEY_LOOKAHEAD = "lookahead_buffer_v2"
    private const val KEY_WARM_FILTER = "warm_voice_filter"
    private const val KEY_BG_PLAYBACK = "background_playback"
    private const val KEY_HEADSET_AUTO_PLAY = "headset_auto_play_pause"
    private const val KEY_ENGINE_PKG = "engine_package"
    private const val KEY_FONT_SIZE = "font_size_sp"
    private const val KEY_READING_THEME = "reading_theme"
    private const val KEY_LAST_BOOK_TITLE = "last_book_title"
    private const val KEY_LAST_TEXT = "last_raw_text"
    private const val KEY_LAST_INDEX = "last_sentence_index"
    private const val KEY_LAST_PART_COUNT = "last_part_count"
    private const val KEY_LAST_PART_INDEX = "last_part_index"
    private const val LAST_SESSION_TEXT_FILE = "last_session_full_text.txt"
    private const val BOOK_PARTS_DIR = "book_parts"

    data class SavedBookSession(
        val title: String,
        val parts: List<String>,
        val currentPartIndex: Int,
        val currentSentenceIndex: Int
    )

    fun loadSettings(context: Context): TtsSettings {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val migratedGoogleV240 = prefs.getBoolean(KEY_GOOGLE_V240_MIGRATED, false)
        val engineTypeName = if (!migratedGoogleV240) {
            prefs.edit()
                .putString(KEY_ENGINE_TYPE, TtsEngineType.GOOGLE_ONLINE.name)
                .putBoolean(KEY_GOOGLE_V240_MIGRATED, true)
                .apply()
            TtsEngineType.GOOGLE_ONLINE.name
        } else {
            prefs.getString(KEY_ENGINE_TYPE, TtsEngineType.GOOGLE_ONLINE.name)
        }
        val engineType = try {
            TtsEngineType.valueOf(engineTypeName ?: TtsEngineType.GOOGLE_ONLINE.name)
        } catch (_: Exception) {
            TtsEngineType.GOOGLE_ONLINE
        }

        val migratedFastEdge = prefs.getBoolean(KEY_EDGE_FAST_MIGRATED, false)
        val rawEdgeVoice = if (!migratedFastEdge) {
            prefs.edit()
                .putString(KEY_EDGE_VOICE, TtsSettings.DEFAULT_EDGE_VOICE)
                .putBoolean(KEY_EDGE_FAST_MIGRATED, true)
                .apply()
            TtsSettings.DEFAULT_EDGE_VOICE
        } else {
            prefs.getString(KEY_EDGE_VOICE, TtsSettings.DEFAULT_EDGE_VOICE)
                ?: TtsSettings.DEFAULT_EDGE_VOICE
        }
        val rawGoogleVoice = prefs.getString(KEY_GOOGLE_VOICE, TtsSettings.DEFAULT_GOOGLE_VOICE)
            ?: TtsSettings.DEFAULT_GOOGLE_VOICE

        val rawVieNeuVoice = prefs.getString(KEY_VIENEU_VOICE, TtsSettings.DEFAULT_VIENEU_VOICE)
            ?: TtsSettings.DEFAULT_VIENEU_VOICE

        return TtsSettings(
            speechRate = prefs.getFloat(KEY_SPEECH_RATE, TtsSettings.DEFAULT_SPEECH_RATE).coerceIn(0.5f, 2.0f),
            pitch = prefs.getFloat(KEY_PITCH, TtsSettings.DEFAULT_PITCH).coerceIn(0.5f, 1.5f),
            enginePackage = prefs.getString(KEY_ENGINE_PKG, null),
            selectedSystemVoice = prefs.getString(KEY_SYSTEM_VOICE, null),
            engineType = engineType,
            selectedVieNeuVoice = VieNeuConstants.findById(rawVieNeuVoice).id,
            selectedPiperVoice = prefs.getString(KEY_PIPER_VOICE, TtsSettings.DEFAULT_PIPER_VOICE)
                ?: TtsSettings.DEFAULT_PIPER_VOICE,
            selectedEdgeVoice = EdgeTtsConstants.findById(rawEdgeVoice).id,
            selectedGoogleVoice = GoogleTtsConstants.findById(rawGoogleVoice).id,
            lookaheadBufferSize = prefs.getInt(KEY_LOOKAHEAD, TtsSettings.DEFAULT_LOOKAHEAD).coerceIn(2, 12),
            sentencePauseMs = prefs.getInt(KEY_SENTENCE_PAUSE, TtsSettings.DEFAULT_SENTENCE_PAUSE_MS).coerceIn(200, 1200),
            clausePauseMs = prefs.getInt(KEY_CLAUSE_PAUSE, TtsSettings.DEFAULT_CLAUSE_PAUSE_MS).coerceIn(120, 600),
            warmVoiceFilter = prefs.getBoolean(KEY_WARM_FILTER, TtsSettings.DEFAULT_WARM_VOICE_FILTER),
            backgroundPlayback = prefs.getBoolean(KEY_BG_PLAYBACK, true),
            headsetAutoPlayPause = prefs.getBoolean(KEY_HEADSET_AUTO_PLAY, true)
        )
    }

    fun saveSettings(context: Context, settings: TtsSettings) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_ENGINE_TYPE, settings.engineType.name)
            .putString(KEY_VIENEU_VOICE, settings.selectedVieNeuVoice)
            .putString(KEY_PIPER_VOICE, settings.selectedPiperVoice)
            .putString(KEY_EDGE_VOICE, settings.selectedEdgeVoice)
            .putString(KEY_GOOGLE_VOICE, settings.selectedGoogleVoice)
            .putString(KEY_SYSTEM_VOICE, settings.selectedSystemVoice)
            .putFloat(KEY_SPEECH_RATE, settings.speechRate)
            .putFloat(KEY_PITCH, settings.pitch)
            .putInt(KEY_SENTENCE_PAUSE, settings.sentencePauseMs)
            .putInt(KEY_CLAUSE_PAUSE, settings.clausePauseMs)
            .putInt(KEY_LOOKAHEAD, settings.lookaheadBufferSize)
            .putBoolean(KEY_WARM_FILTER, settings.warmVoiceFilter)
            .putBoolean(KEY_BG_PLAYBACK, settings.backgroundPlayback)
            .putBoolean(KEY_HEADSET_AUTO_PLAY, settings.headsetAutoPlayPause)
            .putString(KEY_ENGINE_PKG, settings.enginePackage)
            .apply()
    }

    fun loadFontSize(context: Context): Float {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return prefs.getFloat(KEY_FONT_SIZE, 19f).coerceIn(14f, 32f)
    }

    fun saveFontSize(context: Context, fontSizeSp: Float) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_FONT_SIZE, fontSizeSp)
            .apply()
    }

    fun loadReadingTheme(context: Context): ReadingTheme {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val name = prefs.getString(KEY_READING_THEME, ReadingTheme.SEPIA.name)
        return try {
            ReadingTheme.valueOf(name ?: ReadingTheme.SEPIA.name)
        } catch (_: Exception) {
            ReadingTheme.SEPIA
        }
    }

    fun saveReadingTheme(context: Context, theme: ReadingTheme) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_READING_THEME, theme.name)
            .apply()
    }

    fun saveReadingSession(context: Context, title: String, rawText: String, currentIndex: Int) {
        saveReadingSessionParts(
            context = context,
            title = title,
            parts = BookPartSplitter.splitIntoParts(rawText),
            currentPartIndex = 0,
            currentSentenceIndex = currentIndex
        )
    }

    fun saveReadingSessionParts(
        context: Context,
        title: String,
        parts: List<String>,
        currentPartIndex: Int,
        currentSentenceIndex: Int
    ) {
        try {
            val dir = File(context.filesDir, BOOK_PARTS_DIR)
            if (!dir.exists()) dir.mkdirs()
            // Ghi từng phần thành file riêng biệt (part_0.txt, part_1.txt...) để không bị giới hạn dung lượng
            parts.forEachIndexed { idx, partText ->
                File(dir, "part_$idx.txt").writeText(partText, Charsets.UTF_8)
            }
            // Dọn các file phần thừa nếu sách mới ít phần hơn sách cũ
            dir.listFiles()?.forEach { file ->
                val num = file.name.removePrefix("part_").removeSuffix(".txt").toIntOrNull()
                if (num != null && num >= parts.size) {
                    file.delete()
                }
            }
            // Xóa file cũ đơn lẻ để tránh tốn bộ nhớ kép
            val legacyFile = File(context.filesDir, LAST_SESSION_TEXT_FILE)
            if (legacyFile.exists()) legacyFile.delete()
        } catch (_: Exception) {
        }
        val safePartIdx = currentPartIndex.coerceIn(0, (parts.size - 1).coerceAtLeast(0))
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_BOOK_TITLE, title)
            .remove(KEY_LAST_TEXT)
            .putInt(KEY_LAST_PART_COUNT, parts.size)
            .putInt(KEY_LAST_PART_INDEX, safePartIdx)
            .putInt(KEY_LAST_INDEX, currentSentenceIndex.coerceAtLeast(0))
            .apply()
    }

    fun saveCurrentPosition(context: Context, currentPartIndex: Int, currentSentenceIndex: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_LAST_PART_INDEX, currentPartIndex.coerceAtLeast(0))
            .putInt(KEY_LAST_INDEX, currentSentenceIndex.coerceAtLeast(0))
            .apply()
    }

    fun saveCurrentIndex(context: Context, currentIndex: Int) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_LAST_INDEX, currentIndex.coerceAtLeast(0))
            .apply()
    }

    fun loadLastSessionParts(context: Context): SavedBookSession? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val title = prefs.getString(KEY_LAST_BOOK_TITLE, "") ?: ""
        val sentenceIdx = prefs.getInt(KEY_LAST_INDEX, 0).coerceAtLeast(0)
        val partCount = prefs.getInt(KEY_LAST_PART_COUNT, 0)
        val partIdx = prefs.getInt(KEY_LAST_PART_INDEX, 0).coerceAtLeast(0)

        if (partCount > 0) {
            val dir = File(context.filesDir, BOOK_PARTS_DIR)
            val loadedParts = ArrayList<String>(partCount)
            for (i in 0 until partCount) {
                val f = File(dir, "part_$i.txt")
                if (f.exists()) {
                    try {
                        val content = f.readText(Charsets.UTF_8)
                        if (content.isNotBlank()) loadedParts.add(content)
                    } catch (_: Exception) {
                    }
                }
            }
            if (loadedParts.isNotEmpty()) {
                return SavedBookSession(
                    title = title,
                    parts = loadedParts,
                    currentPartIndex = partIdx.coerceIn(0, loadedParts.lastIndex),
                    currentSentenceIndex = sentenceIdx
                )
            }
        }

        // Tương thích ngược từ phiên bản cũ lưu 1 file đơn `last_session_full_text.txt`
        val legacy = loadLastSession(context) ?: return null
        val migratedParts = BookPartSplitter.splitIntoParts(legacy.second)
        if (migratedParts.isEmpty()) return null
        return SavedBookSession(
            title = legacy.first,
            parts = migratedParts,
            currentPartIndex = 0,
            currentSentenceIndex = legacy.third
        )
    }

    fun loadLastSession(context: Context): Triple<String, String, Int>? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val sessionFile = File(context.filesDir, LAST_SESSION_TEXT_FILE)
        val fileText = try {
            if (sessionFile.exists()) sessionFile.readText(Charsets.UTF_8) else null
        } catch (_: Exception) {
            null
        }
        val text = fileText?.takeIf { it.isNotBlank() }
            ?: prefs.getString(KEY_LAST_TEXT, null)
            ?: return null
        if (text.isBlank()) return null
        val title = prefs.getString(KEY_LAST_BOOK_TITLE, "") ?: ""
        val idx = prefs.getInt(KEY_LAST_INDEX, 0).coerceAtLeast(0)
        return Triple(title, text, idx)
    }
}
