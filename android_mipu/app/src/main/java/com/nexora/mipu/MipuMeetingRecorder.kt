package com.nexora.mipu

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Continuous Lecture & Meeting Voice Recorder + Rolling STT + Gemini AI Summarizer!
 * - Records cleanly in 15-second rolling PCM segments (low RAM even for 60-minute lectures!)
 * - Transcribes each active segment in background while recording continues
 * - On stop, asks Gemini to extract key points & action items, saves to Notes (3-way synced!), & reads aloud!
 */
class MipuMeetingRecorder(private val audioEngine: MipuAudioEngine) {

    private val recording = AtomicBoolean(false)
    private val sttPool = Executors.newSingleThreadExecutor()
    private val transcriptChunks = Collections.synchronizedList(ArrayList<String>())
    @Volatile private var topicLabel: String = "Cuộc họp"
    @Volatile private var startedAtMs: Long = 0L
    @Volatile private var recThread: Thread? = null
    @Volatile private var onVoiceStopRequested: (() -> Unit)? = null

    fun setOnVoiceStopRequested(cb: (() -> Unit)?) {
        onVoiceStopRequested = cb
    }

    fun isRecording(): Boolean = recording.get()

    @SuppressLint("MissingPermission")
    fun start(topicRaw: String = "Bài giảng / Cuộc họp"): String {
        if (recording.get()) {
            return "Em vẫn đang ghi âm \"$topicLabel\" cho chủ nhân nè! Khi nào xong chủ nhân bấm hoặc nói Dừng ghi âm và tóm tắt nhé."
        }
        topicLabel = topicRaw.trim().ifEmpty { "Bài giảng / Cuộc họp" }
        transcriptChunks.clear()
        startedAtMs = System.currentTimeMillis()
        recording.set(true)
        MipuStateBus.meetingRecording = true
        MipuStateBus.activeModeText = "🎙️ Đang ghi âm: $topicLabel"
        MipuStateBus.notifyChanged()
        MipuStateBus.log("🔴 Bắt đầu ghi âm & chuyển văn bản: $topicLabel")

        recThread = Thread({
            val sr = MipuAudioEngine.SAMPLE_RATE
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val bufBytes = max(minBuf * 2, sr * 2)
            var rec: AudioRecord? = null
            try {
                val r = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
                if (r.state != AudioRecord.STATE_INITIALIZED) {
                    r.release()
                    recording.set(false)
                    MipuStateBus.meetingRecording = false
                    MipuStateBus.notifyChanged()
                    return@Thread
                }
                rec = r
                r.startRecording()

                val shortBuf = ShortArray(1600) // 100ms
                var chunkOut = ByteArrayOutputStream()
                var chunkMs = 0L
                var chunkPeak = 0.0

                while (recording.get()) {
                    val n = r.read(shortBuf, 0, shortBuf.size)
                    if (n <= 0) {
                        Thread.sleep(30)
                        continue
                    }
                    var sq = 0.0
                    for (i in 0 until n) {
                        val s = shortBuf[i].toInt()
                        chunkOut.write(s and 0xFF)
                        chunkOut.write((s shr 8) and 0xFF)
                        val v = s / 32768.0
                        sq += v * v
                    }
                    val rms = sqrt(sq / n)
                    if (rms > chunkPeak) chunkPeak = rms
                    chunkMs += 100L

                    // Flush every 14 seconds (keeps Google STT crisp & fast!)
                    if (chunkMs >= 14_000L) {
                        val bytes = chunkOut.toByteArray()
                        val hadVoice = chunkPeak > 0.0025
                        chunkOut = ByteArrayOutputStream()
                        chunkMs = 0L
                        chunkPeak = 0.0
                        if (hadVoice && bytes.size > 6400) {
                            enqueueChunkStt(bytes)
                        }
                    }
                }

                // Flush remaining tail audio when user stops recording
                val tail = chunkOut.toByteArray()
                if (chunkPeak > 0.0020 && tail.size > 4800) {
                    enqueueChunkStt(tail)
                }
            } catch (e: Exception) {
                MipuStateBus.log("Lỗi ghi âm: ${e.message}")
            } finally {
                try { rec?.stop() } catch (_: Exception) {}
                try { rec?.release() } catch (_: Exception) {}
            }
        }, "MipuMeetingRecorder").apply { start() }

        return "Dạ em đã bắt đầu ghi âm \"$topicLabel\" rồi nè! Khi nào xong chủ nhân chỉ cần bấm nút Dừng ghi âm trong app hoặc nói Dừng ghi âm để em tóm tắt ý chính và lưu vào ghi chú nhé!"
    }

    private fun enqueueChunkStt(pcmBytes: ByteArray) {
        sttPool.submit {
            try {
                val alts = audioEngine.transcribePcm(pcmBytes, "vi-VN", 1)
                val line = alts.firstOrNull()?.trim() ?: ""
                if (line.isNotEmpty()) {
                    val stopVoiceM = Regex("(?:mipu\\s+(?:ơi\\s+)?(?:dừng|kết\\s+thúc|tắt)\\s+ghi\\s+âm|(?:dừng|kết\\s+thúc)\\s+ghi\\s+âm\\s+(?:và\\s+)?tóm\\s+tắt)", RegexOption.IGNORE_CASE)
                    if (stopVoiceM.containsMatchIn(line)) {
                        val cleaned = stopVoiceM.replace(line, "").trim(' ', '.', ',')
                        if (cleaned.length >= 4) transcriptChunks.add(cleaned)
                        onVoiceStopRequested?.invoke()
                        return@submit
                    }
                    transcriptChunks.add(line)
                    MipuStateBus.log("📝 [Ghi âm]: $line")
                }
            } catch (_: Exception) {}
        }
    }

    fun stopAndSummarize(
        summarizer: (String) -> String?,
        memoryStore: MipuMemoryStore
    ): String {
        if (!recording.get()) {
            return "Hiện em chưa bật ghi âm bài giảng hay cuộc họp nào ạ."
        }
        recording.set(false)
        MipuStateBus.meetingRecording = false
        MipuStateBus.activeModeText = ""
        MipuStateBus.notifyChanged()
        try { recThread?.join(2000) } catch (_: Exception) {}

        // Wait up to 4 seconds for final STT chunk to finish cleanly
        val doneLatch = java.util.concurrent.CountDownLatch(1)
        sttPool.submit { doneLatch.countDown() }
        try { doneLatch.await(4500, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) {}

        val durSec = ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(1L)
        val fullTranscript = synchronized(transcriptChunks) { transcriptChunks.joinToString(". ") }.trim()
        if (fullTranscript.length < 10) {
            return "Em đã dừng ghi âm sau $durSec giây nhưng chưa ghi nhận đủ lời nói rõ ràng để tóm tắt ạ. Lần sau chủ nhân đặt máy gần người nói hơn chút nhé!"
        }

        val prompt = buildString {
            append("Hãy tóm tắt nội dung ghi âm \"$topicLabel\" sau đây thành văn nói tiếng Việt thật súc tích, dễ nghe (tối đa 4 câu, KHÔNG markdown): ")
            append("nêu rõ các ý chính quan trọng nhất và danh sách việc cần làm nếu có.\nNội dung ghi âm:\n")
            append(fullTranscript.take(4500))
        }
        val summary = summarizer(prompt)?.trim().orEmpty().ifEmpty {
            "Nội dung chính ghi âm được là: ${fullTranscript.take(260)}"
        }
        memoryStore.addNote("Tóm tắt $topicLabel: $summary")
        MipuStateBus.log("📋 Đã tóm tắt & lưu ghi chú: $summary")
        return "Em đã dừng ghi âm $topicLabel và lưu bản tóm tắt vào Ghi chú đồng bộ 3 thiết bị rồi nè! Tóm tắt chính như sau: $summary"
    }
}
