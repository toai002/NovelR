package com.novelr.reader.ui.viewmodel

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.novelr.reader.model.PlaybackStatus
import com.novelr.reader.model.ReaderUiState
import com.novelr.reader.model.ReadingTheme
import com.novelr.reader.model.TtsEngineType
import com.novelr.reader.service.TtsAudioService
import com.novelr.reader.service.TtsManager
import com.novelr.reader.util.BookPartSplitter
import com.novelr.reader.util.ReaderPreferences
import com.novelr.reader.util.TextSplitter
import com.novelr.reader.util.TxtFileLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ReaderViewModel : ViewModel() {

    companion object {
        val DEFAULT_WELCOME_TEXT = """
            Buổi sáng hôm ấy, mặt trời vừa ló rạng qua ngọn đồi phía xa, chiếu những tia nắng vàng óng ả xuống thung lũng. Một cơn gió nhẹ thổi qua rặng thông già, làm xào xạc những cành lá biếc.
            Thành phố thức giấc trong tiếng chim ca ríu rít và làn sương sớm còn vương vấn trên từng phiến cỏ. Cậu thanh niên khẽ mỉm cười, gấp lại cuốn tiểu thuyết dang dở và bắt đầu một ngày mới đầy hy vọng.
            Bạn có thể chạm trực tiếp vào bất kỳ câu nào trên trang sách này để đọc ngay từ câu đó, hoặc nhấn biểu tượng Thư mục trên thanh công cụ để mở file truyện .TXT từ điện thoại.
        """.trimIndent()
    }

    private val _uiState = MutableStateFlow(ReaderUiState())
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

    private var ttsManager: TtsManager? = null
    private var appContext: Context? = null
    private val observerJobs = mutableListOf<Job>()

    private data class PendingSharedAction(
        val text: String,
        val append: Boolean,
        val title: String
    )

    private var pendingSharedAction: PendingSharedAction? = null

    fun attachService(service: TtsAudioService) {
        val manager = service.ttsManager
        if (this.ttsManager === manager && observerJobs.isNotEmpty()) return
        this.ttsManager = manager
        this.appContext = service.applicationContext

        val savedFont = ReaderPreferences.loadFontSize(service.applicationContext)
        val savedTheme = ReaderPreferences.loadReadingTheme(service.applicationContext)
        _uiState.update { it.copy(fontSizeSp = savedFont, readingTheme = savedTheme) }

        observerJobs.forEach { it.cancel() }
        observerJobs.clear()

        // Nhóm 1: Trạng thái phát & danh sách câu
        observerJobs += combine(
            manager.playbackStatus,
            manager.currentIndex,
            manager.sentences,
            manager.settings,
            manager.availableEngines
        ) { status, index, sentences, settings, engines ->
            appContext?.let {
                ReaderPreferences.saveCurrentPosition(it, manager.currentPartIndex.value, index)
            }
            _uiState.update { current ->
                current.copy(
                    playbackStatus = status,
                    currentIndex = index,
                    sentences = sentences,
                    settings = settings,
                    availableEngines = engines
                )
            }
        }.launchIn(viewModelScope)

        // Nhóm 2: Trạng thái khởi tạo, thông báo lỗi, danh sách giọng hệ thống, đoạn văn & tiêu đề sách
        observerJobs += combine(
            manager.isInitialized,
            manager.errorMessage,
            manager.bookTitle,
            manager.availableSystemVoices,
            manager.paragraphs
        ) { initialized, error, title, systemVoices, paragraphs ->
            _uiState.update { current ->
                current.copy(
                    isTtsInitialized = initialized,
                    errorMessage = error,
                    bookTitle = if (title.isNotBlank()) title else current.bookTitle,
                    availableSystemVoices = systemVoices,
                    paragraphs = paragraphs
                )
            }
        }.launchIn(viewModelScope)

        // Nhóm 3: Trạng thái VieNeu AI On-Device & Pre-buffering
        observerJobs += combine(
            manager.vieneuEngine.modelStatus,
            manager.vieneuEngine.downloadProgress,
            manager.vieneuPreBufferQueue.prebufferedIndices,
            manager.vieneuPreBufferQueue.isSynthesizing
        ) { status, progress, buffered, synthesizing ->
            _uiState.update { current ->
                current.copy(
                    vieneuModelStatus = status,
                    vieneuDownloadProgress = progress,
                    prebufferedIndices = buffered,
                    isSynthesizing = synthesizing
                )
            }
        }.launchIn(viewModelScope)

        // Nhóm 4: Trạng thái Piper VITS Multi-Voice Offline (73 Giọng Rõ Chữ)
        observerJobs += combine(
            manager.piperEngine.modelStatus,
            manager.piperEngine.downloadProgress
        ) { piperStatus, piperProgress ->
            _uiState.update { current ->
                current.copy(
                    piperModelStatus = piperStatus,
                    piperDownloadProgress = piperProgress
                )
            }
        }.launchIn(viewModelScope)

        // Nhóm 5: Danh sách các Phần nối tiếp (Auto-Split Parts) & chỉ số phần đang đọc
        observerJobs += combine(
            manager.bookParts,
            manager.currentPartIndex
        ) { parts, partIdx ->
            _uiState.update { current ->
                val partChanged = current.currentPartIndex != partIdx || current.parts != parts
                val syncedRaw = if (partChanged && parts.isNotEmpty()) {
                    parts.getOrElse(partIdx) { current.rawText }
                } else {
                    current.rawText
                }
                current.copy(
                    parts = parts,
                    currentPartIndex = partIdx,
                    rawText = syncedRaw
                )
            }
        }.launchIn(viewModelScope)

        // Xử lý văn bản được chia sẻ từ ứng dụng khác (Share / Process Text) hoặc khôi phục bài đọc gần nhất
        val pending = pendingSharedAction
        if (pending != null) {
            pendingSharedAction = null
            handlePendingSharedOnAttach(service.applicationContext, manager, pending)
        } else if (manager.sentences.value.isEmpty()) {
            restoreOrInitDefaultBook(service.applicationContext, manager)
        }
    }

    private fun handlePendingSharedOnAttach(
        context: Context,
        manager: TtsManager,
        pending: PendingSharedAction
    ) {
        viewModelScope.launch {
            if (!pending.append) {
                loadTextContent(
                    raw = pending.text,
                    title = pending.title,
                    autoPlay = true
                )
                return@launch
            }

            // Nếu chọn Chia sẻ nối tiếp khi app vừa khởi động lạnh: khôi phục toàn bộ các phần cũ trước rồi nối tiếp vào cuối
            if (manager.sentences.value.isEmpty()) {
                val saved = ReaderPreferences.loadLastSessionParts(context)
                val isValidSaved = saved != null &&
                        saved.parts.isNotEmpty() &&
                        !(saved.parts.size == 1 && saved.parts[0].trim() == DEFAULT_WELCOME_TEXT.trim())
                if (isValidSaved && saved != null) {
                    val baseTitle = saved.title.ifBlank { "NovelR Reader" }
                    val partIdx = saved.currentPartIndex.coerceIn(0, saved.parts.lastIndex)
                    val activeRaw = saved.parts[partIdx]
                    val baseParsed = withContext(Dispatchers.Default) {
                        TextSplitter.parseBookContent(activeRaw)
                    }
                    if (baseParsed.sentences.isNotEmpty()) {
                        _uiState.update {
                            it.copy(
                                rawText = activeRaw,
                                parts = saved.parts,
                                currentPartIndex = partIdx,
                                bookTitle = baseTitle
                            )
                        }
                        manager.setBookParts(
                            parts = saved.parts,
                            activePartIndex = partIdx,
                            activeParagraphs = baseParsed.paragraphs,
                            activeSentences = baseParsed.sentences,
                            startIndex = saved.currentSentenceIndex.coerceIn(0, baseParsed.sentences.size - 1),
                            title = baseTitle
                        )
                    }
                }
            }
            appendTextContent(
                appendedRaw = pending.text,
                autoPlayIfFinished = true
            )
        }
    }

    private fun restoreOrInitDefaultBook(context: Context, manager: TtsManager) {
        viewModelScope.launch {
            val saved = ReaderPreferences.loadLastSessionParts(context)
            val title = saved?.title?.ifBlank { "NovelR Reader" } ?: "Hướng dẫn đọc nhanh (@Reader)"
            val parts = saved?.parts?.takeIf { it.isNotEmpty() } ?: listOf(DEFAULT_WELCOME_TEXT)
            val partIdx = (saved?.currentPartIndex ?: 0).coerceIn(0, parts.lastIndex)
            val activeRaw = parts[partIdx]
            val startIdx = saved?.currentSentenceIndex ?: 0

            _uiState.update {
                it.copy(
                    rawText = activeRaw,
                    parts = parts,
                    currentPartIndex = partIdx,
                    bookTitle = title
                )
            }
            val parsed = withContext(Dispatchers.Default) {
                TextSplitter.parseBookContent(activeRaw)
            }
            if (parsed.sentences.isNotEmpty() && manager.sentences.value.isEmpty()) {
                manager.setBookParts(
                    parts = parts,
                    activePartIndex = partIdx,
                    activeParagraphs = parsed.paragraphs,
                    activeSentences = parsed.sentences,
                    startIndex = startIdx.coerceIn(0, parsed.sentences.size - 1),
                    title = title
                )
            }
        }
    }

    fun onTextChanged(newText: String) {
        _uiState.update {
            it.copy(
                rawText = newText,
                bookTitle = if (newText.isBlank()) "" else it.bookTitle
            )
        }
    }

    /**
     * Nạp trực tiếp văn bản mới (từ Clipboard, Chia sẻ hoặc file .TXT).
     * Nếu văn bản vượt ngưỡng ký tự cho phép của 1 bản ghi (25.000 ký tự), hệ thống tự động
     * phát sinh thêm các Phần tiếp theo (Phần 1, Phần 2, Phần 3...) để không bị mất bất kỳ nội dung nào.
     */
    fun loadTextContent(
        raw: String,
        title: String = "Văn bản đã dán",
        autoPlay: Boolean = false,
        onReady: () -> Unit = {}
    ) {
        if (raw.isBlank()) return
        _uiState.update { it.copy(bookTitle = title, errorMessage = null) }

        viewModelScope.launch {
            val (parts, firstParsed) = withContext(Dispatchers.Default) {
                val splitParts = BookPartSplitter.splitIntoParts(raw)
                val firstPartText = splitParts.firstOrNull().orEmpty()
                splitParts to TextSplitter.parseBookContent(firstPartText)
            }
            if (parts.isNotEmpty() && firstParsed.sentences.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        rawText = parts[0],
                        parts = parts,
                        currentPartIndex = 0,
                        bookTitle = title,
                        errorMessage = null
                    )
                }
                appContext?.let {
                    ReaderPreferences.saveReadingSessionParts(
                        context = it,
                        title = title,
                        parts = parts,
                        currentPartIndex = 0,
                        currentSentenceIndex = 0
                    )
                }
                ttsManager?.setBookParts(
                    parts = parts,
                    activePartIndex = 0,
                    activeParagraphs = firstParsed.paragraphs,
                    activeSentences = firstParsed.sentences,
                    startIndex = 0,
                    title = title
                )
                if (autoPlay) {
                    ttsManager?.play()
                }
                onReady()
            }
        }
    }

    /**
     * Dán nối tiếp văn bản mới vào cuối bài đang đọc mà không làm đứt quãng câu đang phát.
     * Nếu vượt quá số lượng chữ cho phép của bản ghi hiện tại (25.000 ký tự), tự động phát sinh
     * thêm Phần tiếp theo để giữ trọn 100% nội dung.
     */
    fun appendTextContent(
        appendedRaw: String,
        autoPlayIfFinished: Boolean = true,
        onAppended: (Int) -> Unit = {}
    ) {
        val cleanAppend = appendedRaw.trim()
        if (cleanAppend.isBlank()) return

        val stateSnapshot = _uiState.value
        val existingParts = stateSnapshot.parts.ifEmpty {
            BookPartSplitter.splitIntoParts(stateSnapshot.rawText)
        }
        val isCurrentlyWelcomeOrEmpty = existingParts.isEmpty() ||
                (existingParts.size == 1 && existingParts[0].trim() == DEFAULT_WELCOME_TEXT.trim())

        if (isCurrentlyWelcomeOrEmpty) {
            loadTextContent(
                raw = cleanAppend,
                title = "Văn bản đã dán",
                autoPlay = autoPlayIfFinished,
                onReady = {
                    onAppended(_uiState.value.sentences.size)
                }
            )
            return
        }

        val currentTitle = stateSnapshot.bookTitle.ifBlank { "Văn bản đang đọc" }
        val activePartIdx = stateSnapshot.currentPartIndex.coerceIn(0, existingParts.lastIndex)

        viewModelScope.launch {
            val newParts = withContext(Dispatchers.Default) {
                BookPartSplitter.appendToParts(existingParts, cleanAppend)
            }
            if (newParts.isEmpty()) return@launch

            val activePartNewText = newParts.getOrElse(activePartIdx) { existingParts[activePartIdx] }
            val activePartGrew = activePartNewText != existingParts[activePartIdx]
            val spawnedNewParts = newParts.size > existingParts.size

            ttsManager?.updateBookParts(newParts)
            _uiState.update {
                it.copy(
                    parts = newParts,
                    rawText = activePartNewText,
                    bookTitle = currentTitle,
                    errorMessage = null
                )
            }

            var addedSentences = 0
            if (activePartGrew) {
                val parsedActive = withContext(Dispatchers.Default) {
                    TextSplitter.parseBookContent(activePartNewText)
                }
                if (parsedActive.sentences.isNotEmpty()) {
                    addedSentences = ttsManager?.appendBookContent(
                        newParagraphs = parsedActive.paragraphs,
                        newSentences = parsedActive.sentences,
                        title = currentTitle,
                        autoPlayIfFinished = autoPlayIfFinished
                    ) ?: 0
                }
            } else if (spawnedNewParts &&
                activePartIdx == existingParts.lastIndex &&
                ttsManager?.playbackStatus?.value == PlaybackStatus.COMPLETED &&
                autoPlayIfFinished
            ) {
                // Phần cuối đã đọc xong và vừa phát sinh Phần tiếp theo -> tự động chuyển sang Phần mới đọc luôn
                ttsManager?.selectPart(existingParts.size, autoPlay = true)
            }

            val savedPartIdx = ttsManager?.currentPartIndex?.value ?: activePartIdx
            val savedSentenceIdx = ttsManager?.currentIndex?.value ?: _uiState.value.currentIndex
            appContext?.let {
                ReaderPreferences.saveReadingSessionParts(
                    context = it,
                    title = currentTitle,
                    parts = newParts,
                    currentPartIndex = savedPartIdx,
                    currentSentenceIndex = savedSentenceIdx
                )
            }
            onAppended(addedSentences)
        }
    }

    /**
     * Nhận văn bản được chọn & chia sẻ từ ứng dụng khác trên điện thoại (Menu Chia sẻ / Chọn văn bản).
     */
    fun handleExternalSharedText(
        sharedText: String,
        append: Boolean
    ) {
        val cleaned = sharedText.trim()
        if (cleaned.isBlank()) return

        val title = if (append) {
            _uiState.value.bookTitle.ifBlank { "Văn bản chia sẻ" }
        } else {
            "Văn bản được chia sẻ"
        }

        if (ttsManager == null) {
            pendingSharedAction = PendingSharedAction(
                text = cleaned,
                append = append,
                title = title
            )
            if (!append) {
                _uiState.update { it.copy(rawText = cleaned, bookTitle = title, errorMessage = null) }
            }
            return
        }

        if (append) {
            appendTextContent(
                appendedRaw = cleaned,
                autoPlayIfFinished = true
            )
        } else {
            loadTextContent(
                raw = cleaned,
                title = title,
                autoPlay = true
            )
        }
    }

    /**
     * Nạp nội dung từ file .txt trong bộ nhớ điện thoại (hỗ trợ UTF-8, UTF-16, Windows-1258).
     */
    fun loadTxtFile(
        context: Context,
        uri: Uri,
        autoStartReading: Boolean = false,
        onReady: () -> Unit = {}
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                TxtFileLoader.loadFromUri(context, uri)
            }
            result.onSuccess { doc ->
                loadTextContent(
                    raw = doc.content,
                    title = doc.fileName,
                    autoPlay = autoStartReading,
                    onReady = onReady
                )
            }.onFailure { err ->
                _uiState.update {
                    it.copy(errorMessage = "Không thể đọc file .txt: ${err.message}")
                }
            }
        }
    }

    fun startReading(onReady: () -> Unit = {}) {
        val state = _uiState.value
        val raw = state.rawText
        if (raw.isBlank()) return
        val title = state.bookTitle.ifBlank { "Văn bản đang đọc" }

        if (state.parts.size <= 1) {
            loadTextContent(raw = raw, title = title, autoPlay = true, onReady = onReady)
            return
        }

        // Nếu đang chỉnh sửa một phần trong sách nhiều phần, tách phần vừa sửa (nếu vượt 25.000 ký tự)
        // và ghép lại đúng vị trí mà không làm mất các phần còn lại.
        val editIdx = state.currentPartIndex.coerceIn(0, state.parts.lastIndex)
        viewModelScope.launch {
            val (updatedParts, parsedActive) = withContext(Dispatchers.Default) {
                val splitEdited = BookPartSplitter.splitIntoParts(raw)
                val merged = ArrayList<String>(state.parts.size + splitEdited.size)
                merged.addAll(state.parts.subList(0, editIdx))
                merged.addAll(splitEdited)
                if (editIdx + 1 < state.parts.size) {
                    merged.addAll(state.parts.subList(editIdx + 1, state.parts.size))
                }
                val activeText = merged.getOrElse(editIdx) { splitEdited.firstOrNull().orEmpty() }
                merged to TextSplitter.parseBookContent(activeText)
            }
            if (updatedParts.isNotEmpty() && parsedActive.sentences.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        parts = updatedParts,
                        currentPartIndex = editIdx,
                        rawText = updatedParts[editIdx],
                        bookTitle = title,
                        errorMessage = null
                    )
                }
                appContext?.let {
                    ReaderPreferences.saveReadingSessionParts(
                        context = it,
                        title = title,
                        parts = updatedParts,
                        currentPartIndex = editIdx,
                        currentSentenceIndex = 0
                    )
                }
                ttsManager?.setBookParts(
                    parts = updatedParts,
                    activePartIndex = editIdx,
                    activeParagraphs = parsedActive.paragraphs,
                    activeSentences = parsedActive.sentences,
                    startIndex = 0,
                    title = title
                )
                ttsManager?.play()
                onReady()
            }
        }
    }

    fun selectPart(partIndex: Int) {
        val shouldAutoPlay = _uiState.value.playbackStatus == PlaybackStatus.PLAYING
        ttsManager?.selectPart(partIndex, autoPlay = shouldAutoPlay)
    }

    fun togglePlayPause() {
        val currentStatus = _uiState.value.playbackStatus
        if (currentStatus == PlaybackStatus.PLAYING) {
            ttsManager?.pause()
        } else {
            ttsManager?.play()
        }
    }

    fun nextSentence() {
        ttsManager?.next()
    }

    fun previousSentence() {
        ttsManager?.previous()
    }

    fun seekToSentence(index: Int) {
        ttsManager?.seekTo(index)
    }

    fun tapSentenceToRead(index: Int) {
        ttsManager?.seekAndPlay(index)
    }

    fun increaseFontSize() {
        _uiState.update { state ->
            val next = (state.fontSizeSp + 2f).coerceAtMost(32f)
            appContext?.let { ReaderPreferences.saveFontSize(it, next) }
            state.copy(fontSizeSp = next)
        }
    }

    fun decreaseFontSize() {
        _uiState.update { state ->
            val next = (state.fontSizeSp - 2f).coerceAtLeast(14f)
            appContext?.let { ReaderPreferences.saveFontSize(it, next) }
            state.copy(fontSizeSp = next)
        }
    }

    fun updateReadingTheme(theme: ReadingTheme) {
        _uiState.update { state ->
            appContext?.let { ReaderPreferences.saveReadingTheme(it, theme) }
            state.copy(readingTheme = theme)
        }
    }

    fun updateSpeechRate(rate: Float) {
        val newSettings = _uiState.value.settings.copy(speechRate = rate)
        ttsManager?.updateSettings(newSettings)
    }

    fun updatePitch(pitch: Float) {
        val newSettings = _uiState.value.settings.copy(pitch = pitch)
        ttsManager?.updateSettings(newSettings)
    }

    fun updateSentencePause(pauseMs: Int) {
        val newSettings = _uiState.value.settings.copy(sentencePauseMs = pauseMs.coerceIn(200, 1200))
        ttsManager?.updateSettings(newSettings)
    }

    fun updateBackgroundPlayback(enabled: Boolean) {
        val newSettings = _uiState.value.settings.copy(backgroundPlayback = enabled)
        ttsManager?.updateSettings(newSettings)
    }

    fun updateHeadsetAutoPlayPause(enabled: Boolean) {
        val newSettings = _uiState.value.settings.copy(headsetAutoPlayPause = enabled)
        ttsManager?.updateSettings(newSettings)
    }

    fun updateWarmVoiceFilter(enabled: Boolean) {
        val newSettings = _uiState.value.settings.copy(warmVoiceFilter = enabled)
        ttsManager?.updateSettings(newSettings)
    }

    fun selectSystemVoice(voiceName: String?) {
        val newSettings = _uiState.value.settings.copy(selectedSystemVoice = voiceName)
        ttsManager?.updateSettings(newSettings)
    }

    fun resetVoiceSettingsToDefault() {
        ttsManager?.resetVoiceSettingsToDefault()
    }

    fun selectEngine(enginePackage: String) {
        val newSettings = _uiState.value.settings.copy(enginePackage = enginePackage)
        ttsManager?.updateSettings(newSettings)
    }

    fun selectEngineType(engineType: TtsEngineType) {
        val newSettings = _uiState.value.settings.copy(engineType = engineType)
        ttsManager?.updateSettings(newSettings)
    }

    fun selectVieNeuVoice(voiceId: String) {
        val newSettings = _uiState.value.settings.copy(selectedVieNeuVoice = voiceId)
        ttsManager?.updateSettings(newSettings)
    }

    fun selectPiperVoice(voiceId: String) {
        val newSettings = _uiState.value.settings.copy(selectedPiperVoice = voiceId)
        ttsManager?.updateSettings(newSettings)
    }

    fun selectEdgeVoice(voiceId: String) {
        val newSettings = _uiState.value.settings.copy(selectedEdgeVoice = voiceId)
        ttsManager?.updateSettings(newSettings)
    }

    fun selectGoogleVoice(voiceId: String) {
        val newSettings = _uiState.value.settings.copy(selectedGoogleVoice = voiceId)
        ttsManager?.updateSettings(newSettings)
    }

    fun updateLookaheadBuffer(bufferSize: Int) {
        val newSettings = _uiState.value.settings.copy(lookaheadBufferSize = bufferSize)
        ttsManager?.updateSettings(newSettings)
    }

    fun downloadVieNeuModel() {
        ttsManager?.downloadVieNeuModel()
    }

    fun downloadPiperModel() {
        ttsManager?.downloadPiperModel()
    }
}
