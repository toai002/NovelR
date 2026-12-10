package com.novelr.reader.service

import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.os.Build
import android.util.Log
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Bộ xử lý âm thanh **Làm Trong & Rõ Chữ HD (Crystal Clear Articulation DSP)**:
 * - Loại bỏ hoàn toàn hiện tượng đục tiếng, ồm tiếng (muddy bass) và mờ phụ âm:
 *   1. **High-Pass Anti-Mud Filter (105 Hz)**: Cắt sạch âm ù tần số thấp (< 105 Hz) để tiếng gọn, sạch và tách bạch.
 *   2. **Consonant & Tone Clarity Boost (2.850 Hz, +2.2 dB)**: Tăng độ sắc nét của phụ âm đầu và dấu thanh Tiếng Việt.
 *   3. **Air & Crispness Preservation (3.8 kHz – 12 kHz = 100% nguyên bản)**: Giữ trọn độ trong vắt tự nhiên,
 *      chỉ kẹp bảo vệ mềm (Soft-Knee Guard) ở những gai âm quá gắt vượt ngưỡng cao để không bị rè loa.
 */
class WarmAudioDspProcessor(
    private val audioSessionId: Int
) {
    companion object {
        private const val TAG = "WarmAudioDsp"

        private class BiquadFilter(
            sr: Double,
            f0: Double,
            q: Double,
            dbGain: Double
        ) {
            private val nb0: Float
            private val nb1: Float
            private val nb2: Float
            private val na1: Float
            private val na2: Float

            private var x1 = 0f
            private var x2 = 0f
            private var y1 = 0f
            private var y2 = 0f

            init {
                val a = 10.0.pow(dbGain / 40.0)
                val w0 = 2.0 * PI * f0 / sr
                val cosW0 = cos(w0)
                val alpha = sin(w0) / (2.0 * q)

                val b0 = 1.0 + alpha * a
                val b1 = -2.0 * cosW0
                val b2 = 1.0 - alpha * a
                val a0 = 1.0 + alpha / a
                val a1 = -2.0 * cosW0
                val a2 = 1.0 - alpha / a

                nb0 = (b0 / a0).toFloat()
                nb1 = (b1 / a0).toFloat()
                nb2 = (b2 / a0).toFloat()
                na1 = (a1 / a0).toFloat()
                na2 = (a2 / a0).toFloat()
            }

            fun process(input: Float): Float {
                val out = nb0 * input + nb1 * x1 + nb2 * x2 - na1 * y1 - na2 * y2
                x2 = x1
                x1 = input
                y2 = y1
                y1 = out
                return out
            }
        }

        /**
         * Xử lý PCM 24kHz theo chuẩn **Trong Rõ Thuần Túy (Pure Clear Broadcast)**.
         */
        fun processPcm24kHz(
            wav: FloatArray,
            startIdx: Int,
            voiceLength: Int,
            fadeInSamples: Int,
            fadeOutSamples: Int,
            leadInSamples: Int,
            totalLength: Int,
            warmEnabled: Boolean
        ): ShortArray = processPcm(
            wav = wav,
            startIdx = startIdx,
            voiceLength = voiceLength,
            fadeInSamples = fadeInSamples,
            fadeOutSamples = fadeOutSamples,
            leadInSamples = leadInSamples,
            totalLength = totalLength,
            warmEnabled = warmEnabled,
            sampleRate = 24000
        )

        /**
         * Xử lý PCM đa tần số (24kHz & 48kHz HD cho VieNeu v3 Turbo) theo chuẩn **Trong Rõ Thuần Túy**:
         * - Cắt ù trầm < 105Hz + giảm nhẹ vùng ồm 220Hz (-1.2 dB) để tiếng không bị đục.
         * - Đẩy sáng vùng rõ chữ 2.850 Hz (+2.2 dB) giúp từng âm tiết đanh gọn, nghe rõ ngay cả ở âm lượng nhỏ.
         * - Giữ nguyên dải cao trong trẻo (lên tới 24kHz Nyquist trên bản 48kHz HD), chỉ giới hạn đỉnh mềm chống chói gắt.
         */
        fun processPcm(
            wav: FloatArray,
            startIdx: Int,
            voiceLength: Int,
            fadeInSamples: Int,
            fadeOutSamples: Int,
            leadInSamples: Int,
            totalLength: Int,
            warmEnabled: Boolean,
            sampleRate: Int = 24000
        ): ShortArray {
            val pcm = ShortArray(totalLength)
            if (voiceLength <= 0) return pcm

            if (!warmEnabled) {
                for (i in 0 until voiceLength) {
                    var sample = wav[startIdx + i]
                    sample = applyFadeEnvelope(sample, i, voiceLength, fadeInSamples, fadeOutSamples)
                    pcm[leadInSamples + i] = (sample * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                }
                return pcm
            }

            val sr = sampleRate.coerceAtLeast(8000).toDouble()
            val rateScale = 24000.0 / sr

            // 1. Giảm nhẹ vùng tần số gây ồm/đục giọng (220 Hz, -1.2 dB)
            val antiMudFilter = BiquadFilter(sr = sr, f0 = 220.0, q = 1.0, dbGain = -1.2)
            // 2. Đẩy sáng vùng rõ chữ & phụ âm Tiếng Việt (2850 Hz, +2.2 dB)
            val clarityFilter = BiquadFilter(sr = sr, f0 = 2850.0, q = 1.05, dbGain = 2.2)

            // Bộ lọc High-Pass bậc 1 đúng tần số cắt 105 Hz ở cả 24kHz và 48kHz
            val hpR = kotlin.math.exp(-2.0 * PI * 105.0 / sr).toFloat()
            var hpPrevIn = 0f
            var hpPrevOut = 0f

            // Bảo vệ gai âm xuýt quá lớn (> 0.145f) giữ đúng hằng số thời gian vật lý theo tần số lấy mẫu
            var lpState = 0f
            var hfEnvelope = 0f
            val lpCoeff = 0.32.pow(rateScale).toFloat()
            val envAttack = 0.75.pow(rateScale).toFloat()
            val envAttackComp = 1f - envAttack
            val envRelease = 0.98.pow(rateScale).toFloat()
            val envReleaseComp = 1f - envRelease
            val sibilanceThreshold = 0.145f

            for (i in 0 until voiceLength) {
                val raw = wav[startIdx + i]

                // High-pass 105 Hz khử ù
                val hpOut = raw - hpPrevIn + hpR * hpPrevOut
                hpPrevIn = raw
                hpPrevOut = hpOut

                // Chuỗi EQ Làm Trong & Rõ Chữ
                val cleanMid = antiMudFilter.process(hpOut)
                val eqSample = clarityFilter.process(cleanMid)

                lpState = lpCoeff * lpState + (1f - lpCoeff) * eqSample
                val lowMidBand = lpState
                val highBand = eqSample - lowMidBand

                val absHigh = abs(highBand)
                hfEnvelope = if (absHigh > hfEnvelope) {
                    envAttack * hfEnvelope + envAttackComp * absHigh
                } else {
                    envRelease * hfEnvelope + envReleaseComp * absHigh
                }

                val hfGain = if (hfEnvelope > sibilanceThreshold) {
                    val excess = hfEnvelope - sibilanceThreshold
                    (sibilanceThreshold + excess * 0.55f) / hfEnvelope
                } else {
                    1.0f
                }

                var sample = lowMidBand + highBand * hfGain

                val absVal = abs(sample)
                if (absVal > 0.88f) {
                    val sign = if (sample >= 0f) 1f else -1f
                    val compressed = 0.88f + 0.11f * tanh(((absVal - 0.88f) / 0.11f).toDouble()).toFloat()
                    sample = sign * compressed
                }

                sample = applyFadeEnvelope(sample, i, voiceLength, fadeInSamples, fadeOutSamples)
                pcm[leadInSamples + i] = (sample * 32400f).toInt().coerceIn(-32768, 32767).toShort()
            }

            return pcm
        }

        private fun applyFadeEnvelope(
            sample: Float,
            index: Int,
            voiceLength: Int,
            fadeInSamples: Int,
            fadeOutSamples: Int
        ): Float {
            var out = sample
            if (index < fadeInSamples && fadeInSamples > 0) {
                val ratio = index.toDouble() / fadeInSamples.toDouble()
                val gain = (0.5 * (1.0 - cos(PI * ratio))).toFloat()
                out *= gain
            }
            if (index >= voiceLength - fadeOutSamples && fadeOutSamples > 0) {
                val remain = (voiceLength - 1 - index).toDouble() / fadeOutSamples.toDouble()
                val gain = (0.5 * (1.0 - cos(PI * remain))).toFloat()
                out *= gain
            }
            return out
        }
    }

    private var dynamicsProcessing: DynamicsProcessing? = null
    private var equalizer: Equalizer? = null

    fun setEnabled(enabled: Boolean) {
        if (audioSessionId <= 0) return

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (dynamicsProcessing == null && enabled) {
                    setupDynamicsProcessing()
                }
                dynamicsProcessing?.enabled = enabled
            } else {
                if (equalizer == null && enabled) {
                    setupFallbackEqualizer()
                }
                equalizer?.enabled = enabled
            }
        } catch (e: Exception) {
            Log.w(TAG, "Không thể bật DSP trên session $audioSessionId: ${e.message}")
        }
    }

    private fun setupDynamicsProcessing() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        try {
            val bandCount = 5
            val cfg = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                1,
                true, bandCount,
                true, bandCount,
                false, 0,
                true
            ).build()

            val dp = DynamicsProcessing(0, audioSessionId, cfg)

            // EQ Làm Trong & Rõ Chữ cho cả Giọng Hệ Thống Android:
            // Band 0 (0 - 220 Hz): -1.2 dB (Khử ồm đục)
            // Band 1 (220 - 1500 Hz): +0.4 dB (Giữ thân giọng rõ ràng)
            // Band 2 (1500 - 3600 Hz): +2.0 dB (Tăng độ nét phụ âm & dấu thanh)
            // Band 3 (3600 - 6800 Hz): 0.0 dB + Bảo vệ đỉnh gắt (Giữ độ trong sáng nhưng không chói)
            // Band 4 (6800 - 12000 Hz): +0.8 dB (Độ thoáng trong trẻo)
            val cutoffs = floatArrayOf(220f, 1500f, 3600f, 6800f, 12000f)
            val eqGains = floatArrayOf(-1.2f, 0.4f, 2.0f, 0.0f, 0.8f)

            val preEq = dp.getPreEqByChannelIndex(0)
            preEq.isEnabled = true
            for (i in 0 until bandCount) {
                val band = preEq.getBand(i)
                band.isEnabled = true
                band.cutoffFrequency = cutoffs[i]
                band.gain = eqGains[i]
                preEq.setBand(i, band)
            }
            dp.setPreEqAllChannelsTo(preEq)

            val mbc = dp.getMbcByChannelIndex(0)
            mbc.isEnabled = true
            for (i in 0 until bandCount) {
                val band = mbc.getBand(i)
                band.isEnabled = true
                band.cutoffFrequency = cutoffs[i]
                if (i == 3) {
                    band.attackTime = 3.0f
                    band.releaseTime = 60.0f
                    band.ratio = 2.4f
                    band.threshold = -17.0f
                    band.kneeWidth = 6.0f
                    band.postGain = 0.0f
                } else {
                    band.attackTime = 15.0f
                    band.releaseTime = 100.0f
                    band.ratio = 1.05f
                    band.threshold = -6.0f
                    band.kneeWidth = 4.0f
                    band.postGain = 0.0f
                }
                mbc.setBand(i, band)
            }
            dp.setMbcAllChannelsTo(mbc)

            val limiter = dp.getLimiterByChannelIndex(0)
            limiter.isEnabled = true
            limiter.attackTime = 2.0f
            limiter.releaseTime = 50.0f
            limiter.ratio = 6.0f
            limiter.threshold = -1.2f
            limiter.postGain = 0.0f
            dp.setLimiterAllChannelsTo(limiter)

            dynamicsProcessing = dp
        } catch (e: Exception) {
            Log.w(TAG, "DynamicsProcessing không khả dụng, chuyển sang Equalizer: ${e.message}")
            setupFallbackEqualizer()
        }
    }

    private fun setupFallbackEqualizer() {
        try {
            val eq = Equalizer(0, audioSessionId)
            val numBands = eq.numberOfBands.toInt()
            val minLevel = eq.bandLevelRange[0].toInt()
            val maxLevel = eq.bandLevelRange[1].toInt()

            for (b in 0 until numBands) {
                val bandIdx = b.toShort()
                val centerFreqHz = eq.getCenterFreq(bandIdx) / 1000
                val targetMb = when {
                    centerFreqHz < 230 -> -100
                    centerFreqHz in 1800..3800 -> 200
                    centerFreqHz > 7000 -> 80
                    else -> 0
                }.coerceIn(minLevel, maxLevel).toShort()
                eq.setBandLevel(bandIdx, targetMb)
            }
            equalizer = eq
        } catch (e: Exception) {
            Log.w(TAG, "Không thể khởi tạo Equalizer: ${e.message}")
        }
    }

    fun release() {
        try {
            dynamicsProcessing?.release()
        } catch (_: Exception) {}
        try {
            equalizer?.release()
        } catch (_: Exception) {}
        dynamicsProcessing = null
        equalizer = null
    }
}
