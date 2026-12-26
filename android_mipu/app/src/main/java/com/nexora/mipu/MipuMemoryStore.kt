package com.nexora.mipu

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent Personal Long-Term Memory, Quick Notes & Exact Timed Reminders Engine for Mipu AI:
 * - Long-Term Memory: remembers preferences, allergies, birthdays, loved ones, routines -> injected into EVERY AI prompt!
 * - Quick Notes: saves Wi-Fi passwords, shopping lists, ideas -> instant voice search & readout.
 * - Timed Reminders: schedules exact AlarmManager triggers ("Nhắc tôi 5 giờ chiều đi lấy hàng", Pomodoro 25 min).
 */
class MipuMemoryStore(private val context: Context) {

    companion object {
        private const val PREF_NAME = "mipu_jarvis_memory_v3"
        private const val KEY_MEMORIES = "long_term_memories"
        private const val KEY_NOTES = "quick_notes"
        private const val KEY_REMINDERS = "timed_reminders"
        private const val MAX_MEMORIES = 40
        private const val MAX_NOTES = 40
    }

    data class TimedReminder(val id: Int, val triggerAtMs: Long, val text: String)

    private fun prefs() = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    // ---------------- 1. LONG-TERM PERSONAL MEMORY ----------------

    @Synchronized
    fun addMemory(factRaw: String): String {
        val fact = factRaw.trim(' ', '.', ',', '!', '?')
        if (fact.length < 3) return "Chủ nhân muốn em ghi nhớ điều gì nè?"
        val list = getMemories().toMutableList()
        list.removeAll { it.equals(fact, ignoreCase = true) }
        list.add(0, fact)
        while (list.size > MAX_MEMORIES) list.removeAt(list.lastIndex)
        saveStringList(KEY_MEMORIES, list)
        MipuStateBus.log("🧠 Đã ghi nhớ lâu dài: $fact")
        return "Dạ vâng nè, em đã ghi nhớ thật kỹ \"$fact\" vào bộ nhớ lâu dài rồi ạ! Lần sau em sẽ luôn nhớ và nhắc chủ nhân đúng ý nha!"
    }

    @Synchronized
    fun getMemories(): List<String> = loadStringList(KEY_MEMORIES)

    @Synchronized
    fun forgetMemory(keywordRaw: String): String {
        val kw = keywordRaw.trim().lowercase()
        val list = getMemories().toMutableList()
        val before = list.size
        list.removeAll { it.lowercase().contains(kw) }
        saveStringList(KEY_MEMORIES, list)
        return if (list.size < before) {
            "Dạ em đã xóa thông tin liên quan đến \"$keywordRaw\" khỏi bộ nhớ rồi ạ!"
        } else {
            "Trong bộ nhớ của em chưa thấy mục nào có chữ \"$keywordRaw\" ạ."
        }
    }

    fun getMemoryPromptBlock(): String {
        val mems = getMemories()
        if (mems.isEmpty()) return ""
        return "[TRÍ NHỚ CÁ NHÂN LÂU DÀI VỀ CHỦ NHÂN — LUÔN NHỚ VÀ ÁP DỤNG TỰ NHIÊN]:\n" +
            mems.take(15).joinToString("\n") { "- $it" }
    }

    // ---------------- 2. QUICK NOTES ----------------

    @Synchronized
    fun addNote(noteRaw: String): String {
        val note = noteRaw.trim(' ', '.', ',', '!', '?')
        if (note.length < 2) return "Chủ nhân muốn ghi chú nội dung gì nè?"
        val list = getNotes().toMutableList()
        val stamp = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date())
        list.add(0, "[$stamp] $note")
        while (list.size > MAX_NOTES) list.removeAt(list.lastIndex)
        saveStringList(KEY_NOTES, list)
        MipuStateBus.log("📝 Đã lưu ghi chú: $note")
        return "Em đã lưu gọn ghi chú \"$note\" rồi nè! Khi nào cần xem lại chủ nhân chỉ cần hỏi em nhé."
    }

    @Synchronized
    fun getNotes(): List<String> = loadStringList(KEY_NOTES)

    @Synchronized
    fun searchNotes(queryRaw: String): String {
        val q = queryRaw.trim().lowercase()
        val notes = getNotes()
        if (notes.isEmpty()) return "Hiện tại chủ nhân chưa lưu ghi chú nào cả nè, chủ nhân muốn em ghi chú gì không?"
        val matched = if (q.isEmpty()) notes.take(4) else notes.filter { it.lowercase().contains(q) }.take(4)
        if (matched.isEmpty()) {
            return "Em tìm trong ghi chú chưa thấy mục nào về \"$queryRaw\" ạ. Chủ nhân có muốn nghe 3 ghi chú gần nhất không?"
        }
        val cleanList = matched.map { it.replace(Regex("^\\[[^\\]]+\\]\\s*"), "") }
        return "Dạ em tìm thấy ghi chú của chủ nhân nè: ${cleanList.joinToString(". Tiếp theo là: ")}. Chủ nhân cần em ghi thêm gì nữa không?"
    }

    // ---------------- 3. EXACT TIMED REMINDERS ----------------

    @Synchronized
    fun scheduleReminder(triggerAtMs: Long, contentRaw: String): String {
        val content = contentRaw.trim(' ', '.', ',', '!', '?').ifEmpty { "đến giờ công việc chủ nhân đã hẹn" }
        val id = ((System.currentTimeMillis() / 1000L) % 900000L).toInt() + 10000
        val list = getActiveReminders().toMutableList()
        list.add(TimedReminder(id, triggerAtMs, content))
        saveReminders(list)

        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, MipuAlarmReceiver::class.java).apply {
            action = MipuAlarmReceiver.ACTION_REMINDER_FIRED
            putExtra(MipuAlarmReceiver.EXTRA_LABEL, content)
            putExtra(MipuAlarmReceiver.EXTRA_REMINDER_ID, id)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        } catch (_: Exception) {
            try { am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pi) } catch (_: Exception) {}
        }

        val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(triggerAtMs))
        MipuStateBus.log("📌 Đã đặt nhắc việc lúc $hhmm: $content")
        return hhmm
    }

    @Synchronized
    fun removeReminderById(id: Int) {
        val list = getActiveReminders().filter { it.id != id }
        saveReminders(list)
    }

    @Synchronized
    fun getActiveReminders(): List<TimedReminder> {
        val now = System.currentTimeMillis() - 60_000L
        val raw = prefs().getString(KEY_REMINDERS, "[]") ?: "[]"
        val out = ArrayList<TimedReminder>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ts = o.optLong("ts", 0L)
                if (ts >= now) {
                    out.add(TimedReminder(o.optInt("id", i), ts, o.optString("text", "")))
                }
            }
        } catch (_: Exception) {}
        return out.sortedBy { it.triggerAtMs }
    }

    fun getTodayRemindersSummary(): String {
        val active = getActiveReminders()
        if (active.isEmpty()) return ""
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        return active.take(3).joinToString(", ") { "lúc ${fmt.format(Date(it.triggerAtMs))} ${it.text}" }
    }

    private fun saveReminders(list: List<TimedReminder>) {
        val arr = JSONArray()
        for (r in list.take(25)) {
            arr.put(JSONObject().apply {
                put("id", r.id)
                put("ts", r.triggerAtMs)
                put("text", r.text)
            })
        }
        prefs().edit().putString(KEY_REMINDERS, arr.toString()).apply()
    }

    private fun loadStringList(key: String): List<String> {
        val raw = prefs().getString(key, "[]") ?: "[]"
        val out = ArrayList<String>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) out.add(s)
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveStringList(key: String, list: List<String>) {
        val arr = JSONArray()
        for (s in list) arr.put(s)
        prefs().edit().putString(key, arr.toString()).apply()
    }
}
