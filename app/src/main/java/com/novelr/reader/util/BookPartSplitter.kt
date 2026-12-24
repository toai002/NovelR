package com.novelr.reader.util

/**
 * Bộ chia văn bản dài thành nhiều **Phần (Bản ghi nối tiếp)** khi vượt quá giới hạn ký tự an toàn của 1 bản ghi
 * (`MAX_CHARS_PER_PART = 25.000` ký tự ≈ 5.500 từ ≈ 35 phút nghe/phần).
 *
 * Cam kết **không bao giờ cắt xén hay làm mất dù chỉ 1 chữ**:
 * - Luôn ưu tiên ngắt tại ranh giới đoạn văn (`\n`), kế đến là dấu kết câu (`. ! ? …`), sau cùng là khoảng trắng.
 * - Khi dán nối tiếp (`appendToParts`), nếu phần cuối cùng vượt ngưỡng cho phép, hệ thống tự động phát sinh
 *   thêm `Phần tiếp theo` (Phần 2, Phần 3...) và tự động đọc nối tiếp mượt mà giữa các phần.
 */
object BookPartSplitter {

    const val MAX_CHARS_PER_PART = 25_000

    /**
     * Tách một chuỗi văn bản bất kỳ (kể cả hàng trăm nghìn / hàng triệu ký tự) thành danh sách các phần
     * có độ dài <= [maxCharsPerPart] mà không làm mất bất kỳ nội dung nào.
     */
    fun splitIntoParts(
        rawText: String,
        maxCharsPerPart: Int = MAX_CHARS_PER_PART
    ): List<String> {
        val normalized = rawText
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trim()
        if (normalized.isEmpty()) return emptyList()
        val limit = maxCharsPerPart.coerceAtLeast(200)
        if (normalized.length <= limit) return listOf(normalized)

        val parts = ArrayList<String>()
        var start = 0
        val totalLen = normalized.length

        while (start < totalLen) {
            // Bỏ qua khoảng trắng/xuống dòng thừa ở đầu phần mới
            while (start < totalLen && normalized[start].isWhitespace()) {
                start++
            }
            if (start >= totalLen) break

            val remaining = totalLen - start
            if (remaining <= limit) {
                val tail = normalized.substring(start).trim()
                if (tail.isNotEmpty()) parts.add(tail)
                break
            }

            val hardEnd = start + limit
            val splitAt = findBestSplitIndex(normalized, start, hardEnd)
            val chunk = normalized.substring(start, splitAt).trim()
            if (chunk.isNotEmpty()) {
                parts.add(chunk)
            }
            start = if (splitAt > start) splitAt else hardEnd
        }

        return parts
    }

    /**
     * Dán nối tiếp [appendedRaw] vào danh sách [existingParts]:
     * - Nếu phần cuối cùng + đoạn mới vẫn <= [maxCharsPerPart], ghép trực tiếp vào phần cuối cùng.
     * - Nếu vượt quá giới hạn của 1 bản ghi, giữ nguyên phần cũ và tự động phát sinh thêm Phần tiếp theo
     *   (có thể tạo nhiều phần mới nếu đoạn dán vào rất dài) để tuyệt đối không bị mất nội dung.
     */
    fun appendToParts(
        existingParts: List<String>,
        appendedRaw: String,
        maxCharsPerPart: Int = MAX_CHARS_PER_PART
    ): List<String> {
        val cleanAppend = appendedRaw
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trim()
        if (cleanAppend.isEmpty()) return existingParts

        if (existingParts.isEmpty()) {
            return splitIntoParts(cleanAppend, maxCharsPerPart)
        }

        val limit = maxCharsPerPart.coerceAtLeast(200)
        val result = ArrayList<String>(existingParts.size + 2)
        result.addAll(existingParts)

        val lastIdx = result.lastIndex
        val lastPart = result[lastIdx].trimEnd()
        val combinedWithLastLen = lastPart.length + 2 + cleanAppend.length

        if (combinedWithLastLen <= limit) {
            result[lastIdx] = if (lastPart.isEmpty()) cleanAppend else "$lastPart\n\n$cleanAppend"
        } else {
            // Nếu phần cuối vẫn còn khá trống (< 75% giới hạn), lấp đầy hợp lý ở ranh giới câu/đoạn
            // rồi tự động phát sinh phần tiếp theo cho phần dư
            if (lastPart.length < (limit * 0.75).toInt()) {
                val mergedTailParts = splitIntoParts("$lastPart\n\n$cleanAppend", limit)
                if (mergedTailParts.isNotEmpty()) {
                    result[lastIdx] = mergedTailParts[0]
                    for (i in 1 until mergedTailParts.size) {
                        result.add(mergedTailParts[i])
                    }
                }
            } else {
                // Phần cuối đã đầy -> giữ nguyên phần cuối và phát sinh thêm Phần tiếp theo ngay lập tức
                result.addAll(splitIntoParts(cleanAppend, limit))
            }
        }
        return result
    }

    /**
     * Tìm vị trí cắt tự nhiên gần [hardEnd] nhất (trong vùng 60%..100% của khối):
     * 1. Ranh giới đoạn văn (`\n\n` hoặc `\n`).
     * 2. Dấu kết câu (`. `, `! `, `? `, `… `).
     * 3. Khoảng trắng giữa 2 từ.
     * 4. Cắt cứng tại [hardEnd] nếu là một chuỗi liên tục không có khoảng trắng.
     */
    private fun findBestSplitIndex(text: String, start: Int, hardEnd: Int): Int {
        val minPreferred = start + ((hardEnd - start) * 0.60).toInt()

        // 1. Ưu tiên ngắt tại ranh giới đoạn văn (\n)
        val lastNewline = text.lastIndexOf('\n', hardEnd - 1)
        if (lastNewline >= minPreferred) {
            return lastNewline + 1
        }

        // 2. Ưu tiên ngắt ngay sau dấu kết câu (. ! ? …) có khoảng trắng theo sau
        for (i in (hardEnd - 1) downTo minPreferred) {
            val ch = text[i]
            if (ch == '.' || ch == '!' || ch == '?' || ch == '…') {
                val nextIdx = i + 1
                if (nextIdx >= hardEnd || text[nextIdx].isWhitespace() ||
                    text[nextIdx] == '"' || text[nextIdx] == '”' || text[nextIdx] == ')' || text[nextIdx] == ']'
                ) {
                    var cut = nextIdx
                    while (cut < hardEnd && (text[cut] == '"' || text[cut] == '”' || text[cut] == ')' || text[cut] == ']')) {
                        cut++
                    }
                    return cut
                }
            }
        }

        // 3. Ngắt tại khoảng trắng gần nhất để không bao giờ cắt đôi chữ
        for (i in (hardEnd - 1) downTo minPreferred) {
            if (text[i].isWhitespace()) {
                return i + 1
            }
        }

        // Fallback rộng hơn nếu từ 60%..100% không có khoảng trắng
        for (i in (minPreferred - 1) downTo (start + 1)) {
            if (text[i].isWhitespace()) {
                return i + 1
            }
        }

        return hardEnd
    }
}
