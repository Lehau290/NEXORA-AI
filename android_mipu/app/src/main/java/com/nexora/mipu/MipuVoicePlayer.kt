package com.nexora.mipu

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Ultra-Sweet 4-Tier Vietnamese Female Voice Engine (Realme C53 & Xiaomi Redmi Pad 2 9.7):
 * - Tier 1 (Primary 0-Server): Direct Gemini 2.5 Native Expressive Sweet Female Voice ("Leda" 24kHz HD WAV!)
 *   using the user's saved Direct Gemini Key -> genuine soft, warm, affectionate human Vietnamese voice!
 * - Tier 2: Warm NEXORA Cloud /api/siri/tts (sweet_vi)
 * - Tier 3 (Instant 0-Server Fallback): Google Female Vietnamese MP3 tuned with sweet gentle pitch (1.07x) & soft cadence (0.96x)
 * - Tier 4 (100% Offline Fallback): Native Android Female Vietnamese TextToSpeech (pitch 1.12x, rate 0.95x)
 */
class MipuVoicePlayer(private val context: Context) {

    companion object {
        const val GREETING_TEXT = "Dạ, chủ nhân có yêu cầu gì ạ?"
        private const val CLOUD_TTS_URL = "https://nexora-ai-sprb.onrender.com/api/siri/tts"
        private const val GEMINI_TTS_SAMPLE_RATE = 24000
    }

    private val ttsPool = Executors.newFixedThreadPool(2)
    private val cacheDir = File(context.cacheDir, "mipu_tts_cute_v4").apply { mkdirs() }
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    @Volatile private var activePlayer: MediaPlayer? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var cancelled = false

    // Tier 4: Native Android TTS engine initialized once in background (guaranteed offline fallback!)
    @Volatile private var androidTts: TextToSpeech? = null
    @Volatile private var androidTtsReady = false

    init {
        initNativeAndroidTts()
    }

    private fun getSavedDirectGeminiKey(): String {
        return try {
            context.getSharedPreferences(MipuBackgroundService.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(MipuBrain.PREF_DIRECT_GEMINI_KEY, "")?.trim() ?: ""
        } catch (_: Exception) { "" }
    }

    private fun initNativeAndroidTts() {
        try {
            androidTts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val tts = androidTts ?: return@TextToSpeech
                    val vi = Locale("vi", "VN")
                    tts.language = vi
                    // Extra cute bright youthful female cadence
                    tts.setPitch(1.22f)
                    tts.setSpeechRate(1.03f)
                    try {
                        val voices = tts.voices
                        val femaleVi = voices?.firstOrNull { v ->
                            v.locale.language.equals("vi", true) &&
                                !v.name.lowercase().contains("male") &&
                                (v.name.lowercase().contains("female") || v.name.lowercase().contains("vnm-x-vie") || v.name.lowercase().contains("network"))
                        }
                        if (femaleVi != null) tts.voice = femaleVi
                    } catch (_: Exception) {}
                    androidTtsReady = true
                }
            }
        } catch (_: Exception) {}
    }

    /** Ensure phone speaker is properly routed (never stuck on tiny earpiece or muted at 0%). */
    fun preparePhoneSpeaker(ensureMinVolume: Boolean = false) {
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = MipuStateBus.forceSpeakerphone
            if (ensureMinVolume) {
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (curVol == 0) {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol * 65) / 100, 0)
                }
            }
        } catch (_: Exception) {}
    }

    fun preloadCommonPhrasesAsync() {
        ttsPool.submit {
            val phrases = listOf(
                GREETING_TEXT,
                "Dạ, em Mipu tạm nghỉ chờ chủ nhân nhé! Khi nào cần chủ nhân cứ gọi Hey Mipu ạ.",
                "Dạ em đã tăng âm lượng lên cho chủ nhân rồi ạ.",
                "Dạ em đã giảm âm lượng xuống cho chủ nhân rồi ạ.",
                "Dạ em đã bật đèn pin cho chủ nhân rồi ạ!",
                "Dạ em đã tắt đèn pin rồi ạ!"
            )
            for (p in phrases) {
                try { fetchTtsFile(p) } catch (_: Exception) {}
            }
        }
    }

    private fun md5Short(text: String): String {
        val md = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return md.joinToString("") { "%02x".format(it) }.take(16)
    }

    fun cleanForSpeech(raw: String): String {
        return raw
            .replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("(\\d+)\\.(\\d+)\\s*°\\s*[Cc]\\b"), "$1 phẩy $2 độ")
            .replace(Regex("(\\d+)\\s*°\\s*[Cc]\\b"), "$1 độ")
            .replace("°C", " độ")
            .replace("°", " độ")
            .replace("%", " phần trăm")
            .replace(Regex("\\bkm/h\\b", RegexOption.IGNORE_CASE), " ki lô mét giờ")
            .replace(Regex("\\bTP\\.?\\s*HCM\\b", RegexOption.IGNORE_CASE), "thành phố Hồ Chí Minh")
            .replace(Regex("[#*_~>`|\\[\\]•📍⛅🌤️☀️🌧️⛈️🌫️🌦️🎙️📞⏰🌸💬♾️]"), " ")
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /** Gentle +5.5% bright youthful cute sparkle resample -> standard 24kHz PCM (100% hardware-safe!). */
    private fun resampleCutePcm16(pcm: ByteArray, factor: Float = 1.055f): ByteArray {
        val nIn = pcm.size / 2
        if (nIn < 4 || factor <= 1.005f) return pcm
        val nOut = (nIn / factor).toInt().coerceAtLeast(2)
        val out = ByteArray(nOut * 2)
        val maxIdx = nIn - 1
        for (i in 0 until nOut) {
            val pos = i * factor
            val idx = pos.toInt()
            val sample: Int = if (idx >= maxIdx) {
                val lo = pcm[maxIdx * 2].toInt() and 0xFF
                val hi = pcm[maxIdx * 2 + 1].toInt()
                ((hi shl 8) or lo).toShort().toInt()
            } else {
                val lo0 = pcm[idx * 2].toInt() and 0xFF
                val hi0 = pcm[idx * 2 + 1].toInt()
                val s0 = ((hi0 shl 8) or lo0).toShort().toInt()
                val lo1 = pcm[(idx + 1) * 2].toInt() and 0xFF
                val hi1 = pcm[(idx + 1) * 2 + 1].toInt()
                val s1 = ((hi1 shl 8) or lo1).toShort().toInt()
                val frac = pos - idx
                (s0 + (s1 - s0) * frac).toInt()
            }
            out[i * 2] = (sample and 0xFF).toByte()
            out[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int = GEMINI_TTS_SAMPLE_RATE): ByteArray {
        val cutePcm = resampleCutePcm16(pcm, 1.055f)
        val totalDataLen = cutePcm.size + 36
        val byteRate = sampleRate * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(1) // Mono
            putInt(sampleRate)
            putInt(byteRate)
            putShort(2) // Block align
            putShort(16) // Bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(cutePcm.size)
        }.array()
        val out = ByteArrayOutputStream(44 + cutePcm.size)
        out.write(header)
        out.write(cutePcm)
        return out.toByteArray()
    }

    /** Tier 1: Direct Phone -> Gemini 2.5 Native Expressive Super-Cute Female Voice (Zephyr 24kHz HD WAV, 0-Server!). */
    private fun downloadGeminiSweetWav(clean: String, apiKey: String, targetWav: File): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val prompt = "Say in a super cute, bright, bubbly, playful, sweet smiling young Vietnamese girl voice: ${clean.take(360)}"
            val payload = JSONObject().apply {
                put("contents", JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                ))
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().put(
                        "voiceConfig",
                        JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Zephyr"))
                    ))
                })
            }.toString()

            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent?key=${URLEncoder.encode(apiKey, "UTF-8")}")
            val c = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3500
                readTimeout = 7500
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn = c
            c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (c.responseCode != 200) return false
            val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parts = JSONObject(body).optJSONArray("candidates")
                ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: return false
            for (i in 0 until parts.length()) {
                val b64 = parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data", "") ?: ""
                if (b64.length > 200) {
                    val pcm = Base64.decode(b64, Base64.DEFAULT)
                    if (pcm.size >= 1600) {
                        val wav = wrapPcmAsWav(pcm, GEMINI_TTS_SAMPLE_RATE)
                        FileOutputStream(targetWav).use { it.write(wav) }
                        return targetWav.exists() && targetWav.length() > 1600
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun downloadCloudNexoraTts(clean: String, baseFile: File): File? {
        var conn: HttpURLConnection? = null
        return try {
            val body = JSONObject().apply {
                put("text", clean.take(280))
                put("style", "sweet_vi")
                put("lang", "vi-VN")
            }.toString()
            val c = (URL(CLOUD_TTS_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3500
                readTimeout = 6500
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn = c
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (c.responseCode != 200) return null
            val isWav = (c.contentType ?: "").lowercase().contains("wav")
            val outFile = File(baseFile.parentFile, baseFile.nameWithoutExtension + if (isWav) ".wav" else ".mp3")
            c.inputStream.use { inp ->
                FileOutputStream(outFile).use { out -> inp.copyTo(out) }
            }
            if (outFile.exists() && outFile.length() > 500) outFile else null
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun downloadGoogleTts(clean: String, targetFile: File): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val q = URLEncoder.encode(clean.take(200), "UTF-8")
            val url = URL("https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=vi&q=$q")
            val c = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4500
                readTimeout = 6000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
            }
            conn = c
            if (c.responseCode != 200) return false
            c.inputStream.use { inp ->
                FileOutputStream(targetFile).use { out -> inp.copyTo(out) }
            }
            targetFile.exists() && targetFile.length() > 500
        } catch (_: Exception) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun fetchTtsFile(sentence: String): File? {
        val clean = cleanForSpeech(sentence)
        if (clean.isEmpty()) return null
        val isCacheable = clean.length <= 180
        val baseKey = if (isCacheable) "sweet_${md5Short(clean)}" else "tmp_${System.currentTimeMillis()}_${Thread.currentThread().id}"
        val wavFile = File(cacheDir, "$baseKey.wav")
        val mp3File = File(cacheDir, "$baseKey.mp3")

        // Instant 0ms cache hit for sweet HD WAV!
        if (isCacheable && wavFile.exists() && wavFile.length() > 2000) return wavFile

        // Tier 1: Direct Gemini 2.5 Sweet Female Voice ("Leda" 24kHz HD!)
        val directKey = getSavedDirectGeminiKey()
        if (directKey.length >= 20) {
            if (downloadGeminiSweetWav(clean, directKey, wavFile)) return wavFile
        }

        // Instant cache hit for fallback MP3 if already cached
        if (isCacheable && mp3File.exists() && mp3File.length() > 800) return mp3File

        // Tier 2: Cloud Sweet Voice (if no direct key saved on phone)
        if (directKey.length < 20) {
            downloadCloudNexoraTts(clean, wavFile)?.let { return it }
        }

        // Tier 3: Instant 0-Server Google Female MP3 (played with sweet gentle pitch + soft cadence)
        if (downloadGoogleTts(clean, mp3File)) return mp3File
        return null
    }

    private fun buildSpeakerAttributes(): AudioAttributes {
        return AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private fun requestFocus(): AudioFocusRequest? {
        val attrs = buildSpeakerAttributes()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .build()
            audioManager.requestAudioFocus(req)
            req
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            null
        }
    }

    private fun abandonFocus(req: AudioFocusRequest?) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && req != null) {
                audioManager.abandonAudioFocusRequest(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
    }

    /** Play 24kHz HD Sweet WAV via AudioTrack MODE_STREAM with smooth 10ms fade-in/fade-out (zero click!). */
    private fun playWav24kOnce(file: File): Boolean {
        if (cancelled || !file.exists() || file.length() <= 44) return false
        var track: AudioTrack? = null
        return try {
            val allBytes = file.readBytes()
            if (allBytes.size <= 44) return false
            val pcmLen = (allBytes.size - 44) and -2
            if (pcmLen < 320) return false
            val pcm = ByteArray(pcmLen)
            System.arraycopy(allBytes, 44, pcm, 0, pcmLen)

            // Apply gentle 10ms fade-in & fade-out on 16-bit LE samples so speaker starts/stops silky smooth
            val totalSamples = pcmLen / 2
            val fadeSamples = min(GEMINI_TTS_SAMPLE_RATE / 100, totalSamples / 4)
            if (fadeSamples > 1) {
                for (i in 0 until fadeSamples) {
                    val g = i.toFloat() / fadeSamples.toFloat()
                    val lo1 = pcm[i * 2].toInt() and 0xFF
                    val hi1 = pcm[i * 2 + 1].toInt()
                    val s1 = (((hi1 shl 8) or lo1).toShort().toFloat() * g).toInt().toShort()
                    pcm[i * 2] = (s1.toInt() and 0xFF).toByte()
                    pcm[i * 2 + 1] = ((s1.toInt() shr 8) and 0xFF).toByte()

                    val tailIdx = totalSamples - 1 - i
                    val lo2 = pcm[tailIdx * 2].toInt() and 0xFF
                    val hi2 = pcm[tailIdx * 2 + 1].toInt()
                    val s2 = (((hi2 shl 8) or lo2).toShort().toFloat() * g).toInt().toShort()
                    pcm[tailIdx * 2] = (s2.toInt() and 0xFF).toByte()
                    pcm[tailIdx * 2 + 1] = ((s2.toInt() shr 8) and 0xFF).toByte()
                }
            }

            val minBuf = AudioTrack.getMinBufferSize(
                GEMINI_TTS_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(8192)

            val t = AudioTrack.Builder()
                .setAudioAttributes(buildSpeakerAttributes())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(GEMINI_TTS_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = t
            activeTrack = t
            t.setVolume(1.0f)
            t.play()

            var offset = 0
            val chunkSize = 4096
            while (offset < pcm.size && !cancelled) {
                val n = min(chunkSize, pcm.size - offset)
                val written = t.write(pcm, offset, n)
                if (written <= 0) break
                offset += written
            }
            if (!cancelled) {
                try { Thread.sleep(120L) } catch (_: InterruptedException) {}
            }
            !cancelled
        } catch (_: Exception) {
            false
        } finally {
            activeTrack = null
            try { track?.stop() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
        }
    }

    private fun playMp3Once(file: File, applySweetPitch: Boolean): Boolean {
        if (cancelled || !file.exists()) return false
        val latch = CountDownLatch(1)
        var succeeded = false
        val mp = MediaPlayer()
        activePlayer = mp
        try {
            mp.setAudioAttributes(buildSpeakerAttributes())
            mp.setVolume(1.0f, 1.0f)
            mp.setDataSource(file.absolutePath)
            mp.prepare()
            mp.setOnCompletionListener {
                succeeded = true
                latch.countDown()
            }
            mp.setOnErrorListener { _, _, _ ->
                succeeded = false
                latch.countDown()
                true
            }
            mp.start()
            if (applySweetPitch) {
                try {
                    // Super-cute lively bright youthful tone (+13% pitch) + cheerful cadence (1.03x speed)
                    mp.playbackParams = PlaybackParams().setPitch(1.13f).setSpeed(1.03f)
                } catch (_: Exception) {}
            }
            latch.await(25, TimeUnit.SECONDS)
        } catch (_: Exception) {
            succeeded = false
            latch.countDown()
        } finally {
            activePlayer = null
            try { mp.stop() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
        }
        return succeeded
    }

    fun playMp3Blocking(file: File, manageFocus: Boolean = true): Boolean {
        if (cancelled || !file.exists()) return false
        if (manageFocus) preparePhoneSpeaker(ensureMinVolume = true)
        val focusReq = if (manageFocus) requestFocus() else null
        val ok = try {
            if (file.name.endsWith(".wav", ignoreCase = true)) {
                playWav24kOnce(file)
            } else {
                playMp3Once(file, applySweetPitch = true) || (!cancelled && playMp3Once(file, applySweetPitch = false))
            }
        } finally {
            if (manageFocus) abandonFocus(focusReq)
            if (file.name.startsWith("tmp_")) {
                try { file.delete() } catch (_: Exception) {}
            }
        }
        return ok
    }

    /** Tier 4 Guaranteed Offline Speaker Fallback: Native Android Vietnamese Female TTS. */
    private fun speakNativeAndroidTtsBlocking(text: String) {
        if (cancelled || !androidTtsReady) return
        val tts = androidTts ?: return
        preparePhoneSpeaker(ensureMinVolume = true)
        val focusReq = requestFocus()
        val latch = CountDownLatch(1)
        val uid = "mipu_${System.currentTimeMillis()}"
        try {
            tts.setAudioAttributes(buildSpeakerAttributes())
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { latch.countDown() }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { latch.countDown() }
            })
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            tts.speak(text.take(400), TextToSpeech.QUEUE_FLUSH, params, uid)
            latch.await(20, TimeUnit.SECONDS)
        } catch (_: Exception) {
        } finally {
            abandonFocus(focusReq)
        }
    }

    /** Play raw 16kHz 16-bit PCM directly through phone speaker (used by Mic + Speaker Hardware Test!). */
    fun playRawPcm16Blocking(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        preparePhoneSpeaker(ensureMinVolume = true)
        val focusReq = requestFocus()
        try {
            val sr = MipuAudioEngine.SAMPLE_RATE
            val track = AudioTrack.Builder()
                .setAudioAttributes(buildSpeakerAttributes())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(pcmBytes.size.coerceAtLeast(3200))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcmBytes, 0, pcmBytes.size)
            track.setVolume(1.0f)
            track.play()
            val durMs = ((pcmBytes.size / 2L) * 1000L) / sr
            Thread.sleep(durMs + 120L)
            track.stop()
            track.release()
        } catch (_: Exception) {
        } finally {
            abandonFocus(focusReq)
        }
    }

    fun stopSpeaking() {
        cancelled = true
        try {
            activeTrack?.stop()
            activeTrack?.release()
        } catch (_: Exception) {}
        activeTrack = null
        try {
            activePlayer?.stop()
            activePlayer?.release()
        } catch (_: Exception) {}
        activePlayer = null
        try { androidTts?.stop() } catch (_: Exception) {}
    }

    fun speakBlocking(text: String) {
        cancelled = false
        val clean = cleanForSpeech(text)
        if (clean.isEmpty()) return
        val sentences = splitSentences(clean.take(650), 240)
        if (sentences.size == 1) {
            val f = fetchTtsFile(sentences[0])
            if (f != null && !cancelled && playMp3Blocking(f)) return
            if (!cancelled) speakNativeAndroidTtsBlocking(sentences[0])
            return
        }
        val stream = createStreamSpeaker()
        for (s in sentences) stream.enqueue(s)
        stream.finish()
    }

    /** Split ONLY on complete sentence endings (. ! ? \n) — never chop mid-comma! */
    private fun splitSentences(text: String, maxLen: Int): List<String> {
        val parts = text.split(Regex("(?<=[.!?\\n])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        val chunks = ArrayList<String>()
        var buf = ""
        for (p in parts) {
            if (buf.length + p.length + 1 <= maxLen) {
                buf = if (buf.isEmpty()) p else "$buf $p"
            } else {
                if (buf.isNotEmpty()) chunks.add(buf)
                if (p.length <= maxLen) {
                    buf = p
                } else {
                    var rem = p
                    while (rem.length > maxLen) {
                        val cut = rem.lastIndexOf(' ', maxLen).let { if (it < 45) maxLen else it }
                        chunks.add(rem.substring(0, cut).trim())
                        rem = rem.substring(cut).trimStart()
                    }
                    buf = rem
                }
            }
        }
        if (buf.isNotEmpty()) chunks.add(buf)
        return if (chunks.isEmpty()) listOf(text.take(maxLen)) else chunks
    }

    inner class StreamSpeaker {
        private val queue = LinkedBlockingQueue<Pair<String, Future<File?>>?>()
        private val sentinel = Pair("__END__", ttsPool.submit(Callable<File?> { null }))
        private val worker: Thread

        init {
            cancelled = false
            worker = Thread {
                var focusReq: AudioFocusRequest? = null
                try {
                    while (!cancelled) {
                        val item = try { queue.take() } catch (_: InterruptedException) { break }
                        if (item === sentinel || item == null) break
                        if (focusReq == null) {
                            preparePhoneSpeaker(ensureMinVolume = true)
                            focusReq = requestFocus()
                        }
                        try {
                            val f = item.second.get(12, TimeUnit.SECONDS)
                            val played = f != null && !cancelled && playMp3Blocking(f, manageFocus = false)
                            if (!played && !cancelled) {
                                speakNativeAndroidTtsBlocking(item.first)
                            }
                        } catch (_: Exception) {
                            if (!cancelled) speakNativeAndroidTtsBlocking(item.first)
                        }
                    }
                } finally {
                    if (focusReq != null) abandonFocus(focusReq)
                }
            }.apply { start() }
        }

        fun enqueue(sentence: String) {
            val c = cleanForSpeech(sentence)
            if (c.isEmpty() || cancelled) return
            queue.put(Pair(c, ttsPool.submit(Callable { fetchTtsFile(c) })))
        }

        fun finish() {
            queue.put(sentinel)
            try { worker.join(45_000) } catch (_: Exception) {}
        }
    }

    fun createStreamSpeaker(): StreamSpeaker = StreamSpeaker()

    /** Soft gentle chime through phone speaker (subtle & pleasant, never jarring). */
    fun playChime(freq1: Double = 587.0, freq2: Double = 784.0, durMs: Int = 50) {
        try {
            preparePhoneSpeaker(ensureMinVolume = false)
            val sr = 16000
            val n1 = (sr * durMs) / 1000
            val gap = (sr * 15) / 1000
            val total = n1 * 2 + gap
            val pcm = ShortArray(total)
            for (i in 0 until n1) {
                val env = sin(PI * i / n1)
                pcm[i] = (sin(2.0 * PI * freq1 * i / sr) * env * 4800.0).toInt().toShort()
            }
            for (i in 0 until n1) {
                val env = sin(PI * i / n1)
                pcm[n1 + gap + i] = (sin(2.0 * PI * freq2 * i / sr) * env * 4800.0).toInt().toShort()
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(buildSpeakerAttributes())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(total * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            track.setVolume(1.0f)
            track.play()
            Thread.sleep((durMs * 2 + 45).toLong())
            track.stop()
            track.release()
        } catch (_: Exception) {}
    }

    fun shutdown() {
        stopSpeaking()
        try { androidTts?.shutdown() } catch (_: Exception) {}
        androidTts = null
        try { ttsPool.shutdownNow() } catch (_: Exception) {}
    }
}
