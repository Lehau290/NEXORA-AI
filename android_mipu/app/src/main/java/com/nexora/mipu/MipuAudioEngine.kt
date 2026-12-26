package com.nexora.mipu

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Hardware-integrated Android Microphone Engine:
 * - Native hardware AGC + NoiseSuppressor + AcousticEchoCanceler (when supported by phone chipset)
 * - Live real-time VU Mic Level meter (0..100) for visual feedback
 * - Whisper-sensitive adaptive VAD + Studio 28x Soft-Voice RMS AGC + Soft-Knee Limiter
 * - Parallel vi-VN + en-US Google Speech v2 L16 STT (zero beeps, works with screen OFF!)
 */
class MipuAudioEngine(private val context: Context) {

    companion object {
        const val SAMPLE_RATE = 16000
        const val BLOCK_SAMPLES = 800 // 50ms Turbo VAD frames (2x snappier end-of-turn detection!)
        const val BLOCK_SEC = 0.05f
        private const val GOOGLE_STT_KEY = "AIzaSyBOti4mM-6x9WDnZIjIeyEU21OpBXqWBgw"
    }

    private val sttExecutor = Executors.newFixedThreadPool(2)
    private val stopFlag = AtomicBoolean(false)

    @Volatile var ambientRms: Float = 0.0005f
    @Volatile var standbyThreshold: Float = 0.0020f
    @Volatile var convThreshold: Float = 0.0012f

    fun requestStop() {
        stopFlag.set(true)
    }

    fun resetStop() {
        stopFlag.set(false)
    }

    fun refreshAudioDeviceSummary(): String {
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

            val micLabel = when {
                inputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET } -> "Micro Bluetooth"
                inputs.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET } -> "Micro Tai nghe"
                else -> "Micro điện thoại"
            }
            val spkLabel = when {
                !MipuStateBus.forceSpeakerphone && outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET } -> "Loa Bluetooth"
                !MipuStateBus.forceSpeakerphone && outputs.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_USB_HEADSET } -> "Tai nghe dây"
                else -> "Loa ngoài"
            }
            val summary = "🎙️ $micLabel • 🔊 $spkLabel"
            MipuStateBus.audioDeviceInfo = summary
            summary
        } catch (_: Exception) {
            "🎙️ Micro máy • 🔊 Loa ngoài"
        }
    }

    private fun recomputeThresholds() {
        val sensitiveBoost = if (MipuStateBus.ultraSensitive) 1.0f else 1.6f
        standbyThreshold = (max(0.0015f, min(0.022f, ambientRms * 3.5f + 0.0007f)) * sensitiveBoost).coerceAtMost(0.030f)
        convThreshold = (max(0.0009f, min(0.016f, ambientRms * 2.5f + 0.0004f)) * sensitiveBoost).coerceAtMost(0.022f)
    }

    private data class MicSession(
        val record: AudioRecord,
        val agc: AutomaticGainControl?,
        val ns: NoiseSuppressor?,
        val aec: AcousticEchoCanceler?
    ) {
        fun release() {
            try { agc?.release() } catch (_: Exception) {}
            try { ns?.release() } catch (_: Exception) {}
            try { aec?.release() } catch (_: Exception) {}
            try { record.stop() } catch (_: Exception) {}
            try { record.release() } catch (_: Exception) {}
        }
    }

    @SuppressLint("MissingPermission")
    private fun openMicSession(): MicSession? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufBytes = max(minBuf * 2, BLOCK_SAMPLES * 2 * 4)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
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
                    val sid = rec.audioSessionId
                    val agc = try {
                        if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sid)?.apply { enabled = true } else null
                    } catch (_: Exception) { null }
                    val ns = try {
                        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sid)?.apply { enabled = true } else null
                    } catch (_: Exception) { null }
                    val aec = try {
                        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sid)?.apply { enabled = true } else null
                    } catch (_: Exception) { null }
                    return MicSession(rec, agc, ns, aec)
                }
                rec.release()
            } catch (_: Exception) {}
        }
        return null
    }

    private fun rmsToVuPercent(rms: Float): Int {
        if (rms <= 0.0001f) return 0
        // Logarithmic dB mapping (-68 dBFS -> 0%, -12 dBFS -> 100%) so even whispers clearly move the bar!
        val db = (20.0 * ln(rms.toDouble()) / ln(10.0)).toFloat()
        return (((db + 68f) / 56f) * 100f).toInt().coerceIn(0, 100)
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
        refreshAudioDeviceSummary()
        val session = openMicSession() ?: return
        try {
            session.record.startRecording()
            val blocks = max(4, (durationSec / BLOCK_SEC).toInt())
            val buf = ShortArray(BLOCK_SAMPLES)
            val rmsList = ArrayList<Float>(blocks)
            for (i in 0 until blocks) {
                if (stopFlag.get()) break
                val n = session.record.read(buf, 0, BLOCK_SAMPLES)
                if (n > 0) {
                    val (_, rms) = blockToCenteredFloatAndRms(buf, n)
                    rmsList.add(rms)
                    MipuStateBus.updateMicLevel(rmsToVuPercent(rms))
                }
            }
            if (rmsList.isNotEmpty()) {
                rmsList.sort()
                val p30Idx = (rmsList.size * 0.30f).toInt().coerceIn(0, rmsList.lastIndex)
                ambientRms = rmsList[p30Idx].coerceIn(0.0001f, 0.012f)
                recomputeThresholds()
                val fxInfo = buildList {
                    if (session.agc != null) add("AGC")
                    if (session.ns != null) add("NS")
                    if (session.aec != null) add("AEC")
                }.joinToString("+").ifEmpty { "SW-AGC" }
                MipuStateBus.log(
                    "Micro OK [$fxInfo] (nền=${"%.5f".format(ambientRms)}, chờ=${"%.4f".format(standbyThreshold)}, nói=${"%.4f".format(convThreshold)})"
                )
            }
        } catch (e: Exception) {
            MipuStateBus.log("Lỗi hiệu chuẩn micro: ${e.message}")
        } finally {
            session.release()
            MipuStateBus.updateMicLevel(0)
        }
    }

    /** Record 2.5 seconds of enhanced microphone audio for immediate Mic + Speaker self-test! */
    fun recordTestSample(seconds: Float = 2.6f): Pair<ByteArray, Float> {
        val session = openMicSession() ?: return Pair(ByteArray(0), 0f)
        val blocks = ArrayList<FloatArray>()
        var peakRms = 0f
        try {
            session.record.startRecording()
            val totalBlocks = (seconds / BLOCK_SEC).toInt().coerceAtLeast(10)
            val buf = ShortArray(BLOCK_SAMPLES)
            for (i in 0 until totalBlocks) {
                val n = session.record.read(buf, 0, BLOCK_SAMPLES)
                if (n > 0) {
                    val (floats, rms) = blockToCenteredFloatAndRms(buf, n)
                    blocks.add(floats)
                    if (rms > peakRms) peakRms = rms
                    MipuStateBus.updateMicLevel(rmsToVuPercent(rms))
                }
            }
        } catch (_: Exception) {
        } finally {
            session.release()
            MipuStateBus.updateMicLevel(0)
        }
        val pcm = enhanceSoftVoiceToPcm16(blocks, convThreshold * 0.65f)
        return Pair(pcm, peakRms)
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

        val padSamples = (SAMPLE_RATE * 0.10f).toInt()
        val outBytes = ByteArray((total + padSamples * 2) * 2)
        var bytePos = padSamples * 2
        for (i in pcm.indices) {
            val s = (pcm[i] * 32767.0f).toInt().coerceIn(-32768, 32767)
            outBytes[bytePos++] = (s and 0xFF).toByte()
            outBytes[bytePos++] = ((s shr 8) and 0xFF).toByte()
        }
        return outBytes
    }

    fun transcribePcm(pcmBytes: ByteArray, lang: String = "vi-VN", maxAlts: Int = 6): List<String> {
        return googleSttAlts(pcmBytes, lang, maxAlts)
    }

    private fun googleSttAlts(pcmBytes: ByteArray, lang: String, maxAlts: Int = 8): List<String> {
        return try {
            val url = "https://www.google.com/speech-api/v2/recognize?client=chromium&lang=$lang&key=$GOOGLE_STT_KEY&pFilter=0"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                .post(pcmBytes.toRequestBody("audio/l16; rate=$SAMPLE_RATE".toMediaType()))
                .build()
            MipuHttpClient.fast.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body?.string() ?: return emptyList()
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
                results
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Real-Time AEC Barge-In Interrupt Monitor:
     * Watches for sustained human speech while Mipu is speaking long replies so user can cut in
     * anytime ("Thôi được rồi", "Dừng lại", "Mipu ơi"...) without waiting for Mipu to finish!
     * Returns a stop() lambda to cleanly release the mic when playback ends.
     */
    @SuppressLint("MissingPermission")
    fun startBargeInWatch(onInterrupt: () -> Unit): () -> Unit {
        val active = AtomicBoolean(true)
        val thread = Thread({
            var rec: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val bufBytes = max(minBuf * 2, BLOCK_SAMPLES * 2 * 4)
                val r = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
                if (r.state != AudioRecord.STATE_INITIALIZED) {
                    r.release()
                    return@Thread
                }
                rec = r
                val sid = r.audioSessionId
                aec = try { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sid)?.apply { enabled = true } else null } catch (_: Exception) { null }
                ns = try { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sid)?.apply { enabled = true } else null } catch (_: Exception) { null }
                r.startRecording()

                val buf = ShortArray(BLOCK_SAMPLES)
                val bleedSamples = ArrayList<Float>(10)
                var frames = 0
                var bleedFloor = 0.045f
                var hits = 0

                while (active.get() && !stopFlag.get()) {
                    val n = r.read(buf, 0, BLOCK_SAMPLES)
                    if (n <= 0) {
                        Thread.sleep(25)
                        continue
                    }
                    val (_, rms) = blockToCenteredFloatAndRms(buf, n)
                    frames++
                    // First 500ms (10 frames): measure Mipu's own speaker bleed to calibrate a safe override floor!
                    if (frames <= 10) {
                        bleedSamples.add(rms)
                        if (frames == 10 && bleedSamples.isNotEmpty()) {
                            bleedSamples.sort()
                            val p75 = bleedSamples[(bleedSamples.size * 0.75f).toInt().coerceIn(0, bleedSamples.lastIndex)]
                            bleedFloor = max(convThreshold * 4.5f, p75 * 2.15f).coerceIn(0.022f, 0.16f)
                        }
                        continue
                    }
                    if (rms > bleedFloor) {
                        hits++
                        if (hits >= 4) { // 200ms sustained human voice cutting over Mipu!
                            active.set(false)
                            MipuStateBus.log("✋ Phát hiện chủ nhân ngắt lời (Barge-In) -> dừng nói & nghe ngay!")
                            onInterrupt()
                            break
                        }
                    } else {
                        hits = 0
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { aec?.release() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                try { rec?.stop() } catch (_: Exception) {}
                try { rec?.release() } catch (_: Exception) {}
            }
        }, "MipuBargeInWatch").apply { start() }

        return {
            active.set(false)
            try { thread.interrupt() } catch (_: Exception) {}
        }
    }

    fun listenOnce(
        waitTimeoutSec: Float = 12.0f,
        maxPhraseSec: Float = 9.0f,
        silenceStopSec: Float = 0.42f,
        isStandby: Boolean = true,
        bilingual: Boolean = false
    ): List<String> {
        if (stopFlag.get()) return emptyList()
        refreshAudioDeviceSummary()
        val session = openMicSession() ?: run {
            Thread.sleep(800)
            return emptyList()
        }

        val speechBlocks = ArrayList<FloatArray>()
        val preBuffer = ArrayDeque<FloatArray>(11)
        var started = false
        var activeBlocks = 0
        var silentSec = 0f
        var waitSec = 0f
        var phraseSec = 0f

        recomputeThresholds()
        var triggerThr = if (isStandby) standbyThreshold else convThreshold
        var releaseThr = triggerThr * 0.65f

        try {
            session.record.startRecording()
            val readBuf = ShortArray(BLOCK_SAMPLES)
            while (!stopFlag.get()) {
                val n = session.record.read(readBuf, 0, BLOCK_SAMPLES)
                if (n <= 0) {
                    Thread.sleep(20)
                    continue
                }
                val (floats, rms) = blockToCenteredFloatAndRms(readBuf, n)
                MipuStateBus.updateMicLevel(rmsToVuPercent(rms))

                if (!started) {
                    if (preBuffer.size >= 10) preBuffer.removeFirst()
                    preBuffer.addLast(floats)
                    if (rms > triggerThr) {
                        started = true
                        activeBlocks = 1
                        speechBlocks.addAll(preBuffer)
                        phraseSec = speechBlocks.size * BLOCK_SEC
                    } else {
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
            session.release()
            MipuStateBus.updateMicLevel(0)
        }

        if (stopFlag.get() || speechBlocks.isEmpty() || phraseSec < 0.22f || activeBlocks < 3) {
            return emptyList()
        }

        val pcmBytes = enhanceSoftVoiceToPcm16(speechBlocks, releaseThr)
        if (pcmBytes.isEmpty()) return emptyList()

        return try {
            if (isStandby || bilingual) {
                val fVi = sttExecutor.submit(Callable { googleSttAlts(pcmBytes, "vi-VN", 8) })
                val fEn = if (bilingual || phraseSec <= 3.5f) {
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
        MipuStateBus.updateMicLevel(0)
        sttExecutor.shutdownNow()
    }
}
