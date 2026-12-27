# NovelR — Ứng dụng Đọc Truyện & Văn Bản AI cho Android

![Version](https://img.shields.io/badge/version-2.6.0-blue)
![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)
![Native](https://img.shields.io/badge/Native-C%2B%2B%20ggml%20%7C%20ONNX-00599C?logo=cplusplus&logoColor=white)

**NovelR** là ứng dụng đọc truyện và văn bản Tiếng Việt bằng giọng đọc AI cho Android (lấy cảm hứng từ *@Voice Aloud Reader*), tập trung vào độ trong rõ, cảm giác nghe lâu không chói tai, tiết kiệm pin và đọc liên tục khi tắt màn hình.

---

## 5 Bộ máy Giọng đọc (TTS Engines)

| Bộ máy | Chế độ | Điểm nổi bật |
| :--- | :---: | :--- |
| **VieNeu-TTS v3 Turbo (`Q4_K` Native)** | Offline (`arm64-v8a`) | **48kHz HD • 25 giọng Việt**, chạy trực tiếp trên lõi C++ `ggml` 4-bit `Q4_K` + MOSS Codec `F16` (chỉ 1 file ~126 MB), phản hồi nhanh, mát máy và tiết kiệm pin. |
| **Piper VITS Multi-Voice** | Offline | **73 giọng đọc rõ chữ**, siêu nhẹ, siêu mát máy, chạy hoàn toàn không cần Internet. |
| **Google TTS Trực tuyến** | Online (Miễn phí) | Giọng trong rõ từng chữ, tích hợp bộ lọc làm ấm khử chói tai, không cần cài app phụ. |
| **Microsoft Edge TTS** | Online (Miễn phí) | Hoài My, Nam Minh cùng các giọng đa ngôn ngữ tốc độ cao với cơ chế đệm trước (pre-buffer). |
| **TTS Hệ thống Android** | Offline / Online | Sử dụng trực tiếp engine cài sẵn trên máy kèm bộ lọc làm ấm giọng (Hardware De-Esser DSP). |

---

## Tính năng nổi bật

- **Tự động chia Phần không mất nội dung:** Khi dán, chia sẻ, mở file `.txt` hoặc dán nối tiếp văn bản vượt quá **25.000 ký tự/bản ghi**, hệ thống tự động ngắt ở ranh giới đoạn văn/câu và phát sinh `Phần 1`, `Phần 2`, `Phần 3`, … Khi đọc hết câu cuối của phần hiện tại, app tự động chuyển sang phần tiếp theo kể cả khi tắt màn hình.
- **Chia sẻ & Dán nối tiếp tức thì:** Xuất hiện trực tiếp trên menu **Chia sẻ** (`ACTION_SEND`) và menu **Bôi đen chữ** (`ACTION_PROCESS_TEXT`) của Android. Hỗ trợ cả **Dán mới** và **Dán nối tiếp** vào cuối bài đang nghe mà không làm đứt quãng câu đang đọc.
- **Đọc file `.TXT` thông minh:** Mở trực tiếp file truyện `.txt` từ bộ nhớ máy, tự động nhận diện bảng mã `UTF-8`, `UTF-16`, `Windows-1258`.
- **Tự động phát/dừng theo tai nghe:** Tự bắt đầu đọc khi cắm tai nghe dây (`3.5mm` / `USB-C`) hoặc kết nối tai nghe Bluetooth; tự tạm dừng ngay khi rút hoặc ngắt kết nối tai nghe.
- **Chạy nền & Điều khiển màn hình khóa:** Foreground Service + `MediaSessionCompat` + `WakeLock`, hiển thị tiến độ đọc, tên sách, số phần và nút điều khiển ngay trên màn hình khóa / thanh thông báo.
- **Trải nghiệm đọc sách dịu mắt:**
  - 3 giao diện đọc: **Sepia (Giấy ấm)**, **Tối (Dark)**, **Sáng (Light)**.
  - Chạm trực tiếp vào bất kỳ câu nào trên trang để đọc ngay từ câu đó.
  - Tùy chỉnh cỡ chữ, tốc độ đọc, cao độ, độ nghỉ câu/vế câu và số câu đệm trước (Lookahead Buffer).
- **Bảo mật:** 100% kết nối tải model/TTS bắt buộc qua HTTPS, chặn cleartext HTTP, đăng ký BroadcastReceiver nội bộ (`RECEIVER_NOT_EXPORTED`) và bảo vệ nội dung thông báo màn hình khóa (`VISIBILITY_PRIVATE`).

---

## Cấu trúc dự án

```text
app/src/main/
├── cpp/                          # Lõi C++ JNI kết nối libaudiocpp.so (ggml VieNeu Q4_K)
├── jniLibs/arm64-v8a/            # Thư viện native libaudiocpp.so (ARM64 NEON)
├── assets/vieneu_v3_turbo/       # Bộ 25 giọng tham chiếu, từ điển G2P & metadata codec
└── java/com/novelr/reader/
    ├── MainActivity.kt           # Điều hướng màn hình & nhận Intent Share / Process Text
    ├── model/                    # Trạng thái phát, cấu hình giọng & cài đặt UI
    ├── service/
    │   ├── TtsAudioService.kt    # Foreground Service, MediaSession, WakeLock, Headset events
    │   ├── TtsManager.kt         # Điều phối 5 bộ máy TTS & tự động chuyển Phần
    │   ├── WarmAudioDspProcessor.kt # EQ phòng thu & khử chói dải cao
    │   ├── vieneu/               # VieNeu-TTS v3 Turbo (GGUF Q4_K JNI + ONNX fallback + G2P)
    │   ├── piper/                # Piper VITS Offline Engine
    │   ├── googletts/            # Google TTS Online Engine
    │   └── edgetts/              # Microsoft Edge TTS Online Engine
    ├── ui/                       # Giao diện Jetpack Compose (ReaderScreen, PasteScreen, ViewModel)
    └── util/                     # BookPartSplitter, TextSplitter, TxtFileLoader, ReaderPreferences
```

---

## Build từ mã nguồn

### Yêu cầu
- **JDK 17**
- **Android SDK 35** & **Android NDK + CMake 3.22.1** (`arm64-v8a`)
- **Gradle 8.9**

### Lệnh build & kiểm thử
```bash
# Chạy kiểm thử đơn vị (Unit Tests)
gradle testDebugUnitTest

# Build file APK debug (arm64-v8a)
gradle assembleDebug
```

File APK xuất ra tại `app/build/outputs/apk/debug/app-debug.apk`. Dự án cũng đã cấu hình sẵn GitHub Actions ([build-apk.yml](.github/workflows/build-apk.yml)) tự động chạy kiểm thử và build APK sau mỗi lần push.

---

## Ghi nhận & Giấy phép (Credits & Licenses)

Mã nguồn của **NovelR** được phát hành theo giấy phép [MIT License](LICENSE).

Dự án sử dụng và tích hợp các mô hình/thư viện mã nguồn mở sau (tuân thủ đầy đủ giấy phép gốc):
- **VieNeu-TTS v3 Turbo:** [pnnbao-ump/VieNeu-TTS-v3-Turbo](https://huggingface.co/pnnbao-ump/VieNeu-TTS-v3-Turbo) (Phạm Nguyễn Ngọc Bảo) — giấy phép **Apache-2.0**. *(Bản phát hành `vieneu-v3-turbo-q4_k.gguf` là bản nén lượng tử hóa `Q4_K` cho Talker/Acoustic kèm giữ nguyên `F16` cho MOSS Codec, được chuyển đổi từ checkpoint gốc bằng `audiocpp_gguf`.)*
- **MOSS Audio Codec 48kHz:** [OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano](https://huggingface.co/OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano-ONNX) — giấy phép **Apache-2.0**.
- **Lõi suy luận C++ GGUF (`libaudiocpp.so`):** [0xShug0/audio.cpp](https://github.com/0xShug0/audio.cpp) (Copyright ShugoAI LLC) — giấy phép **Apache-2.0**, dựa trên [ggml](https://github.com/ggml-org/ggml) (**MIT**).
- **Piper VITS:** [rhasspy/piper](https://github.com/rhasspy/piper) — giấy phép **MIT**.

---

## Miễn trừ trách nhiệm (Disclaimer)

- **NovelR** là dự án mã nguồn mở, miễn phí và phi thương mại, **không liên kết, không được tài trợ hay xác nhận bởi Google LLC hoặc Microsoft Corporation**.
- Ứng dụng chỉ là công cụ chuyển văn bản thành giọng nói cho nội dung do người dùng tự cung cấp (dán, chia sẻ hoặc mở file `.txt` trên thiết bị); NovelR không cung cấp, lưu trữ hay phân phối nội dung truyện/sách có bản quyền.
- Các tùy chọn đọc trực tuyến (Google TTS / Edge TTS) chỉ mang tính bổ trợ cho mục đích cá nhân và có thể thay đổi hoặc ngừng hoạt động tùy chính sách dịch vụ của nhà cung cấp; người dùng được khuyến khích sử dụng các bộ máy **Offline (VieNeu-TTS v3 Turbo `Q4_K` / Piper VITS)** để hoạt động độc lập hoàn toàn.
