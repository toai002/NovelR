package com.novelr.reader.service.googletts

data class GoogleVoiceProfile(
    val id: String,
    val name: String,
    val gender: String,
    val description: String,
    val formantRatio: Float = 1.0f
)

object GoogleTtsConstants {
    const val DEFAULT_GOOGLE_VOICE = "google_vi_clear"

    val PRESET_VOICES = listOf(
        GoogleVoiceProfile(
            id = "google_vi_clear",
            name = "Thanh Hà (Trong Rõ • Êm Tai)",
            gender = "Nữ • Chuẩn Tiếng Việt 100%",
            description = "Phát âm tách bạch, rõ từng chữ và dấu thanh • Đã khử chói dải 4kHz nghe lâu không mỏi tai",
            formantRatio = 1.00f
        ),
        GoogleVoiceProfile(
            id = "google_vi_warm",
            name = "Mai Phương (Nữ Dịu Ấm)",
            gender = "Nữ • Trầm dịu đỡ chói",
            description = "Hạ nhẹ âm sắc ấm áp, mềm mại hơn bản gốc • Rất hợp đeo tai nghe đọc truyện dài",
            formantRatio = 0.94f
        ),
        GoogleVoiceProfile(
            id = "google_vi_male",
            name = "Minh Khang (Nam Trầm Rõ Chữ)",
            gender = "Nam • Điềm đạm dứt khoát",
            description = "Âm sắc trầm dày, rõ từng âm tiết, không nuốt chữ • Hợp đọc tiên hiệp, lịch sử, kiến thức",
            formantRatio = 0.84f
        ),
        GoogleVoiceProfile(
            id = "google_vi_night",
            name = "Thu Thảo (Đọc Đêm Khuya)",
            gender = "Nữ • Êm dịu ban đêm",
            description = "Chất giọng trầm êm, triệt tiêu hoàn toàn âm sắc gắt để nghe trước khi ngủ",
            formantRatio = 0.90f
        )
    )

    fun findById(voiceId: String): GoogleVoiceProfile {
        return PRESET_VOICES.find { it.id == voiceId } ?: PRESET_VOICES.first()
    }
}
