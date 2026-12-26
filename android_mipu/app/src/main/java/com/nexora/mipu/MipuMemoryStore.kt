package com.nexora.mipu

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 3-Way Cloud-Synced Personal Store (Realme C53 <-> Xiaomi Redmi Pad 2 9.7 <-> Windows PC):
 * - Long-Term Personal Memory (injected into EVERY AI reply + synced across all 3 devices!)
 * - Quick Notes (including AI Meeting/Lecture Summaries!)
 * - Exact Timed Reminders (AlarmManager + synced across devices)
 * - Voice AI Expense & Income Tracker ("Ghi chi 35 nghìn uống trà sữa", "Tháng này tiêu bao nhiêu?")
 * - Saved Home Address ("Lưu địa chỉ nhà tôi là ..." -> "Dẫn đường về nhà"!)
 */
class MipuMemoryStore(private val context: Context) {

    companion object {
        private const val PREF_NAME = "mipu_jarvis_memory_v3"
        private const val KEY_MEMORIES_V4 = "long_term_memories_v4"
        private const val KEY_DELETED_MEMS = "deleted_memories_v4"
        private const val KEY_NOTES_V4 = "quick_notes_v4"
        private const val KEY_REMINDERS = "timed_reminders"
        private const val KEY_EXPENSES = "expenses_v4"
        private const val KEY_HOME_ADDR = "home_address_v4"
        private const val KEY_HOME_TS = "home_address_ts_v4"
        // Legacy v3 keys for seamless upgrade migration
        private const val LEGACY_MEMORIES = "long_term_memories"
        private const val LEGACY_NOTES = "quick_notes"

        private const val SYNC_MERGE_URL = "${MipuBrain.CLOUD_BASE_URL}/api/siri/sync/merge"
        private const val SYNC_TOKEN = "mipu_hau_29092006"
        private const val MAX_MEMORIES = 60
        private const val MAX_NOTES = 80
        private const val MAX_EXPENSES = 300
    }

    data class TimedReminder(val id: Int, val triggerAtMs: Long, val text: String, val done: Boolean = false)
    data class ExpenseItem(val id: String, val type: String, val amount: Long, val note: String, val date: String, val ts: Double)
    data class NoteItem(val id: String, val text: String, val date: String, val ts: Double)
    data class MemoryItem(val text: String, val ts: Double)

    @Volatile private var lastCloudPullMs: Long = 0L

    private fun prefs() = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    init {
        migrateLegacyV3IfNeeded()
    }

    @Synchronized
    private fun migrateLegacyV3IfNeeded() {
        val p = prefs()
        if (!p.contains(KEY_MEMORIES_V4) && p.contains(LEGACY_MEMORIES)) {
            val old = loadLegacyStringList(LEGACY_MEMORIES)
            val nowSec = System.currentTimeMillis() / 1000.0
            saveMemoryItems(old.map { MemoryItem(it, nowSec) })
        }
        if (!p.contains(KEY_NOTES_V4) && p.contains(LEGACY_NOTES)) {
            val old = loadLegacyStringList(LEGACY_NOTES)
            val nowSec = System.currentTimeMillis() / 1000.0
            saveNoteItems(old.mapIndexed { i, s ->
                val clean = s.replace(Regex("^\\[[^\\]]+\\]\\s*"), "")
                NoteItem("mig_$i", clean, "", nowSec - i)
            })
        }
    }

    // ---------------- 1. LONG-TERM PERSONAL MEMORY ----------------

    @Synchronized
    fun addMemory(factRaw: String): String {
        val fact = factRaw.trim(' ', '.', ',', '!', '?')
        if (fact.length < 3) return "Chủ nhân muốn em ghi nhớ điều gì nè?"
        val nowSec = System.currentTimeMillis() / 1000.0
        val list = getMemoryItems().toMutableList()
        list.removeAll { it.text.equals(fact, ignoreCase = true) }
        list.add(0, MemoryItem(fact.take(240), nowSec))
        saveMemoryItems(list.take(MAX_MEMORIES))
        // Remove from tombstone list if re-added
        val dels = getDeletedMemories().toMutableList()
        dels.removeAll { it.equals(fact.lowercase(), ignoreCase = true) }
        saveDeletedMemories(dels)
        MipuStateBus.log("🧠 Đã ghi nhớ & đồng bộ 3 thiết bị: $fact")
        syncWithCloudAsync()
        return "Dạ vâng nè, em đã ghi nhớ kỹ \"$fact\" và đồng bộ lên cả điện thoại, máy tính bảng và máy tính rồi ạ!"
    }

    @Synchronized
    fun getMemories(): List<String> = getMemoryItems().map { it.text }

    @Synchronized
    fun forgetMemory(keywordRaw: String): String {
        val kw = keywordRaw.trim().lowercase()
        val list = getMemoryItems().toMutableList()
        val before = list.size
        list.removeAll { it.text.lowercase().contains(kw) }
        saveMemoryItems(list)
        if (kw.isNotEmpty()) {
            val dels = getDeletedMemories().toMutableList()
            if (!dels.contains(kw)) dels.add(kw)
            saveDeletedMemories(dels.takeLast(80))
        }
        syncWithCloudAsync()
        return if (list.size < before) {
            "Dạ em đã xóa thông tin liên quan đến \"$keywordRaw\" khỏi bộ nhớ trên cả 3 thiết bị rồi ạ!"
        } else {
            "Trong bộ nhớ của em chưa thấy mục nào có chữ \"$keywordRaw\" ạ."
        }
    }

    fun getMemoryPromptBlock(): String {
        val mems = getMemories()
        val home = getHomeAddress()
        if (mems.isEmpty() && home.isEmpty()) return ""
        return buildString {
            append("[TRÍ NHỚ CÁ NHÂN LÂU DÀI ĐỒNG BỘ 3 THIẾT BỊ — LUÔN NHỚ VÀ ÁP DỤNG TỰ NHIÊN]:\n")
            if (home.isNotEmpty()) append("- Địa chỉ nhà của chủ nhân: $home\n")
            for (m in mems.take(15)) append("- $m\n")
        }.trim()
    }

    // ---------------- 2. QUICK NOTES ----------------

    @Synchronized
    fun addNote(noteRaw: String): String {
        val note = noteRaw.trim(' ', '.', ',', '!', '?')
        if (note.length < 2) return "Chủ nhân muốn ghi chú nội dung gì nè?"
        val nowMs = System.currentTimeMillis()
        val stamp = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).apply {
            timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        }.format(Date(nowMs))
        val list = getNoteItems().toMutableList()
        list.add(0, NoteItem("n_$nowMs", note.take(500), stamp, nowMs / 1000.0))
        saveNoteItems(list.take(MAX_NOTES))
        MipuStateBus.log("📝 Đã lưu ghi chú & đồng bộ 3 thiết bị: $note")
        syncWithCloudAsync()
        return "Em đã lưu gọn ghi chú \"$note\" và đồng bộ giữa điện thoại, máy tính bảng và máy tính rồi nè!"
    }

    @Synchronized
    fun getNotes(): List<String> = getNoteItems().map { it.text }

    @Synchronized
    fun searchNotes(queryRaw: String): String {
        pullFromCloudIfStale(10_000L)
        val q = queryRaw.trim().lowercase()
        val notes = getNoteItems()
        if (notes.isEmpty()) return "Hiện tại chủ nhân chưa lưu ghi chú nào cả nè, chủ nhân muốn em ghi chú gì không?"
        val matched = if (q.isEmpty()) notes.take(4) else notes.filter { it.text.lowercase().contains(q) }.take(4)
        if (matched.isEmpty()) {
            return "Em tìm trong ghi chú chưa thấy mục nào về \"$queryRaw\" ạ. Ghi chú mới nhất của chủ nhân là: ${notes.first().text}."
        }
        return "Dạ em tìm thấy ghi chú của chủ nhân nè: ${matched.joinToString(". Tiếp theo là: ") { it.text }}. Chủ nhân cần em ghi thêm gì nữa không?"
    }

    // ---------------- 3. EXACT TIMED REMINDERS ----------------

    @Synchronized
    fun scheduleReminder(triggerAtMs: Long, contentRaw: String, syncCloud: Boolean = true): String {
        val content = contentRaw.trim(' ', '.', ',', '!', '?').ifEmpty { "đến giờ công việc chủ nhân đã hẹn" }
        val id = ((triggerAtMs / 1000L) % 900000L).toInt() + 10000
        val list = getActiveReminders().toMutableList()
        if (list.none { kotlin.math.abs(it.triggerAtMs - triggerAtMs) < 60_000L && it.text.equals(content, true) }) {
            list.add(TimedReminder(id, triggerAtMs, content, false))
            saveReminders(list)
        }
        registerAlarmForReminder(id, triggerAtMs, content)
        val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
            timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        }.format(Date(triggerAtMs))
        MipuStateBus.log("📌 Đã đặt nhắc việc lúc $hhmm: $content")
        if (syncCloud) syncWithCloudAsync()
        return hhmm
    }

    private fun registerAlarmForReminder(id: Int, triggerAtMs: Long, content: String) {
        if (triggerAtMs <= System.currentTimeMillis() + 1000L) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, MipuAlarmReceiver::class.java).apply {
            action = MipuAlarmReceiver.ACTION_REMINDER_FIRED
            putExtra(MipuAlarmReceiver.EXTRA_LABEL, content)
            putExtra(MipuAlarmReceiver.EXTRA_REMINDER_ID, id)
        }
        val pi = PendingIntent.getBroadcast(
            context, id, intent,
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
    }

    @Synchronized
    fun removeReminderById(id: Int) {
        val list = getActiveReminders().filter { it.id != id }
        saveReminders(list)
        syncWithCloudAsync()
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
                val done = o.optBoolean("done", false)
                if (!done && ts >= now) {
                    out.add(TimedReminder(o.optInt("id", i), ts, o.optString("text", ""), false))
                }
            }
        } catch (_: Exception) {}
        return out.sortedBy { it.triggerAtMs }
    }

    fun getTodayRemindersSummary(): String {
        val active = getActiveReminders()
        if (active.isEmpty()) return ""
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
            timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        }
        return active.take(4).joinToString(", ") { "lúc ${fmt.format(Date(it.triggerAtMs))} ${it.text}" }
    }

    // ---------------- 4. VOICE AI EXPENSE & INCOME TRACKER ----------------

    fun parseVietnameseMoney(rawText: String): Long {
        val t = rawText.lowercase().replace(",", ".").replace(" ", " ")
        // "1 triệu 5", "1.5 triệu", "2 củ"
        val trieuM = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:triệu|tr|củ)(?:\\s*(\\d{1,3}))?").find(t)
        if (trieuM != null) {
            val base = (trieuM.groupValues[1].toDoubleOrNull() ?: 0.0) * 1_000_000.0
            val extraRaw = trieuM.groupValues[2]
            val extra = when (extraRaw.length) {
                1 -> (extraRaw.toLongOrNull() ?: 0L) * 100_000L
                2 -> (extraRaw.toLongOrNull() ?: 0L) * 10_000L
                3 -> (extraRaw.toLongOrNull() ?: 0L) * 1_000L
                else -> 0L
            }
            return base.toLong() + extra
        }
        // "2 trăm nghìn", "5 trăm ngàn", "3 trăm k"
        val tramKM = Regex("(\\d+(?:\\.\\d+)?)\\s*trăm\\s*(?:nghìn|ngàn|k)").find(t)
        if (tramKM != null) {
            return ((tramKM.groupValues[1].toDoubleOrNull() ?: 0.0) * 100_000.0).toLong()
        }
        // "35 nghìn", "70k", "120 ngàn"
        val kM = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:nghìn|ngàn|k\\b|ngin)").find(t)
        if (kM != null) {
            return ((kM.groupValues[1].toDoubleOrNull() ?: 0.0) * 1_000.0).toLong()
        }
        // "2 trăm" (Vietnamese colloquial for 200k when spending!)
        val tramM = Regex("(\\d+)\\s*trăm\\b").find(t)
        if (tramM != null) {
            return (tramM.groupValues[1].toLongOrNull() ?: 0L) * 100_000L
        }
        // Plain number >= 1000 (e.g. "35000", "500.000")
        val plainM = Regex("(\\d{1,3}(?:\\.\\d{3})+|\\d{4,9})").find(rawText.replace(",", "."))
        if (plainM != null) {
            return plainM.groupValues[1].replace(".", "").toLongOrNull() ?: 0L
        }
        return 0L
    }

    fun formatVndSpoken(amount: Long): String {
        val nf = NumberFormat.getNumberInstance(Locale("vi", "VN"))
        return "${nf.format(amount)} đồng"
    }

    @Synchronized
    fun addExpense(type: String, amount: Long, noteRaw: String): String {
        if (amount <= 0L) return "Em chưa nghe rõ số tiền bao nhiêu, chủ nhân nói lại ví dụ Ghi chi 35 nghìn uống trà sữa giúp em nhé!"
        val nowMs = System.currentTimeMillis()
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).apply {
            timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        }.format(Date(nowMs))
        val cleanNote = noteRaw.trim(' ', '.', ',', ':', '-').ifEmpty { if (type == "income") "Thu nhập" else "Chi tiêu" }
        val item = ExpenseItem("e_${nowMs}_${amount}", type, amount, cleanNote.take(140), dateStr, nowMs / 1000.0)
        val list = getExpenseItems().toMutableList()
        list.add(0, item)
        saveExpenseItems(list.take(MAX_EXPENSES))
        MipuStateBus.log("💰 ${if (type == "income") "Thu" else "Chi"} ${formatVndSpoken(amount)}: $cleanNote")
        syncWithCloudAsync()
        val verb = if (type == "income") "khoản thu" else "khoản chi"
        return "Em đã ghi $verb ${formatVndSpoken(amount)} cho mục \"$cleanNote\" và đồng bộ 3 thiết bị rồi nè! Chủ nhân cần ghi thêm khoản nào nữa không?"
    }

    @Synchronized
    fun getExpenseReport(period: String = "today"): String {
        pullFromCloudIfStale(10_000L)
        val tz = TimeZone.getTimeZone("Asia/Ho_Chi_Minh")
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).apply { timeZone = tz }.format(Date())
        val month = today.substring(0, 7)
        val all = getExpenseItems()
        val filtered = when (period) {
            "today" -> all.filter { it.date == today }
            "month" -> all.filter { it.date.startsWith(month) }
            else -> all
        }
        val periodLabel = when (period) {
            "today" -> "hôm nay"
            "month" -> "tháng này"
            else -> "từ trước tới nay"
        }
        if (filtered.isEmpty()) {
            return "Trong $periodLabel chủ nhân chưa ghi khoản thu chi nào cả nè! Chủ nhân thử nói Ghi chi 35 nghìn uống trà sữa để em theo dõi giúp nhé."
        }
        val totalExp = filtered.filter { it.type != "income" }.sumOf { it.amount }
        val totalInc = filtered.filter { it.type == "income" }.sumOf { it.amount }
        val recent = filtered.take(3).joinToString(", ") {
            "${it.note} ${formatVndSpoken(it.amount)}"
        }
        return buildString {
            append("Báo cáo thu chi $periodLabel của chủ nhân nè: ")
            append("Tổng chi là ${formatVndSpoken(totalExp)}")
            if (totalInc > 0) {
                val net = totalInc - totalExp
                append(", tổng thu là ${formatVndSpoken(totalInc)}, còn dư ${formatVndSpoken(net)}")
            }
            append(". Các khoản gần nhất gồm: $recent. Chủ nhân muốn xem chi tiết thêm không ạ?")
        }
    }

    // ---------------- 5. SAVED HOME ADDRESS (FOR "DẪN ĐƯỜNG VỀ NHÀ") ----------------

    @Synchronized
    fun setHomeAddress(addrRaw: String): String {
        val clean = addrRaw.trim(' ', '.', ',', '!', '?')
        if (clean.length < 3) return "Chủ nhân đọc địa chỉ nhà muốn lưu giúp em nhé!"
        prefs().edit()
            .putString(KEY_HOME_ADDR, clean.take(200))
            .putFloat(KEY_HOME_TS, (System.currentTimeMillis() / 1000.0).toFloat())
            .apply()
        MipuStateBus.log("🏠 Đã lưu địa chỉ nhà: $clean")
        syncWithCloudAsync()
        return "Em đã lưu địa chỉ nhà của chủ nhân là \"$clean\" và đồng bộ trên cả 3 thiết bị rồi nè! Lần sau chỉ cần nói Dẫn đường về nhà là em mở Google Maps dẫn ngay nha!"
    }

    @Synchronized
    fun getHomeAddress(): String = prefs().getString(KEY_HOME_ADDR, "")?.trim() ?: ""

    // ---------------- 6. 3-WAY CLOUD SYNC (PHONE <-> TABLET <-> PC) ----------------

    fun syncWithCloudAsync() {
        Thread {
            try { syncWithCloudNow() } catch (_: Exception) {}
        }.start()
    }

    fun pullFromCloudIfStale(maxAgeMs: Long = 45_000L) {
        val now = System.currentTimeMillis()
        if ((now - lastCloudPullMs) < maxAgeMs) return
        try { syncWithCloudNow() } catch (_: Exception) {}
    }

    fun syncWithCloudNow(): Boolean {
        val payload = synchronized(this) {
            JSONObject().apply {
                put("token", SYNC_TOKEN)
                put("memories", JSONArray().apply {
                    for (m in getMemoryItems()) put(JSONObject().put("text", m.text).put("ts", m.ts))
                })
                put("deleted_memories", JSONArray().apply {
                    for (d in getDeletedMemories()) put(d)
                })
                put("notes", JSONArray().apply {
                    for (n in getNoteItems()) put(JSONObject().put("id", n.id).put("text", n.text).put("date", n.date).put("ts", n.ts))
                })
                put("reminders", JSONArray().apply {
                    val fmt = SimpleDateFormat("HH:mm", Locale.getDefault()).apply { timeZone = TimeZone.getTimeZone("Asia/Ho_Chi_Minh") }
                    for (r in getActiveReminders()) {
                        put(JSONObject().put("id", r.id).put("trigger_ts", r.triggerAtMs / 1000.0).put("hhmm", fmt.format(Date(r.triggerAtMs))).put("task", r.text).put("done", r.done))
                    }
                })
                put("expenses", JSONArray().apply {
                    for (e in getExpenseItems()) {
                        put(JSONObject().put("id", e.id).put("type", e.type).put("amount", e.amount).put("note", e.note).put("date", e.date).put("ts", e.ts))
                    }
                })
                put("home_address", getHomeAddress())
                put("home_ts", prefs().getFloat(KEY_HOME_TS, 0f).toDouble())
            }.toString()
        }

        return try {
            val req = Request.Builder()
                .url(SYNC_MERGE_URL)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            MipuHttpClient.fast.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val body = resp.body?.string() ?: return false
                val st = JSONObject(body).optJSONObject("state") ?: return false
                applyMergedCloudState(st)
                lastCloudPullMs = System.currentTimeMillis()
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    private fun applyMergedCloudState(st: JSONObject) {
        // 1. Memories
        val memArr = st.optJSONArray("memories")
        if (memArr != null) {
            val out = ArrayList<MemoryItem>()
            for (i in 0 until memArr.length()) {
                val o = memArr.optJSONObject(i) ?: continue
                val txt = o.optString("text", "").trim()
                if (txt.isNotEmpty()) out.add(MemoryItem(txt, o.optDouble("ts", 0.0)))
            }
            saveMemoryItems(out.take(MAX_MEMORIES))
        }
        val delArr = st.optJSONArray("deleted_memories")
        if (delArr != null) {
            val dels = ArrayList<String>()
            for (i in 0 until delArr.length()) {
                val s = delArr.optString(i, "").trim()
                if (s.isNotEmpty()) dels.add(s)
            }
            saveDeletedMemories(dels.takeLast(80))
        }

        // 2. Notes
        val noteArr = st.optJSONArray("notes")
        if (noteArr != null) {
            val out = ArrayList<NoteItem>()
            for (i in 0 until noteArr.length()) {
                val o = noteArr.optJSONObject(i) ?: continue
                val txt = o.optString("text", "").trim()
                if (txt.isNotEmpty()) {
                    out.add(NoteItem(o.optString("id", "n_$i"), txt, o.optString("date", ""), o.optDouble("ts", 0.0)))
                }
            }
            saveNoteItems(out.take(MAX_NOTES))
        }

        // 3. Reminders (also register local AlarmManager for reminders created on Tablet/PC!)
        val remArr = st.optJSONArray("reminders")
        if (remArr != null) {
            val nowMs = System.currentTimeMillis()
            val out = ArrayList<TimedReminder>()
            for (i in 0 until remArr.length()) {
                val o = remArr.optJSONObject(i) ?: continue
                val done = o.optBoolean("done", false)
                val trigMs = (o.optDouble("trigger_ts", 0.0) * 1000.0).toLong()
                val task = o.optString("task", "").trim()
                val rid = o.optInt("id", (i + 20000))
                if (!done && trigMs > nowMs && task.isNotEmpty()) {
                    out.add(TimedReminder(rid, trigMs, task, false))
                    registerAlarmForReminder(rid, trigMs, task)
                }
            }
            saveReminders(out)
        }

        // 4. Expenses
        val expArr = st.optJSONArray("expenses")
        if (expArr != null) {
            val out = ArrayList<ExpenseItem>()
            for (i in 0 until expArr.length()) {
                val o = expArr.optJSONObject(i) ?: continue
                val amt = o.optLong("amount", 0L)
                if (amt > 0L) {
                    out.add(
                        ExpenseItem(
                            id = o.optString("id", "e_$i"),
                            type = o.optString("type", "expense"),
                            amount = amt,
                            note = o.optString("note", ""),
                            date = o.optString("date", ""),
                            ts = o.optDouble("ts", 0.0)
                        )
                    )
                }
            }
            saveExpenseItems(out.take(MAX_EXPENSES))
        }

        // 5. Home Address
        val cloudHome = st.optString("home_address", "").trim()
        val cloudHomeTs = st.optDouble("home_ts", 0.0)
        if (cloudHome.isNotEmpty() && cloudHomeTs >= prefs().getFloat(KEY_HOME_TS, 0f).toDouble()) {
            prefs().edit().putString(KEY_HOME_ADDR, cloudHome).putFloat(KEY_HOME_TS, cloudHomeTs.toFloat()).apply()
        }
    }

    // ---------------- INTERNAL PERSISTENCE HELPERS ----------------

    private fun getMemoryItems(): List<MemoryItem> {
        val raw = prefs().getString(KEY_MEMORIES_V4, "[]") ?: "[]"
        val out = ArrayList<MemoryItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val txt = o.optString("text", "").trim()
                if (txt.isNotEmpty()) out.add(MemoryItem(txt, o.optDouble("ts", 0.0)))
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveMemoryItems(list: List<MemoryItem>) {
        val arr = JSONArray()
        for (m in list) arr.put(JSONObject().put("text", m.text).put("ts", m.ts))
        prefs().edit().putString(KEY_MEMORIES_V4, arr.toString()).apply()
    }

    private fun getDeletedMemories(): List<String> = loadLegacyStringList(KEY_DELETED_MEMS)
    private fun saveDeletedMemories(list: List<String>) {
        val arr = JSONArray()
        for (s in list) arr.put(s)
        prefs().edit().putString(KEY_DELETED_MEMS, arr.toString()).apply()
    }

    private fun getNoteItems(): List<NoteItem> {
        val raw = prefs().getString(KEY_NOTES_V4, "[]") ?: "[]"
        val out = ArrayList<NoteItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val txt = o.optString("text", "").trim()
                if (txt.isNotEmpty()) out.add(NoteItem(o.optString("id", "n_$i"), txt, o.optString("date", ""), o.optDouble("ts", 0.0)))
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveNoteItems(list: List<NoteItem>) {
        val arr = JSONArray()
        for (n in list) arr.put(JSONObject().put("id", n.id).put("text", n.text).put("date", n.date).put("ts", n.ts))
        prefs().edit().putString(KEY_NOTES_V4, arr.toString()).apply()
    }

    private fun getExpenseItems(): List<ExpenseItem> {
        val raw = prefs().getString(KEY_EXPENSES, "[]") ?: "[]"
        val out = ArrayList<ExpenseItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val amt = o.optLong("amount", 0L)
                if (amt > 0) {
                    out.add(ExpenseItem(o.optString("id", "e_$i"), o.optString("type", "expense"), amt, o.optString("note", ""), o.optString("date", ""), o.optDouble("ts", 0.0)))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveExpenseItems(list: List<ExpenseItem>) {
        val arr = JSONArray()
        for (e in list) {
            arr.put(JSONObject().put("id", e.id).put("type", e.type).put("amount", e.amount).put("note", e.note).put("date", e.date).put("ts", e.ts))
        }
        prefs().edit().putString(KEY_EXPENSES, arr.toString()).apply()
    }

    private fun saveReminders(list: List<TimedReminder>) {
        val arr = JSONArray()
        for (r in list.take(30)) {
            arr.put(JSONObject().put("id", r.id).put("ts", r.triggerAtMs).put("text", r.text).put("done", r.done))
        }
        prefs().edit().putString(KEY_REMINDERS, arr.toString()).apply()
    }

    private fun loadLegacyStringList(key: String): List<String> {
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
}
