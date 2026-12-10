package com.novelr.reader.service.vieneu

import com.novelr.reader.model.VieNeuVoice

object VieNeuConstants {
    // Tần số mặc định cho Google/Edge/Piper (24kHz) & Tần số chuẩn HD mới của VieNeu-TTS v3 Turbo (48kHz)
    const val SAMPLE_RATE = 24000
    const val TURBO_SAMPLE_RATE = 48000
    const val CODEC_SAMPLES_PER_FRAME = 3840 // 80ms @ 48kHz (12.5 frames/s)

    const val DEFAULT_TURBO_VOICE = "ngoc_huyen"

    /**
     * Trọn bộ 25 Giọng Đọc Chính Thức của **VieNeu-TTS v3 Turbo (48kHz HD)**
     * (`pnnbao-ump/VieNeu-TTS-v3-Turbo`), xếp 10 giọng ⭐ Đề xuất (Editor's Picks) lên đầu.
     */
    val PRESET_VOICES = listOf(
        VieNeuVoice(
            id = "ngoc_huyen",
            name = "Ngọc Huyền",
            gender = "⭐ Nữ • Bắc",
            description = "Giọng nữ miền Bắc trong trẻo, tự nhiên, đọc tiểu thuyết và tản văn rất rõ chữ"
        ),
        VieNeuVoice(
            id = "hai_dang",
            name = "Hải Đăng",
            gender = "⭐ Nam • Bắc",
            description = "Giọng nam miền Bắc mặc định v3 Turbo (Minh Quân Pro) • Trầm ấm, tự nhiên"
        ),
        VieNeuVoice(
            id = "mai_anh",
            name = "Mai Anh",
            gender = "⭐ Nữ • Bắc",
            description = "Phong cách phát thanh tin tức sắc nét, tròn vành rõ chữ"
        ),
        VieNeuVoice(
            id = "thuy_dung",
            name = "Thùy Dung",
            gender = "⭐ Nữ • Nam",
            description = "Giọng nữ miền Nam phong cách tin tức sáng rõ, đều nhịp"
        ),
        VieNeuVoice(
            id = "truc_ly",
            name = "Trúc Ly",
            gender = "⭐ Nữ • Bắc",
            description = "Giọng nữ trẻ trung, nhẹ nhàng, phong cách tự nhiên"
        ),
        VieNeuVoice(
            id = "thien_minh",
            name = "Thiện Minh",
            gender = "⭐ Nam • Bắc",
            description = "Giọng nam kể chuyện điềm đạm (Anh Khôi), hợp đọc truyện dài"
        ),
        VieNeuVoice(
            id = "thien_tam_duc",
            name = "Thiền Tâm Đức",
            gender = "⭐ Nam • Bắc",
            description = "Giọng nam trầm sâu lắng, khoan thai, hợp sách tâm linh & lịch sử"
        ),
        VieNeuVoice(
            id = "quang_son",
            name = "Quang Sơn",
            gender = "⭐ Nam • Trung",
            description = "Giọng nam miền Trung ấm áp, phong cách tự nhiên"
        ),
        VieNeuVoice(
            id = "ngoc_tran",
            name = "Ngọc Trân",
            gender = "⭐ Nữ • Trung",
            description = "Giọng nữ miền Trung dịu dàng, trong sáng"
        ),
        VieNeuVoice(
            id = "adam_bua",
            name = "Adam Bựa",
            gender = "⭐ Nam • Bắc",
            description = "Giọng nam cá tính, sinh động, hợp truyện hài hước / đô thị"
        ),
        VieNeuVoice(
            id = "duc_tri",
            name = "Đức Trí",
            gender = "Nam • Nam",
            description = "Giọng nam miền Nam chuyên đọc truyện đêm khuya, ấm và truyền cảm"
        ),
        VieNeuVoice(
            id = "my_duyen",
            name = "Mỹ Duyên",
            gender = "Nữ • Nam",
            description = "Giọng nữ miền Nam ngọt ngào, chuyên đọc tiểu thuyết ngôn tình"
        ),
        VieNeuVoice(
            id = "quynh_anh",
            name = "Quỳnh Anh",
            gender = "Nữ • Bắc",
            description = "Giọng nữ miền Bắc chuyên đọc truyện, nhịp điệu mượt mà"
        ),
        VieNeuVoice(
            id = "kim_thanh",
            name = "Kim Thanh",
            gender = "Nữ • Nam",
            description = "Giọng nữ miền Nam đọc truyện êm ái, rõ nét"
        ),
        VieNeuVoice(
            id = "minh_duc",
            name = "Minh Đức",
            gender = "Nam • Bắc",
            description = "Giọng nam miền Bắc phong cách bản tin rõ chữ"
        ),
        VieNeuVoice(
            id = "minh_triet",
            name = "Minh Triết",
            gender = "Nam • Nam",
            description = "Giọng nam miền Nam phong cách tin tức rành mạch"
        ),
        VieNeuVoice(
            id = "doan_trang",
            name = "Đoan Trang",
            gender = "Nữ • Bắc",
            description = "Giọng nữ miền Bắc đằm thắm, tự nhiên"
        ),
        VieNeuVoice(
            id = "thuc_doan",
            name = "Thục Đoan",
            gender = "Nữ • Nam",
            description = "Giọng nữ miền Nam kể chuyện sâu lắng"
        ),
        VieNeuVoice(
            id = "ngoc_linh",
            name = "Ngọc Linh",
            gender = "Nữ • Bắc",
            description = "Giọng nữ miền Bắc kể chuyện trong trẻo"
        ),
        VieNeuVoice(
            id = "thanh_binh",
            name = "Thanh Bình",
            gender = "Nam • Bắc",
            description = "Giọng nam miền Bắc kể chuyện chuẩn mực"
        ),
        VieNeuVoice(
            id = "thai_son",
            name = "Thái Sơn",
            gender = "Nam • Nam",
            description = "Giọng nam miền Nam kể chuyện trầm dày"
        ),
        VieNeuVoice(
            id = "pham_tuyen",
            name = "Phạm Tuyên",
            gender = "Nam • Bắc",
            description = "Giọng nam miền Bắc tự nhiên, khỏe khoắn"
        ),
        VieNeuVoice(
            id = "xuan_vinh",
            name = "Xuân Vĩnh",
            gender = "Nam • Bắc",
            description = "Giọng nam phản hồi cực nhanh (ref ngắn 12 frame), rõ nét"
        ),
        VieNeuVoice(
            id = "quoc_tuan",
            name = "Quốc Tuấn",
            gender = "Nam • Bắc",
            description = "Giọng nam miền Bắc tự nhiên (Mạnh Dũng)"
        ),
        VieNeuVoice(
            id = "adam",
            name = "Adam",
            gender = "Nam • Nam",
            description = "Giọng nam miền Nam hiện đại, rõ chữ"
        )
    )

    val LEGACY_VOICE_ALIAS = mapOf(
        "ai_han" to "ngoc_huyen",
        "linh_dan" to "mai_anh",
        "quoc_bao" to "hai_dang",
        "minh_quan_pro" to "hai_dang",
        "anh_khoi" to "thien_minh",
        "manh_dung" to "quoc_tuan",
        "lan_nhi" to "my_duyen",
        "bao_nam" to "adam",
        "thao_ly" to "ngoc_huyen"
    )

    fun resolveVoiceId(voiceId: String): String {
        val mapped = LEGACY_VOICE_ALIAS[voiceId] ?: voiceId
        return if (PRESET_VOICES.any { it.id == mapped }) mapped else DEFAULT_TURBO_VOICE
    }

    fun findById(voiceId: String): VieNeuVoice {
        val resolved = resolveVoiceId(voiceId)
        return PRESET_VOICES.find { it.id == resolved } ?: PRESET_VOICES.first()
    }
}
