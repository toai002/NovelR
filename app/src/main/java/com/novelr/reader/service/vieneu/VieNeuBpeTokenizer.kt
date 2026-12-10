package com.novelr.reader.service.vieneu

import android.content.Context
import org.json.JSONObject
import java.text.Normalizer

/**
 * Bộ mã hóa GPT-2 Byte-Level BPE chuẩn xác 100% theo `tokenizer.json` của **VieNeu-TTS v3 Turbo**
 * (419 token, 119 cặp BPE merge, 44 special/added tokens như `<|emotion_1|>`).
 */
class VieNeuBpeTokenizer(context: Context) {

    companion object {
        private const val TOKENIZER_ASSET_PATH = "vieneu_v3_turbo/tokenizer.json"

        // Biểu thức tách tiền xử lý chuẩn GPT-2 trong tokenizer.json
        private val GPT2_PRE_REGEX = Regex(
            "(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\\r\\n\\p{L}\\p{N}]?\\p{L}+|\\p{N}| ?[^\\s\\p{L}\\p{N}]+[\\r\\n]*|\\s*[\\r\\n]+|\\s+(?!\\S)|\\s+"
        )

        private val BYTE_TO_UNICODE: CharArray = buildByteToUnicode()

        private fun buildByteToUnicode(): CharArray {
            val keep = BooleanArray(256)
            for (b in '!'.code..'~'.code) keep[b] = true
            for (b in '¡'.code..'¬'.code) keep[b] = true
            for (b in '®'.code..'ÿ'.code) keep[b] = true

            val map = CharArray(256)
            var extra = 0
            for (b in 0..255) {
                if (keep[b]) {
                    map[b] = b.toChar()
                } else {
                    map[b] = (256 + extra).toChar()
                    extra++
                }
            }
            return map
        }
    }

    private val vocab: Map<String, Int>
    private val mergeRanks: Map<Pair<String, String>, Int>
    private val addedTokens: Map<String, Int>
    private val addedTokensRegex: Regex?
    private val unkTokenId: Int = 43

    init {
        val jsonStr = context.assets.open(TOKENIZER_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(jsonStr)

        val addedMap = HashMap<String, Int>(64)
        val addedArr = root.optJSONArray("added_tokens")
        if (addedArr != null) {
            for (i in 0 until addedArr.length()) {
                val obj = addedArr.getJSONObject(i)
                addedMap[obj.getString("content")] = obj.getInt("id")
            }
        }
        addedTokens = addedMap

        addedTokensRegex = if (addedMap.isNotEmpty()) {
            val pattern = addedMap.keys
                .sortedByDescending { it.length }
                .joinToString("|") { Regex.escape(it) }
            Regex(pattern)
        } else {
            null
        }

        val modelObj = root.getJSONObject("model")
        val vocabObj = modelObj.getJSONObject("vocab")
        val vMap = HashMap<String, Int>(vocabObj.length() * 2)
        val keys = vocabObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            vMap[k] = vocabObj.getInt(k)
        }
        vocab = vMap

        val mergesArr = modelObj.getJSONArray("merges")
        val mMap = HashMap<Pair<String, String>, Int>(mergesArr.length() * 2)
        for (i in 0 until mergesArr.length()) {
            val entry = mergesArr.get(i)
            if (entry is org.json.JSONArray && entry.length() >= 2) {
                mMap[entry.getString(0) to entry.getString(1)] = i
            } else if (entry is String) {
                val sp = entry.indexOf(' ')
                if (sp > 0) {
                    mMap[entry.substring(0, sp) to entry.substring(sp + 1)] = i
                }
            }
        }
        mergeRanks = mMap
    }

    fun encode(rawPhonemes: String): IntArray {
        if (rawPhonemes.isEmpty()) return IntArray(0)
        val text = Normalizer.normalize(rawPhonemes, Normalizer.Form.NFC)
        val outIds = ArrayList<Int>(text.length + 8)

        val regex = addedTokensRegex
        if (regex == null) {
            encodePlainSpan(text, outIds)
            return outIds.toIntArray()
        }

        var lastEnd = 0
        for (match in regex.findAll(text)) {
            if (match.range.first > lastEnd) {
                encodePlainSpan(text.substring(lastEnd, match.range.first), outIds)
            }
            val specialId = addedTokens[match.value]
            if (specialId != null) {
                outIds.add(specialId)
            } else {
                encodePlainSpan(match.value, outIds)
            }
            lastEnd = match.range.last + 1
        }
        if (lastEnd < text.length) {
            encodePlainSpan(text.substring(lastEnd), outIds)
        }

        return outIds.toIntArray()
    }

    private fun encodePlainSpan(span: String, outIds: MutableList<Int>) {
        if (span.isEmpty()) return
        for (m in GPT2_PRE_REGEX.findAll(span)) {
            val piece = m.value
            if (piece.isEmpty()) continue
            val utf8 = piece.toByteArray(Charsets.UTF_8)
            var symbols = ArrayList<String>(utf8.size)
            for (b in utf8) {
                symbols.add(BYTE_TO_UNICODE[b.toInt() and 0xFF].toString())
            }

            while (symbols.size >= 2) {
                var bestRank = Int.MAX_VALUE
                var bestPair: Pair<String, String>? = null
                for (i in 0 until symbols.size - 1) {
                    val pair = symbols[i] to symbols[i + 1]
                    val rank = mergeRanks[pair]
                    if (rank != null && rank < bestRank) {
                        bestRank = rank
                        bestPair = pair
                    }
                }
                if (bestPair == null) break

                val (first, second) = bestPair
                val merged = ArrayList<String>(symbols.size - 1)
                var i = 0
                while (i < symbols.size) {
                    if (i < symbols.size - 1 && symbols[i] == first && symbols[i + 1] == second) {
                        merged.add(first + second)
                        i += 2
                    } else {
                        merged.add(symbols[i])
                        i++
                    }
                }
                symbols = merged
            }

            for (sym in symbols) {
                outIds.add(vocab[sym] ?: unkTokenId)
            }
        }
    }
}
