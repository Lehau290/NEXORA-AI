package com.nexora.mipu

import org.json.JSONObject
import java.text.Normalizer

/**
 * Interactive Voice Game Engine for Mipu AI v4.0 (Word Chain, Brain Teasers & Knowledge Quiz!):
 * - Nối từ tiếng Việt ("Chơi nối từ đi Mipu"): tracks used words, exact syllable matching & live score!
 * - Đố vui hại não ("Đố vui hại não"): witty Vietnamese riddles with hints & live score!
 * - Trắc nghiệm ("Hỏi trắc nghiệm Tiếng Anh / Lịch sử / Địa lý / Khoa học"): interactive quiz + explanations!
 */
class MipuVoiceGames {

    enum class GameType { NONE, WORD_CHAIN, RIDDLE, QUIZ }

    @Volatile var activeGame: GameType = GameType.NONE
    @Volatile private var score: Int = 0
    @Volatile private var rounds: Int = 0
    @Volatile private var lastMipuWord: String = ""
    @Volatile private var currentQuestion: String = ""
    @Volatile private var currentAnswer: String = ""
    @Volatile private var currentHint: String = ""
    @Volatile private var quizTopic: String = "kiến thức tổng hợp"
    private val usedWords = HashSet<String>()

    private val offlineWordBank = listOf(
        "hoa hồng", "hồng hào", "hào quang", "quang hợp", "hợp tác", "tác phẩm", "phẩm chất", "chất lượng",
        "lượng giác", "giác quan", "quan tâm", "tâm trạng", "trạng thái", "thái độ", "độ cao", "cao nguyên",
        "nguyên tắc", "tắc đường", "đường phố", "phố cổ", "cổ tích", "tích cực", "cực kỳ", "kỳ diệu",
        "diệu kỳ", "kỳ nghỉ", "nghỉ ngơi", "ngơi tay", "tay nghề", "nghề nghiệp", "nghiệp vụ", "vụ mùa",
        "mùa xuân", "xuân xanh", "xanh biếc", "biếc xanh", "xanh lá", "lá cây", "cây cối", "cối xay",
        "xay gió", "gió mát", "mát mẻ", "mẻ lưới", "lưới điện", "điện thoại", "thoại kịch", "kịch bản",
        "bản đồ", "đồ chơi", "chơi đùa", "đùa vui", "vui vẻ", "vẻ đẹp", "đẹp đẽ", "đẽo cày",
        "cày ruộng", "ruộng đồng", "đồng hồ", "hồ nước", "nước ngọt", "ngọt ngào", "ngào ngạt", "ngạt thở",
        "thở phào", "phào chỉ", "chỉ đường", "đường sắt", "sắt thép", "thép không gỉ", "mặt trời", "trời xanh",
        "sóng biển", "biển cả", "cả nhà", "nhà cửa", "cửa sổ", "sổ tay", "tay lái", "lái xe", "xe máy", "máy tính",
        "tính toán", "toán học", "học sinh", "sinh viên", "viên mãn", "mãn nguyện", "nguyện vọng", "vọng cổ"
    )

    fun isPlaying(): Boolean = activeGame != GameType.NONE

    fun stopGame(): String {
        val prev = activeGame
        val finalScore = score
        val totalRounds = rounds
        activeGame = GameType.NONE
        MipuStateBus.activeGameText = ""
        MipuStateBus.activeModeText = ""
        MipuStateBus.notifyChanged()
        return if (prev != GameType.NONE) {
            "Kết thúc trò chơi rồi nè! Tổng điểm của chủ nhân là $finalScore điểm sau $totalRounds lượt, chơi giỏi quá trời luôn á! Lần sau rảnh chơi tiếp với em nha."
        } else {
            "Hiện mình chưa chơi trò nào ạ."
        }
    }

    fun startWordChain(): String {
        activeGame = GameType.WORD_CHAIN
        score = 0
        rounds = 0
        usedWords.clear()
        val starters = listOf("hoa hồng", "mặt trời", "sóng biển", "đồng hồ", "mùa xuân", "bản đồ", "máy tính")
        lastMipuWord = starters.random()
        usedWords.add(normWord(lastMipuWord))
        val targetSyllable = lastSyllable(lastMipuWord)
        updateStatusUi("🎮 Nối từ • Điểm: 0")
        return "Chơi nối từ luôn nè! Em đi trước nha: \"$lastMipuWord\". Tới lượt chủ nhân nối từ bắt đầu bằng chữ \"$targetSyllable\" đi ạ! Khi nào nghỉ cứ nói Dừng chơi nhé."
    }

    fun startRiddle(aiCall: (String) -> String?): String {
        activeGame = GameType.RIDDLE
        score = 0
        rounds = 0
        updateStatusUi("🧩 Đố vui • Điểm: 0")
        return "Chơi đố vui hại não nha! ${generateNextRiddle(aiCall)}"
    }

    fun startQuiz(topicRaw: String, aiCall: (String) -> String?): String {
        activeGame = GameType.QUIZ
        score = 0
        rounds = 0
        quizTopic = topicRaw.trim().ifEmpty { "kiến thức tổng hợp" }
        updateStatusUi("🎯 Trắc nghiệm $quizTopic • Điểm: 0")
        return "Bắt đầu hỏi trắc nghiệm chủ đề $quizTopic nha chủ nhân! ${generateNextQuiz(aiCall)}"
    }

    fun handlePlayerTurn(inputRaw: String, aiCall: (String) -> String?): String {
        val low = inputRaw.lowercase().trim()
        if (Regex("(dừng\\s+chơi|nghỉ\\s+chơi|thoát\\s+trò\\s+chơi|thôi\\s+không\\s+chơi|kết\\s+thúc\\s+trò\\s+chơi|hết\\s+chơi)").containsMatchIn(low)) {
            return stopGame()
        }
        return when (activeGame) {
            GameType.WORD_CHAIN -> handleWordChainTurn(inputRaw, aiCall)
            GameType.RIDDLE -> handleRiddleTurn(inputRaw, aiCall)
            GameType.QUIZ -> handleQuizTurn(inputRaw, aiCall)
            GameType.NONE -> ""
        }
    }

    private fun handleWordChainTurn(inputRaw: String, aiCall: (String) -> String?): String {
        val clean = inputRaw.trim(' ', '.', ',', '!', '?')
        val words = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val needed = lastSyllable(lastMipuWord)
        if (words.size < 2 || words.size > 4) {
            return "Chủ nhân đọc một từ ghép 2 tiếng bắt đầu bằng chữ \"$needed\" nha! Hoặc nói Bỏ qua / Dừng chơi nè."
        }
        val userNorm = normWord(clean)
        val firstSyl = words.first().lowercase()
        if (stripAccents(firstSyl) != stripAccents(needed)) {
            return "Úi chưa khớp rồi nè! Từ của em là \"$lastMipuWord\", nên chủ nhân phải nối bằng chữ \"$needed\" trước nha, thử lại đi ạ!"
        }
        if (userNorm in usedWords) {
            return "Hí hí từ \"$clean\" dùng rồi nha chủ nhân! Nghĩ từ khác bắt đầu bằng \"$needed\" đi nè."
        }

        usedWords.add(userNorm)
        score += 10
        rounds++
        val userLast = lastSyllable(clean)

        // Pick Mipu's counter word: try fast offline bank first, then Gemini!
        var mipuNext = offlineWordBank.firstOrNull { cand ->
            val cn = normWord(cand)
            cn !in usedWords && stripAccents(cand.split(" ").first()) == stripAccents(userLast)
        }
        if (mipuNext == null) {
            val prompt = "Đang chơi nối từ tiếng Việt. Người chơi vừa nối từ \"$clean\". Hãy trả lời CHỈ MỘT từ ghép tiếng Việt 2 tiếng có nghĩa, bắt đầu đúng bằng tiếng \"$userLast\", chưa có trong danh sách: ${usedWords.take(15).joinToString(", ")}. Chỉ xuất đúng 2 tiếng đó, không giải thích."
            val aiWord = aiCall(prompt)?.replace(Regex("[\"'.,!?\\n]"), " ")?.trim()
                ?.split(Regex("\\s+"))?.take(2)?.joinToString(" ")?.lowercase() ?: ""
            if (aiWord.split(" ").size == 2 && stripAccents(aiWord.split(" ").first()) == stripAccents(userLast) && normWord(aiWord) !in usedWords) {
                mipuNext = aiWord
            }
        }

        if (mipuNext == null) {
            score += 20
            val bonusScore = score
            val restart = startWordChain()
            score = bonusScore
            updateStatusUi("🎮 Nối từ • Điểm: $score")
            return "Ái chà em bí từ bắt đầu bằng \"$userLast\" rồi, chủ nhân thắng ván này được cộng thêm 20 điểm thành $score điểm luôn! Mình chơi ván mới nha: $restart"
        }

        usedWords.add(normWord(mipuNext))
        lastMipuWord = mipuNext
        val nextNeed = lastSyllable(mipuNext)
        updateStatusUi("🎮 Nối từ • Điểm: $score")
        return "Chuẩn luôn, cộng 10 điểm thành $score điểm! Em nối tiếp: \"$mipuNext\". Tới lượt chủ nhân nối bằng chữ \"$nextNeed\" nè!"
    }

    private fun generateNextRiddle(aiCall: (String) -> String?): String {
        val prompt = "Tạo 1 câu đố vui hại não hoặc đố mẹo tiếng Việt thật hài hước, ngắn gọn (dưới 25 từ). CHỈ trả về JSON: {\"q\":\"câu đố\",\"a\":\"đáp án ngắn\",\"hint\":\"gợi ý ngắn\"}."
        val raw = aiCall(prompt) ?: ""
        val parsed = parseJsonLoose(raw)
        currentQuestion = parsed?.optString("q", "")?.trim().orEmpty().ifEmpty {
            "Cái gì càng rửa thì càng bẩn?"
        }
        currentAnswer = parsed?.optString("a", "")?.trim().orEmpty().ifEmpty { "Nước" }
        currentHint = parsed?.optString("hint", "")?.trim().orEmpty().ifEmpty { "Thứ mình dùng để rửa tay rửa mặt mỗi ngày á!" }
        return "Câu đố nè: $currentQuestion Chủ nhân đoán xem là gì?"
    }

    private fun handleRiddleTurn(inputRaw: String, aiCall: (String) -> String?): String {
        val low = inputRaw.lowercase()
        if (Regex("(gợi\\s+ý|mách\\s+nhỏ|khó\\s+quá)").containsMatchIn(low)) {
            return "Gợi ý nhỏ cho chủ nhân nè: $currentHint. Chủ nhân đoán lại thử xem!"
        }
        if (Regex("(bỏ\\s+qua|đáp\\s+án|chịu\\s+thua|không\\s+biết)").containsMatchIn(low)) {
            rounds++
            val ans = currentAnswer
            val next = generateNextRiddle(aiCall)
            return "Hí hí đáp án là \"$ans\" đó chủ nhân! Điểm hiện tại là $score điểm. Qua câu tiếp theo nha: $next"
        }
        val judgePrompt = "Câu đố: \"$currentQuestion\". Đáp án chuẩn: \"$currentAnswer\". Người chơi trả lời: \"$inputRaw\". Người chơi có trả lời đúng (hoặc gần đúng ý) không? Trả về JSON: {\"correct\":true/false, \"comment\":\"nhận xét dễ thương 1 câu ngắn\"}."
        val j = parseJsonLoose(aiCall(judgePrompt) ?: "")
        val ok = j?.optBoolean("correct", false) ?: stripAccents(low).contains(stripAccents(currentAnswer))
        val comment = j?.optString("comment", "")?.trim().orEmpty()
        rounds++
        if (ok) score += 10
        updateStatusUi("🧩 Đố vui • Điểm: $score")
        val next = generateNextRiddle(aiCall)
        return if (ok) {
            "Đỉnh quá chủ nhân ơi! ${comment.ifEmpty { "Đáp án đúng là $currentAnswer!" }} Cộng 10 điểm thành $score điểm rồi nè. Câu tiếp nha: $next"
        } else {
            "Gần đúng rồi á! Đáp án thật ra là \"$currentAnswer\" nè. ${comment.ifEmpty { "" }} Điểm hiện tại $score điểm, thử tiếp câu này nha: $next"
        }
    }

    private fun generateNextQuiz(aiCall: (String) -> String?): String {
        val prompt = "Tạo 1 câu hỏi trắc nghiệm ngắn gọn về chủ đề \"$quizTopic\" có 3 đáp án A, B, C (phù hợp đọc bằng giọng nói, dưới 35 từ). CHỈ trả về JSON: {\"q\":\"câu hỏi kèm A B C\",\"a\":\"A hoặc B hoặc C kèm nội dung\",\"explain\":\"giải thích 1 câu ngắn\"}."
        val parsed = parseJsonLoose(aiCall(prompt) ?: "")
        currentQuestion = parsed?.optString("q", "")?.trim().orEmpty().ifEmpty {
            "Từ tiếng Anh nào có nghĩa là kiên nhẫn: A là Patient, B là Present, hay C là Parent?"
        }
        currentAnswer = parsed?.optString("a", "")?.trim().orEmpty().ifEmpty { "A. Patient" }
        currentHint = parsed?.optString("explain", "")?.trim().orEmpty().ifEmpty { "Patient nghĩa là kiên nhẫn đó chủ nhân." }
        return "Câu hỏi số ${rounds + 1}: $currentQuestion"
    }

    private fun handleQuizTurn(inputRaw: String, aiCall: (String) -> String?): String {
        val low = inputRaw.lowercase()
        if (Regex("(bỏ\\s+qua|đáp\\s+án|không\\s+biết)").containsMatchIn(low)) {
            rounds++
            val ans = currentAnswer; val exp = currentHint
            val next = generateNextQuiz(aiCall)
            return "Đáp án đúng là $ans nha chủ nhân! $exp Điểm hiện tại $score điểm. $next"
        }
        val judgePrompt = "Câu trắc nghiệm: \"$currentQuestion\". Đáp án đúng: \"$currentAnswer\". Người chơi nói: \"$inputRaw\". Người chơi chọn đúng không? CHỈ trả về JSON: {\"correct\":true/false}."
        val j = parseJsonLoose(aiCall(judgePrompt) ?: "")
        val correctLetter = currentAnswer.trim().firstOrNull()?.lowercaseChar() ?: 'a'
        val ok = j?.optBoolean("correct", false) ?: (Regex("\\b$correctLetter\\b").containsMatchIn(low) || stripAccents(low).contains(stripAccents(currentAnswer)))
        rounds++
        if (ok) score += 10
        val ans = currentAnswer; val exp = currentHint
        updateStatusUi("🎯 Trắc nghiệm $quizTopic • Điểm: $score")
        val next = generateNextQuiz(aiCall)
        return if (ok) {
            "Chính xác luôn, cộng 10 điểm thành $score điểm! $exp $next"
        } else {
            "Chưa trúng câu này rồi nè, đáp án đúng là $ans ạ! $exp Điểm hiện tại $score điểm. $next"
        }
    }

    private fun updateStatusUi(label: String) {
        MipuStateBus.activeGameText = label
        MipuStateBus.activeModeText = label
        MipuStateBus.notifyChanged()
    }

    private fun parseJsonLoose(raw: String): JSONObject? {
        return try {
            val m = Regex("\\{[\\s\\S]*\\}").find(raw) ?: return null
            JSONObject(m.value)
        } catch (_: Exception) {
            null
        }
    }

    private fun normWord(s: String): String = stripAccents(s).replace(Regex("\\s+"), " ").trim()

    private fun lastSyllable(s: String): String = s.trim().split(Regex("\\s+")).lastOrNull()?.lowercase() ?: ""

    private fun stripAccents(input: String): String {
        val n = Normalizer.normalize(input.lowercase(), Normalizer.Form.NFD)
        return n.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").replace("đ", "d")
    }
}
