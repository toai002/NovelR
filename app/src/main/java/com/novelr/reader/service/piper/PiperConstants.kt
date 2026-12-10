package com.novelr.reader.service.piper

enum class PiperModelFamily {
    VAIS_1000_HD,
    VIVOS_65
}

data class PiperVoiceProfile(
    val id: String,
    val name: String,
    val gender: String,
    val description: String,
    val family: PiperModelFamily = PiperModelFamily.VAIS_1000_HD,
    val isVivosMultiSpeaker: Boolean = false,
    val speakerId: Int = 0,
    val formantShift: Float = 1.0f,   // Hệ số dịch tần số formant tạo đa dạng âm sắc Nam/Nữ/Trầm/Thanh mà vẫn rõ chữ
    val noiseScale: Float = 0.667f,
    val noiseW: Float = 0.8f
)

object PiperConstants {
    const val OUTPUT_SAMPLE_RATE = 24000

    // 8 Giọng chuẩn HD (dựa trên VAIS-1000 Medium 22.05kHz - tinh chỉnh giảm biến thiên luyến láy noiseScale/noiseW
    // để giọng đọc phẳng, đều tăm tắp, đanh gọn và trong rõ 100% từng âm tiết)
    val HD_PRESET_VOICES = listOf(
        PiperVoiceProfile(
            id = "vais_default",
            name = "Thanh Mai (Phát Thanh Phẳng • Siêu Rõ)",
            gender = "Nữ • Tin tức trong rõ",
            description = "Đọc phẳng đều, 0% luyến láy màu mè • Tách bạch rõ từng chữ ở mọi tốc độ",
            family = PiperModelFamily.VAIS_1000_HD,
            isVivosMultiSpeaker = false,
            formantShift = 1.0f,
            noiseScale = 0.28f,
            noiseW = 0.35f
        ),
        PiperVoiceProfile(
            id = "vais_female_bright",
            name = "Ngọc Ánh (Nữ Trong Vắt • Đanh Gọn)",
            gender = "Nữ • Sáng nét",
            description = "Âm sắc trong sáng cao độ nét • Đọc tốc độ nhanh 1.5x–2.0x vẫn cực kỳ rõ dấu",
            family = PiperModelFamily.VAIS_1000_HD,
            isVivosMultiSpeaker = false,
            formantShift = 1.04f,
            noiseScale = 0.25f,
            noiseW = 0.32f
        ),
        PiperVoiceProfile(
            id = "vais_male_news",
            name = "Tuấn Kiệt (Nam Phát Thanh Phẳng)",
            gender = "Nam • Bản tin rõ nét",
            description = "Giọng nam đọc phẳng đều đặn như bản tin thời sự, không nuốt âm cuối",
            family = PiperModelFamily.VAIS_1000_HD,
            isVivosMultiSpeaker = false,
            formantShift = 0.86f,
            noiseScale = 0.28f,
            noiseW = 0.35f
        ),
        PiperVoiceProfile(
            id = "vais_female_warm",
            name = "Thu Hà (Nữ Dịu Êm)",
            gender = "Nữ • Êm tai",
            description = "Âm sắc dịu nhẹ, tròn vành rõ chữ, nghe lâu không mỏi tai",
            family = PiperModelFamily.VAIS_1000_HD,
            isVivosMultiSpeaker = false,
            formantShift = 0.95f,
            noiseScale = 0.33f,
            noiseW = 0.42f
        ),
        PiperVoiceProfile(
            id = "vais_male_narrator",
            name = "Minh Quân (Nam Rõ Chữ)",
            gender = "Nam • Trầm vừa",
            description = "Giọng nam điềm đạm, phát âm dứt khoát từng từ",
            family = PiperModelFamily.VAIS_1000_HD,
            isVivosMultiSpeaker = false,
            formantShift = 0.83f,
            noiseScale = 0.32f,
            noiseW = 0.40f
        ),
        PiperVoiceProfile(
            id = "vais_male_deep",
            name = "Hoàng Sơn (Nam Trầm)",
            gender = "Nam • Trầm",
            description = "Giọng nam trầm rõ chữ, hợp truyện tiên hiệp / kiếm hiệp / lịch sử",
            family = PiperModelFamily.VAIS_1000_HD,
            isVivosMultiSpeaker = false,
            formantShift = 0.78f,
            noiseScale = 0.32f,
            noiseW = 0.40f
        ),
        PiperVoiceProfile(
            id = "vais_night_whisper",
            name = "Lan Hương (Đọc Đêm Khuya)",
            gender = "Nữ • Trầm dịu",
            description = "Giọng đọc nhẹ nhàng, đều nhịp, tối ưu nghe ban đêm",
            family = PiperModelFamily.VAIS_1000_HD,
            isVivosMultiSpeaker = false,
            formantShift = 0.91f,
            noiseScale = 0.30f,
            noiseW = 0.38f
        ),
        PiperVoiceProfile(
            id = "vais_elder",
            name = "Bác Ba (Lão Thành)",
            gender = "Nam • Điềm tĩnh",
            description = "Giọng trầm khoan thai, phát âm rành mạch",
            family = PiperModelFamily.VAIS_1000_HD,
            isVivosMultiSpeaker = false,
            formantShift = 0.75f,
            noiseScale = 0.34f,
            noiseW = 0.42f
        )
    )

    /**
     * Lấy thông tin cấu hình giọng Piper từ ID (hỗ trợ cả 8 giọng HD và 65 giọng VIVOS `vivos_0`..`vivos_64`).
     */
    fun getVoiceProfile(voiceId: String): PiperVoiceProfile {
        HD_PRESET_VOICES.find { it.id == voiceId }?.let { return it }

        if (voiceId.startsWith("vivos_")) {
            val spk = voiceId.removePrefix("vivos_").toIntOrNull()?.coerceIn(0, 64) ?: 0
            val numLabel = String.format("%02d", spk + 1)
            return PiperVoiceProfile(
                id = "vivos_$spk",
                name = "VIVOS #$numLabel",
                gender = "Giọng #${spk + 1}/65",
                description = "Giọng thu âm thực tế số ${spk + 1} trong bộ ngữ liệu VIVOS (65 người đọc)",
                family = PiperModelFamily.VIVOS_65,
                isVivosMultiSpeaker = true,
                speakerId = spk,
                formantShift = 1.0f,
                noiseScale = 0.667f,
                noiseW = 0.8f
            )
        }

        return HD_PRESET_VOICES.first()
    }

    fun findById(voiceId: String): PiperVoiceProfile = getVoiceProfile(voiceId)
}
