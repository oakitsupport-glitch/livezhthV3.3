package app.livezhth

/**
 * The glossary box in settings has lines like "王总 = คุณหวัง". For every sentence we find which
 * entries actually occur in it and hand exactly those to the translator, so names and jargon come
 * out the same way every time instead of depending on the model remembering a long list.
 */
object Glossary {
    class Entry(val zh: String, val th: String)

    private val SEP = Regex("\\s*(?:=|＝|→|->|:|：)\\s*")

    fun parse(raw: String): List<Entry> {
        val out = ArrayList<Entry>()
        for (line in raw.lines()) {
            val l = line.trim()
            if (l.isEmpty() || l.startsWith("#")) continue
            val parts = l.split(SEP, limit = 2)
            if (parts.size != 2) continue
            val zh = parts[0].trim()
            val th = parts[1].trim()
            // a term, not a background sentence: short on both sides (left side may be Chinese or a code like T55)
            if (zh.length < 2 || th.isEmpty() || th.length > 60 || zh.length > 30) continue
            out.add(Entry(zh, th))
        }
        return out
    }

    fun hits(entries: List<Entry>, zh: String): List<Entry> = entries.filter { zh.contains(it.zh) }

    /** extra instruction for the translator, or "" when nothing matches */
    fun note(entries: List<Entry>, zh: String): String {
        val h = hits(entries, zh)
        if (h.isEmpty()) return ""
        return "\n\nGlossary entries that appear in THIS piece (use exactly these Thai renderings): " +
            h.joinToString("; ") { "${it.zh} = ${it.th}" }
    }
}
