package app.livezhth

object Filters {
    val HAN = Regex("[\\u4e00-\\u9fff]")
    val HAN2 = Regex("[\\u4e00-\\u9fff]{2,}")
    val THAI = Regex("[\\u0e00-\\u0e7f]")

    private val STRONG = listOf(
        "点赞", "订阅", "打赏", "字幕", "Amara", "amara", "明镜与点点", "明镜",
        "谢谢观看", "感谢观看", "感谢收看", "谢谢大家观看", "下期再见", "下集再见",
        "请不吝", "关注频道", "喜欢这个视频", "优优独播剧场", "中文字幕", "由 Amara",
        "Thank you for watching", "Subscribe", "subscribe",
    )
    private val WEAK = listOf("谢谢", "再见", "好的", "嗯", "啊", "哦", "字幕志愿者")
    private val PUNCT = Regex("[\\s。，,.!！?？、~～…]")
    private val LABEL = Regex("^(คำแปล|แปลว่า|ภาษาไทย|Thai|Translation)\\s*[:：]\\s*", RegexOption.IGNORE_CASE)
    private val NEWLINES = Regex("\\s*\\n+\\s*")

    fun whisperRejects(noSpeech: Double, logprob: Double, ratio: Double, quiet: Boolean): Boolean {
        if (noSpeech > 0.9 || logprob < -1.5 || ratio > 2.4) return true
        if (noSpeech > 0.6 && logprob < -0.8) return true
        if (quiet && (noSpeech > 0.7 || logprob < -1.2)) return true
        return false
    }

    fun isHallucination(text: String, whisperPrompt: String): Boolean {
        if (text.length < 2) return true
        val core = text.trim('。', ' ')
        // Whisper sometimes parrots its own prompt (glossary terms / the previous sentence) when it hears nothing
        if (text.startsWith("以下是") || (core.length >= 4 && whisperPrompt.isNotEmpty() && whisperPrompt.contains(core))) return true
        if (text.length <= 40 && STRONG.any { text.contains(it) }) return true
        val plain = text.replace(PUNCT, "")
        if (plain.length <= 4 && WEAK.any { plain == it || plain.startsWith(it) }) return true
        if (plain.length >= 8 && plain.toSet().size <= 3) return true
        return false
    }

    fun tooLong(zh: String, th: String): Boolean {
        val nZh = HAN.findAll(zh).count()
        val nTh = THAI.findAll(th).count()
        return nZh > 0 && nTh > 6 * nZh + 25
    }

    fun cleanThai(text: String?): String {
        var t = (text ?: "").trim()
        t = t.replace(LABEL, "")
        t = t.replace(NEWLINES, " ")
        return t.trim { it in " \"'“”‘’「」" }
    }

    /** some models print their reasoning inside <think> */
    fun cleanLlm(raw: String): String {
        var out = raw.replace(Regex("<think>.*?</think>", RegexOption.DOT_MATCHES_ALL), "")
        if (out.contains("<think>")) out = out.substringBefore("<think>")
        return out.trim()
    }

    fun langKind(name: String?): String {
        val n = (name ?: "").trim().lowercase()
        if (n in setOf("zh", "chinese", "mandarin", "cantonese", "yue") || n.startsWith("chin")) return "zh"
        if (n == "th" || n == "thai") return "th"
        return if (n.isEmpty()) "?" else n
    }
}
