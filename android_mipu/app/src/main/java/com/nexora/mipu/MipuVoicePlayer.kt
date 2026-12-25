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
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

/**
 * Cute female Vietnamese TTS player with pipelined sentence prefetching,
 * MP3 caching (0ms greeting), AudioFocus ducking, and crisp synthesized chimes.
 */
class MipuVoicePlayer(private val context: Context) {

    companion object {
        const val GREETING_TEXT = "Dạ, chủ nhân có yêu cầu gì ạ?"
    }

    private val ttsPool = Executors.newFixedThreadPool(2)
    private val cacheDir = File(context.cacheDir, "mipu_tts").apply { mkdirs() }
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    @Volatile private var activePlayer: MediaPlayer? = null
    @Volatile private var cancelled = false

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
            .replace(Regex("[#*_~>`|\\[\\]]"), " ")
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun fetchTtsFile(sentence: String): File? {
        val clean = cleanForSpeech(sentence)
        if (clean.isEmpty()) return null
        val targetFile = if (clean.length <= 150) {
            File(cacheDir, "tts_${md5Short(clean)}.mp3")
        } else {
            File(cacheDir, "tmp_${System.currentTimeMillis()}_${Thread.currentThread().id}.mp3")
        }
        if (targetFile.exists() && targetFile.length() > 800) {
            return targetFile
        }
        var conn: HttpURLConnection? = null
        try {
            val q = URLEncoder.encode(clean.take(200), "UTF-8")
            val url = URL("https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=vi&q=$q")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 7000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
            }
            if (conn.responseCode != 200) return null
            conn.inputStream.use { inp ->
                FileOutputStream(targetFile).use { out ->
                    inp.copyTo(out)
                }
            }
            return if (targetFile.exists() && targetFile.length() > 500) targetFile else null
        } catch (_: Exception) {
            return null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun requestFocus(): AudioFocusRequest? {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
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

    fun playMp3Blocking(file: File) {
        if (cancelled || !file.exists()) return
        val latch = CountDownLatch(1)
        val focusReq = requestFocus()
        val mp = MediaPlayer()
        activePlayer = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.prepare()
            try {
                // Cute bright female Vietnamese voice tuning
                mp.playbackParams = PlaybackParams().setPitch(1.09f).setSpeed(1.06f)
            } catch (_: Exception) {}
            mp.setOnCompletionListener { latch.countDown() }
            mp.setOnErrorListener { _, _, _ -> latch.countDown(); true }
            mp.start()
            latch.await(25, TimeUnit.SECONDS)
        } catch (_: Exception) {
            latch.countDown()
        } finally {
            activePlayer = null
            try { mp.stop() } catch (_: Exception) {}
            try { mp.release() } catch (_: Exception) {}
            abandonFocus(focusReq)
            if (file.name.startsWith("tmp_")) {
                try { file.delete() } catch (_: Exception) {}
            }
        }
    }

    fun stopSpeaking() {
        cancelled = true
        try {
            activePlayer?.stop()
            activePlayer?.release()
        } catch (_: Exception) {}
        activePlayer = null
    }

    fun speakBlocking(text: String) {
        cancelled = false
        val clean = cleanForSpeech(text)
        if (clean.isEmpty()) return
        val sentences = splitSentences(clean.take(600), 155)
        if (sentences.size == 1) {
            val f = fetchTtsFile(sentences[0])
            if (f != null && !cancelled) playMp3Blocking(f)
            return
        }
        val stream = createStreamSpeaker()
        for (s in sentences) stream.enqueue(s)
        stream.finish()
    }

    private fun splitSentences(text: String, maxLen: Int): List<String> {
        val parts = text.split(Regex("(?<=[.!?;,\\n])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        val chunks = ArrayList<String>()
        var buf = ""
        for (p in parts) {
            if (buf.length + p.length + 1 <= maxLen) {
                buf = if (buf.isEmpty()) p else "$buf $p"
            } else {
                if (buf.isNotEmpty()) chunks.add(buf)
                buf = p.take(maxLen)
            }
        }
        if (buf.isNotEmpty()) chunks.add(buf)
        return if (chunks.isEmpty()) listOf(text.take(maxLen)) else chunks
    }

    inner class StreamSpeaker {
        private val queue = LinkedBlockingQueue<Future<File?>?>()
        private val sentinel: Future<File?> = ttsPool.submit(Callable { null })
        private val worker: Thread

        init {
            cancelled = false
            worker = Thread {
                while (!cancelled) {
                    val item = try { queue.take() } catch (_: InterruptedException) { break }
                    if (item === sentinel) break
                    try {
                        val f = item?.get(9, TimeUnit.SECONDS)
                        if (f != null && !cancelled) {
                            playMp3Blocking(f)
                        }
                    } catch (_: Exception) {}
                }
            }.apply { start() }
        }

        fun enqueue(sentence: String) {
            val c = cleanForSpeech(sentence)
            if (c.isEmpty() || cancelled) return
            queue.put(ttsPool.submit(Callable { fetchTtsFile(c) }))
        }

        fun finish() {
            queue.put(sentinel)
            try { worker.join(40_000) } catch (_: Exception) {}
        }
    }

    fun createStreamSpeaker(): StreamSpeaker = StreamSpeaker()

    /** Crisp gentle synthesized notification chime (zero external sound files needed). */
    fun playChime(freq1: Double = 587.0, freq2: Double = 784.0, durMs: Int = 75) {
        try {
            val sr = 16000
            val n1 = (sr * durMs) / 1000
            val gap = (sr * 20) / 1000
            val total = n1 * 2 + gap
            val pcm = ShortArray(total)
            for (i in 0 until n1) {
                val env = sin(PI * i / n1)
                pcm[i] = (sin(2.0 * PI * freq1 * i / sr) * env * 6500.0).toInt().toShort()
            }
            for (i in 0 until n1) {
                val env = sin(PI * i / n1)
                pcm[n1 + gap + i] = (sin(2.0 * PI * freq2 * i / sr) * env * 6500.0).toInt().toShort()
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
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
            track.play()
            Thread.sleep((durMs * 2 + 45).toLong())
            track.stop()
            track.release()
        } catch (_: Exception) {}
    }

    fun shutdown() {
        stopSpeaking()
        ttsPool.shutdownNow()
    }
}
