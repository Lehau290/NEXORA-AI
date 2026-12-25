package com.nexora.mipu

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Silent, zero-beep raw AudioRecord VAD + Whisper-Sensitive Soft-Voice RMS AGC (up to 28x)
 * + Parallel vi-VN & en-US Speech Recognition. Works 24/7 in background & with screen OFF!
 */
class MipuAudioEngine {

    companion object {
        const val SAMPLE_RATE = 16000
        const val BLOCK_SAMPLES = 1600 // 100ms per block
        const val BLOCK_SEC = 0.10f
        private const val GOOGLE_STT_KEY = "AIzaSyBOti4mM-6x9WDnZIjIeyEU21OpBXqWBgw"
    }

    private val sttExecutor = Executors.newFixedThreadPool(2)
    private val stopFlag = AtomicBoolean(false)

    @Volatile var ambientRms: Float = 0.0005f
    @Volatile var standbyThreshold: Float = 0.0022f
    @Volatile var convThreshold: Float = 0.0014f

    fun requestStop() {
        stopFlag.set(true)
    }

    fun resetStop() {
        stopFlag.set(false)
    }

    private fun recomputeThresholds() {
        val sensitiveBoost = if (MipuStateBus.ultraSensitive) 1.0f else 1.6f
        standbyThreshold = (max(0.0016f, min(0.022f, ambientRms * 3.6f + 0.0008f)) * sensitiveBoost).coerceAtMost(0.030f)
        convThreshold = (max(0.0010f, min(0.016f, ambientRms * 2.6f + 0.0005f)) * sensitiveBoost).coerceAtMost(0.022f)
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufBytes = max(minBuf * 2, BLOCK_SAMPLES * 2 * 4)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            } catch (_: Exception) {}
        }
        return null
    }

    private fun blockToCenteredFloatAndRms(shortBuf: ShortArray, count: Int): Pair<FloatArray, Float> {
        val out = FloatArray(count)
        var sum = 0.0
        for (i in 0 until count) {
            val v = shortBuf[i] / 32768.0f
            out[i] = v
            sum += v
        }
        val mean = (sum / max(1, count)).toFloat()
        var sqSum = 0.0
        for (i in 0 until count) {
            val c = out[i] - mean
            out[i] = c
            sqSum += (c * c)
        }
        val rms = sqrt(sqSum / max(1, count)).toFloat()
        return Pair(out, rms)
    }

    fun calibrateNoise(durationSec: Float = 0.8f) {
        val rec = createAudioRecord() ?: return
        try {
            rec.startRecording()
            val blocks = max(4, (durationSec / BLOCK_SEC).toInt())
            val buf = ShortArray(BLOCK_SAMPLES)
            val rmsList = ArrayList<Float>(blocks)
            for (i in 0 until blocks) {
                if (stopFlag.get()) break
                val n = rec.read(buf, 0, BLOCK_SAMPLES)
                if (n > 0) {
                    val (_, rms) = blockToCenteredFloatAndRms(buf, n)
                    rmsList.add(rms)
                }
            }
            if (rmsList.isNotEmpty()) {
                rmsList.sort()
                val p30Idx = (rmsList.size * 0.30f).toInt().coerceIn(0, rmsList.lastIndex)
                ambientRms = rmsList[p30Idx].coerceIn(0.0001f, 0.012f)
                recomputeThresholds()
                MipuStateBus.log(
                    "Hiệu chuẩn micro siêu nhạy xong (nền=${"%.5f".format(ambientRms)}, chờ=${"%.4f".format(standbyThreshold)}, nói=${"%.4f".format(convThreshold)})"
                )
            }
        } catch (e: Exception) {
            MipuStateBus.log("Lỗi hiệu chuẩn micro: ${e.message}")
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
        }
    }

    private fun enhanceSoftVoiceToPcm16(blocks: List<FloatArray>, releaseThr: Float): ByteArray {
        val total = blocks.sumOf { it.size }
        if (total == 0) return ByteArray(0)
        val pcm = FloatArray(total)
        var pos = 0
        var sum = 0.0
        for (b in blocks) {
            for (v in b) {
                pcm[pos++] = v
                sum += v
            }
        }
        val mean = (sum / total).toFloat()
        for (i in pcm.indices) pcm[i] -= mean

        // Compute 75th-percentile active-block RMS (ignores silence & keyboard/touch clicks!)
        val activeRms = ArrayList<Float>()
        val allRms = ArrayList<Float>()
        var idx = 0
        while (idx + BLOCK_SAMPLES <= total) {
            var sq = 0.0
            for (j in 0 until BLOCK_SAMPLES) {
                val x = pcm[idx + j]
                sq += x * x
            }
            val r = sqrt(sq / BLOCK_SAMPLES).toFloat()
            allRms.add(r)
            if (r >= releaseThr * 0.85f) activeRms.add(r)
            idx += BLOCK_SAMPLES
        }
        val speechRms = if (activeRms.isNotEmpty()) {
            activeRms.sort()
            activeRms[(activeRms.size * 0.75f).toInt().coerceIn(0, activeRms.lastIndex)]
        } else {
            allRms.maxOrNull() ?: 0f
        }

        // Studio soft-voice RMS AGC: boosts whispers cleanly up to 28x (+29dB) -> target -19 dBFS (0.11 RMS)
        if (speechRms >= 0.00045f) {
            val gain = min(28.0f, 0.11f / speechRms)
            if (gain > 1.10f) {
                for (i in pcm.indices) pcm[i] *= gain
            }
        }

        // Smooth soft-knee limiter above 0.72: 100% linear on speech, zero harsh clipping on spikes
        for (i in pcm.indices) {
            val ax = abs(pcm[i])
            if (ax > 0.72f) {
                pcm[i] = sign(pcm[i]) * (0.72f + 0.22f * tanh(((ax - 0.72f) / 0.22f).toDouble()).toFloat())
            }
        }

        // Add 180ms silence padding at both ends and encode as little-endian 16-bit PCM
        val padSamples = (SAMPLE_RATE * 0.18f).toInt()
        val outBytes = ByteArray((total + padSamples * 2) * 2)
        var bytePos = padSamples * 2
        for (i in pcm.indices) {
            val s = (pcm[i] * 32767.0f).toInt().coerceIn(-32768, 32767)
            outBytes[bytePos++] = (s and 0xFF).toByte()
            outBytes[bytePos++] = ((s shr 8) and 0xFF).toByte()
        }
        return outBytes
    }

    private fun googleSttAlts(pcmBytes: ByteArray, lang: String, maxAlts: Int = 8): List<String> {
        var conn: HttpURLConnection? = null
        try {
            val url = URL("https://www.google.com/speech-api/v2/recognize?client=chromium&lang=$lang&key=$GOOGLE_STT_KEY&pFilter=0")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 7000
                setRequestProperty("Content-Type", "audio/l16; rate=$SAMPLE_RATE")
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
            }
            conn.outputStream.use { os ->
                os.write(pcmBytes)
                os.flush()
            }
            if (conn.responseCode != 200) return emptyList()
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val results = ArrayList<String>()
            for (line in body.lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                try {
                    val json = JSONObject(trimmed)
                    val resArr = json.optJSONArray("result") ?: continue
                    if (resArr.length() == 0) continue
                    val idx = json.optInt("result_index", 0).coerceIn(0, resArr.length() - 1)
                    val alts = resArr.getJSONObject(idx).optJSONArray("alternative") ?: continue
                    val cap = min(alts.length(), maxAlts)
                    for (i in 0 until cap) {
                        val t = alts.getJSONObject(i).optString("transcript", "").trim()
                        if (t.isNotEmpty()) results.add(t)
                    }
                    if (results.isNotEmpty()) break
                } catch (_: Exception) {}
            }
            return results
        } catch (_: Exception) {
            return emptyList()
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Record one utterance silently via raw AudioRecord and transcribe via Google STT.
     * Returns list of ranked alternatives (empty if silence or stopped).
     */
    fun listenOnce(
        waitTimeoutSec: Float = 12.0f,
        maxPhraseSec: Float = 9.0f,
        silenceStopSec: Float = 0.72f,
        isStandby: Boolean = true
    ): List<String> {
        if (stopFlag.get()) return emptyList()
        val rec = createAudioRecord() ?: run {
            Thread.sleep(800)
            return emptyList()
        }

        val speechBlocks = ArrayList<FloatArray>()
        val preBuffer = ArrayDeque<FloatArray>(7)
        var started = false
        var activeBlocks = 0
        var silentSec = 0f
        var waitSec = 0f
        var phraseSec = 0f

        recomputeThresholds()
        var triggerThr = if (isStandby) standbyThreshold else convThreshold
        var releaseThr = triggerThr * 0.65f

        try {
            rec.startRecording()
            val readBuf = ShortArray(BLOCK_SAMPLES)
            while (!stopFlag.get()) {
                val n = rec.read(readBuf, 0, BLOCK_SAMPLES)
                if (n <= 0) {
                    Thread.sleep(30)
                    continue
                }
                val (floats, rms) = blockToCenteredFloatAndRms(readBuf, n)
                if (!started) {
                    if (preBuffer.size >= 6) preBuffer.removeFirst()
                    preBuffer.addLast(floats)
                    if (rms > triggerThr) {
                        started = true
                        activeBlocks = 1
                        speechBlocks.addAll(preBuffer)
                        phraseSec = speechBlocks.size * BLOCK_SEC
                    } else {
                        // Gentle live ambient tracking
                        if (rms < triggerThr * 0.85f) {
                            ambientRms = (ambientRms * 0.96f + rms * 0.04f).coerceIn(0.0001f, 0.012f)
                            recomputeThresholds()
                            triggerThr = if (isStandby) standbyThreshold else convThreshold
                            releaseThr = triggerThr * 0.65f
                        }
                        waitSec += BLOCK_SEC
                        if (waitSec >= waitTimeoutSec) return emptyList()
                    }
                } else {
                    speechBlocks.add(floats)
                    phraseSec += BLOCK_SEC
                    if (rms >= releaseThr) {
                        activeBlocks++
                        silentSec = 0f
                    } else {
                        silentSec += BLOCK_SEC
                    }
                    if (silentSec >= silenceStopSec || phraseSec >= maxPhraseSec) {
                        break
                    }
                }
            }
        } catch (e: Exception) {
            MipuStateBus.log("Micro đang tự khởi tạo lại: ${e.message}")
            Thread.sleep(600)
            return emptyList()
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
        }

        if (stopFlag.get() || speechBlocks.isEmpty() || phraseSec < 0.25f || activeBlocks < 2) {
            return emptyList()
        }

        val pcmBytes = enhanceSoftVoiceToPcm16(speechBlocks, releaseThr)
        if (pcmBytes.isEmpty()) return emptyList()

        return try {
            if (isStandby) {
                val fVi = sttExecutor.submit(Callable { googleSttAlts(pcmBytes, "vi-VN", 8) })
                val fEn = if (phraseSec <= 3.5f) {
                    sttExecutor.submit(Callable { googleSttAlts(pcmBytes, "en-US", 5) })
                } else null
                val vi = fVi.get(7, TimeUnit.SECONDS)
                val en = fEn?.get(7, TimeUnit.SECONDS) ?: emptyList()
                val merged = ArrayList<String>()
                val seen = HashSet<String>()
                for (item in vi + en) {
                    val key = item.lowercase()
                    if (seen.add(key)) merged.add(item)
                }
                merged
            } else {
                googleSttAlts(pcmBytes, "vi-VN", 4)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun shutdown() {
        stopFlag.set(true)
        sttExecutor.shutdownNow()
    }
}
