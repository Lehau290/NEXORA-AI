package com.nexora.mipu

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import java.text.Normalizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Smart Vietnamese Contacts Lookup & Direct Hands-Free Phone Auto-Caller (Realme C53 & Android):
 * - Reads real device contacts (ContactsContract.CommonDataKinds.Phone)
 * - Matches exact names, given names ("anh Hùng" -> "Hùng" / "Nguyễn Văn Hùng"),
 *   Vietnamese family synonyms ("mẹ/má/mom", "ba/bố/cha/dad", "vợ/bà xã", "chồng/ông xã"),
 *   and fuzzy Levenshtein STT matches
 * - Automatically dials directly via Intent.ACTION_CALL (falls back cleanly to ACTION_DIAL if CALL_PHONE isn't granted)
 */
class MipuContactCaller(private val context: Context) {

    data class ContactEntry(
        val name: String,
        val norm: String,
        val compact: String,
        val number: String,
        val starred: Boolean,
        val timesContacted: Int
    )

    data class CallResult(
        val success: Boolean,
        val autoDialed: Boolean,
        val displayName: String,
        val phoneNumber: String,
        val needsContactsPermission: Boolean = false,
        val needsCallPermission: Boolean = false
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var cachedContacts: List<ContactEntry> = emptyList()
    private var lastScanMs: Long = 0L

    private val familyGroups = listOf(
        listOf("me", "ma", "mom", "mama", "mami", "me yeu", "me oi", "u", "bu"),
        listOf("ba", "bo", "cha", "dad", "papa", "ba yeu", "bo yeu", "tia"),
        listOf("vo", "vo yeu", "ba xa", "bx", "wife"),
        listOf("chong", "chong yeu", "ong xa", "ox", "husband"),
        listOf("nguoi yeu", "ny", "em yeu", "anh yeu", "be yeu"),
        listOf("ong noi", "ong ngoai", "ong"),
        listOf("ba noi", "ba ngoai")
    )

    private val honorificPrefixRegex = Regex(
        "^(?:anh|chi|em|ban|chu|co|bac|di|cau|mo|thay|thay giao|co giao|sep|ong|ba|be|cu|nhoc)\\s+",
        RegexOption.IGNORE_CASE
    )

    fun hasContactsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    }

    fun hasCallPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
    }

    private fun stripAccents(input: String): String {
        val n = Normalizer.normalize(input.lowercase(), Normalizer.Form.NFD)
        return n.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace("đ", "d")
            .replace(Regex("[^a-z0-9\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun levenshteinSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, b.length + 1)
        }
        return 1.0 - (prev[b.length].toDouble() / maxLen.toDouble())
    }

    fun loadContacts(force: Boolean = false): List<ContactEntry> {
        if (!hasContactsPermission()) return emptyList()
        val now = System.currentTimeMillis()
        if (!force && cachedContacts.isNotEmpty() && (now - lastScanMs) < 60_000L) {
            return cachedContacts
        }
        val list = ArrayList<ContactEntry>()
        val seen = HashSet<String>()
        try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.STARRED,
                ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.STARRED} DESC, ${ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED} DESC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val starIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.STARRED)
                val timesIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED)
                while (cursor.moveToNext()) {
                    val rawName = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim() else null
                    val rawNum = if (numIdx >= 0) cursor.getString(numIdx)?.trim() else null
                    if (rawName.isNullOrEmpty() || rawNum.isNullOrEmpty()) continue
                    val cleanNum = rawNum.replace(Regex("[^0-9+*#]"), "")
                    if (cleanNum.length < 3) continue
                    val norm = stripAccents(rawName)
                    if (norm.isEmpty()) continue
                    val dedup = "$norm|$cleanNum"
                    if (!seen.add(dedup)) continue
                    list.add(
                        ContactEntry(
                            name = rawName,
                            norm = norm,
                            compact = norm.replace(" ", ""),
                            number = cleanNum,
                            starred = (if (starIdx >= 0) cursor.getInt(starIdx) else 0) == 1,
                            timesContacted = if (timesIdx >= 0) cursor.getInt(timesIdx) else 0
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        cachedContacts = list
        lastScanMs = now
        return list
    }

    fun getContactCount(): Int = loadContacts(false).size

    fun cleanContactQuery(raw: String): String {
        return raw.trim()
            .replace(Regex("^(?:cho|tới|đến|điện\\s+cho|điện\\s+thoại\\s+cho|số|liên\\s+hệ|người\\s+tên|bằng\\s+loa\\s+ngoài\\s+cho|loa\\s+ngoài\\s+cho)\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+(?:đi|nhé|nha|ngay|luôn|giúp\\s+tôi|cho\\s+tôi|hộ\\s+tôi|bằng\\s+loa\\s+ngoài|loa\\s+ngoài|bằng\\s+điện\\s+thoại)$", RegexOption.IGNORE_CASE), "")
            .trim(' ', ',', '.', '!', '?')
    }

    /** Find the best matching contact in the user's real phonebook. */
    fun findContact(rawQuery: String): ContactEntry? {
        if (!hasContactsPermission()) return null
        val cleaned = cleanContactQuery(rawQuery)
        val norm = stripAccents(cleaned)
        if (norm.isEmpty()) return null
        val contacts = loadContacts(false)
        if (contacts.isEmpty()) return null

        val normCompact = norm.replace(" ", "")
        val strippedHonorific = honorificPrefixRegex.replace(norm, "").trim()
        val queryTokens = norm.split(" ").filter { it.isNotEmpty() }

        // Check if query belongs to a Vietnamese family synonym group (e.g., "mẹ" <-> "má", "ba" <-> "bố")
        val synonymSet = HashSet<String>()
        for (grp in familyGroups) {
            if (norm in grp) synonymSet.addAll(grp)
        }

        var best: ContactEntry? = null
        var bestScore = 0.0

        for (c in contacts) {
            val cTokens = c.norm.split(" ").filter { it.isNotEmpty() }
            var score = 0.0

            when {
                c.norm == norm -> score = 100.0
                c.compact == normCompact -> score = 96.0
                synonymSet.isNotEmpty() && c.norm in synonymSet -> score = 94.0
                synonymSet.isNotEmpty() && cTokens.any { it in synonymSet } -> score = 88.0
                queryTokens.size >= 2 && queryTokens.all { qt -> cTokens.any { it == qt } } ->
                    score = 90.0 - min(4.0, (cTokens.size - queryTokens.size) * 1.2)
                cTokens.lastOrNull() == norm -> score = 87.0
                cTokens.any { it == norm } -> score = 84.0
                strippedHonorific.length >= 2 && strippedHonorific != norm && c.norm == strippedHonorific ->
                    score = 86.0
                strippedHonorific.length >= 2 && strippedHonorific != norm && cTokens.lastOrNull() == strippedHonorific ->
                    score = 82.0
                norm.length >= 3 && (c.norm.contains(norm) || c.compact.contains(normCompact)) ->
                    score = 78.0 - min(5.0, (c.norm.length - norm.length) * 0.2)
                normCompact.length >= 3 -> {
                    val simFull = levenshteinSimilarity(norm, c.norm)
                    val simLast = cTokens.lastOrNull()?.let { levenshteinSimilarity(strippedHonorific.ifEmpty { norm }, it) } ?: 0.0
                    val bestSim = max(simFull, simLast)
                    if (bestSim >= 0.76) {
                        score = 68.0 + bestSim * 12.0
                    }
                }
            }

            if (score >= 74.0) {
                // Slight tie-breaker preference for Starred / frequently called contacts!
                if (c.starred) score += 2.5
                score += min(2.0, c.timesContacted * 0.15)
                if (score > bestScore) {
                    bestScore = score
                    best = c
                }
            }
        }
        return best
    }

    /** Execute direct phone call (ACTION_CALL if CALL_PHONE granted, else ACTION_DIAL) on Main Looper! */
    @SuppressLint("MissingPermission")
    fun placeCall(phoneNumber: String, displayName: String, speakerphone: Boolean = false): CallResult {
        val cleanNum = phoneNumber.replace(Regex("[^0-9+*#]"), "")
        if (cleanNum.length < 3) {
            return CallResult(false, false, displayName, "")
        }
        val canAutoCall = hasCallPermission()
        val action = if (canAutoCall) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:$cleanNum")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (speakerphone && canAutoCall) {
                putExtra(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
            }
        }

        var launched = false
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                context.startActivity(intent)
                launched = true
            } else {
                val latch = CountDownLatch(1)
                mainHandler.post {
                    try {
                        context.startActivity(intent)
                        launched = true
                    } catch (_: Exception) {
                        launched = false
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(1500, TimeUnit.MILLISECONDS)
            }
        } catch (_: Exception) {
            launched = false
        }
        return CallResult(
            success = launched,
            autoDialed = launched && canAutoCall,
            displayName = displayName.ifEmpty { cleanNum },
            phoneNumber = cleanNum,
            needsCallPermission = !canAutoCall
        )
    }

    /** Resolve a person name or phone number and prepare call target (without dialing yet so Mipu can speak first!). */
    fun resolveTarget(rawQuery: String): Pair<ContactEntry?, String?> {
        val digitsOnly = rawQuery.replace(Regex("[^0-9+]"), "")
        if (digitsOnly.length >= 3 && Regex("^[+]?[0-9\\s.-]{3,16}$").matches(cleanContactQuery(rawQuery))) {
            return Pair(null, digitsOnly)
        }
        val contact = findContact(rawQuery)
        return Pair(contact, contact?.number)
    }
}
