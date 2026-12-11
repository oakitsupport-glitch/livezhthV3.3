package app.livezhth

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * mic -> sentences -> Groq Whisper (Chinese text) -> Groq LLM (Thai, streamed) -> Thai voice in the earphones.
 * Same stages as live_zh_th.py; the web page is replaced by TextToSpeech.
 */
class Pipeline(private val app: Context, private val prefs: Prefs) {
    private class Piece(val zh: String, val tStart: Long, val tEnd: Long, val low: Boolean)
    private class Turn(val id: Long, val zh: String, var th: String, val tEnd: Long)

    private val tag = "LiveZhTh"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val segCh = Channel<Segmenter.Segment>(6, BufferOverflow.DROP_OLDEST)
    private val textCh = Channel<Piece>(Channel.UNLIMITED)
    private val turns = ArrayList<Turn>()
    private val busy = AtomicInteger(0)
    private var nextId = 1L
    private var lastZhAt = 0L

    private lateinit var groq: Groq
    private var speech: SpeechOut? = null
    private var capture: AudioCapture? = null
    private var systemPrompt = ""
    private var whisperPrompt = ""
    private var glossaryEntries: List<Glossary.Entry> = emptyList()
    private val highPass = HighPass()
    @Volatile private var prevZh = ""
    @Volatile private var prevZhEndMs = 0L
    private val segmenter = Segmenter({ segCh.trySend(it) }, { Bus.level.value = it }, { Bus.hint.value = it })
    @Volatile private var micGain = C.DEFAULT_MIC_GAIN
    private var started = false

    private fun raw(id: Int) = app.resources.openRawResource(id).bufferedReader(Charsets.UTF_8).use { it.readText() }
    private val lowNote by lazy { "\n\n" + raw(R.raw.note_low).trim() }
    private val retryNote by lazy { "\n\n" + raw(R.raw.note_retry).trim() }
    private val longNote by lazy { "\n\n" + raw(R.raw.note_long).trim() }

    // ---------------------------------------------------------------- start / stop
    fun start() {
        if (started) return
        started = true
        groq = Groq(prefs.groqKey.trim())
        micGain = prefs.micGain.coerceIn(1f, 10f)
        Bus.hint.value = ""
        buildContext(prefs.topic.trim(), prefs.glossary)
        if (prefs.speak) speech = SpeechOut(app)
        Bus.error.value = ""
        Bus.paused.value = false
        Bus.lines.value = emptyList()
        scope.launch { sttLoop() }
        scope.launch { translateLoop() }
        try {
            capture = AudioCapture(app, ::onBlock) { msg -> Bus.error.value = msg }.also { it.start() }
        } catch (e: Exception) {
            Bus.error.value = "เปิดไมโครโฟนไม่ได้: ${e.message}"
        }
        Bus.running.value = true
        refreshStatus()
    }

    fun stop() {
        if (!started) return
        started = false
        capture?.stop(); capture = null
        groq.cancelAll()
        scope.cancel()
        speech?.shutdown(); speech = null
        Bus.running.value = false
        Bus.paused.value = false
        Bus.level.value = 0f
        Bus.status.value = "หยุดอยู่"
    }

    fun setPaused(p: Boolean) {
        Bus.paused.value = p
        if (p) { segmenter.reset(); speech?.flush() }
        refreshStatus()
    }

    /** earphones were unplugged / disconnected: stop talking at once */
    fun onRouteChanged() {
        Bus.route.value = Route.describe(app)
        if (Route.headset(app) == null) speech?.flush()
    }

    private fun onBlock(b: ShortArray) {
        if (Bus.paused.value) return
        if (micGain != 1f) {
            for (i in b.indices) b[i] = (b[i] * micGain).toInt().coerceIn(-32768, 32767).toShort()
        }
        segmenter.feed(highPass.process(b))
    }

    private fun refreshStatus() {
        Bus.status.value = when {
            Bus.paused.value -> "พักอยู่"
            busy.get() > 0 -> "กำลังแปล..."
            else -> "กำลังฟัง..."
        }
    }

    private fun buildContext(topic: String, glossaryRaw: String) {
        val glossary = glossaryRaw.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.joinToString("\n")
        val parts = mutableListOf(raw(R.raw.system_prompt))
        if (topic.isNotEmpty()) parts.add("Meeting topic: $topic")
        if (glossary.isNotEmpty()) parts.add("Meeting background and glossary (follow these spellings and meanings):\n$glossary")
        systemPrompt = parts.joinToString("\n\n")
        glossaryEntries = Glossary.parse(glossaryRaw)
        // Chinese names / jargon also go to Whisper so it spells them right
        val terms = LinkedHashSet<String>()
        Regex("[\\u4e00-\\u9fff]{2,}").findAll("$topic\n$glossary").forEach { terms.add(it.value) }
        val chosen = ArrayList<String>(); var size = 0
        for (t in terms) { if (size + t.length > 160) break; chosen.add(t); size += t.length + 1 }
        whisperPrompt = if (chosen.isNotEmpty()) "涉及:" + chosen.joinToString("、") + "。" else ""
    }

    // ---------------------------------------------------------------- thread 1: speech -> Chinese text
    private suspend fun sttLoop() {
        for (seg in segCh) {
            if (!scope.isActive) break
            if (Bus.paused.value) continue
            busy.incrementAndGet(); refreshStatus()
            Bus.hint.value = "ได้ยินเสียง กำลังถอดเป็นภาษาจีน..."
            try {
                val prompt = sttPrompt(seg.tEndMs - seg.pcm.size * 1000L / C.SAMPLE_RATE)
                val h = try { transcribe(seg.pcm, prompt) } catch (e: java.io.IOException) {
                    if (!scope.isActive) throw e
                    Thread.sleep(500); transcribe(seg.pcm, prompt)  // one more try on a network hiccup
                }
                if (h != null && h.first.isNotEmpty() && !Filters.isHallucination(h.first, prompt)) {
                    val tStart = seg.tEndMs - seg.pcm.size * 1000L / C.SAMPLE_RATE
                    // only a sure reading becomes context for the next sentence (do not carry errors forward)
                    if (!h.second) { prevZh = h.first.takeLast(C.STT_CONTEXT_CHARS); prevZhEndMs = seg.tEndMs }
                    textCh.send(Piece(h.first, tStart, seg.tEndMs, h.second))
                    Bus.hint.value = ""
                } else if (h != null && h.first.isNotEmpty()) {
                    Bus.hint.value = "ข้าม: Whisper ถอดได้ข้อความที่เหมือนมั่ว (${h.first.take(12)})"
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                if (scope.isActive) Bus.error.value = "ถอดเสียงไม่สำเร็จ: ${e.message}"
            } finally { busy.decrementAndGet(); refreshStatus() }
        }
    }

    /** Port of transcribe(): returns (Chinese text, notSure) or null when this was not usable Chinese speech. */
    /** glossary names + the end of the previous sentence (helps Whisper with cut sentences and spelling) */
    private fun sttPrompt(segStartMs: Long): String {
        val ctx = if (prevZh.isNotEmpty() && segStartMs - prevZhEndMs in 0..C.STT_CONTEXT_MAX_GAP_MS) prevZh else ""
        return whisperPrompt + ctx
    }

    private fun drop(why: String): Pair<String, Boolean>? { Bus.hint.value = "ข้าม: $why"; return null }

    private fun transcribe(pcm: ShortArray, prompt: String): Pair<String, Boolean>? {
        val peak = Dsp.audioPeak(pcm)
        var quiet = peak < C.QUIET_PEAK
        var low = false
        var retried = false
        val wav = Dsp.wav(Dsp.boostQuiet(pcm))
        val wp = prompt.ifEmpty { null }

        var data = groq.stt(wav, null, wp)                         // let Whisper say which language it hears (1 call)
        val kind = Filters.langKind(data.language)
        if (kind == "th" && Filters.THAI.findAll(data.text).count() >= 3) return drop("เป็นเสียงภาษาไทย (ไม่แปล)")
        if (kind != "zh") {
            // noisy phone audio often gets a wrong language guess: just force Chinese (this app only does zh -> th)
            data = groq.stt(wav, "zh", wp)
            low = true; retried = true
        }
        var text: String
        var minconf: Double? = null
        if (data.segs.isNotEmpty()) {
            val keep = ArrayList<String>(); val confs = ArrayList<Double>()
            for (s in data.segs) {
                if (Filters.whisperRejects(s.noSpeech, s.logprob, s.ratio, quiet)) continue
                keep.add(s.text); confs.add(s.logprob)
            }
            text = keep.joinToString("").trim()
            if (confs.isNotEmpty() && confs.min() < C.LOW_CONF) low = true
            if (confs.isNotEmpty() && confs.min() < C.SECOND_OPINION_BELOW) {
                // second opinion without the context prompt; keep whichever reading Whisper is more sure about
                try {
                    val d2 = groq.stt(wav, "zh", null)
                    val k2 = ArrayList<String>(); val c2 = ArrayList<Double>()
                    for (s in d2.segs) if (!Filters.whisperRejects(s.noSpeech, s.logprob, s.ratio, quiet)) { k2.add(s.text); c2.add(s.logprob) }
                    val t2 = k2.joinToString("").trim()
                    if (t2.isNotEmpty() && c2.isNotEmpty() && Filters.HAN.containsMatchIn(t2) && c2.min() > confs.min() + 0.1) {
                        text = t2; confs.clear(); confs.addAll(c2)
                        low = confs.min() < C.LOW_CONF
                    }
                } catch (e: java.io.IOException) { if (!scope.isActive) throw e }
            }
            minconf = confs.minOrNull()
        } else {
            text = data.text.trim()
        }
        if (text.isEmpty()) return drop("Whisper ไม่เห็นว่าเป็นเสียงพูด (peak=${peak.toInt()}) ลองเพิ่มความไวไมค์")
        val nHan = Filters.HAN.findAll(text).count()
        if (nHan == 0) return drop("ไม่ได้ยินเป็นภาษาจีน ($text)".take(60))
        if (retried && minconf != null && minconf < C.FORCED_ZH_MIN_LOGPROB && nHan < 8) return drop("Whisper ไม่มั่นใจ: ${text.take(14)}")
        if (retried && nHan < C.FORCED_ZH_MIN_CHARS) return drop("ข้อความสั้นเกินไป: ${text.take(14)}")
        if (minconf != null && minconf < C.SHORT_UNSURE && nHan <= 4) return drop("Whisper ไม่มั่นใจ: ${text.take(14)}")
        if (quiet && nHan <= 2) return drop("เสียงเบามาก: ${text.take(14)}")
        Log.d(tag, "[heard] $text (peak=${peak.toInt()} low=$low)")
        return text to low
    }

    // ---------------------------------------------------------------- thread 2: Chinese -> Thai -> voice
    private suspend fun translateLoop() {
        for (p0 in textCh) {
            if (!scope.isActive) break
            if (Bus.paused.value) continue
            var zh = p0.zh; var low = p0.low; val tStart = p0.tStart; var tEnd = p0.tEnd
            // behind schedule? take the pieces that are already waiting and translate them together
            while (zh.length < C.MERGE_MAX_CHARS) {
                val n = textCh.tryReceive().getOrNull() ?: break
                zh += n.zh; tEnd = n.tEnd; low = low || n.low
            }
            if (zh == turns.lastOrNull()?.zh && tStart - lastZhAt < C.DUP_WINDOW_MS) continue
            busy.incrementAndGet(); refreshStatus()
            try { translateTurn(zh, low, tEnd) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (scope.isActive) Bus.error.value = "แปลไม่สำเร็จ: ${e.message}" }
            finally { busy.decrementAndGet(); refreshStatus() }
        }
    }

    private fun updateLine(id: Long, f: (Line) -> Line) =
        Bus.lines.update { l -> l.map { if (it.id == id) f(it) else it } }

    private fun translateTurn(zh: String, low: Boolean, tEnd: Long) {
        val turn = Turn(nextId++, zh, "", tEnd)
        val history = turns.takeLast(C.HISTORY_PAIRS).filter { it.th.isNotEmpty() && !it.th.startsWith("(") }
        turns.add(turn); lastZhAt = tEnd
        Bus.lines.update { (it + Line(turn.id, zh, "", low, false)).takeLast(150) }

        var extra = (if (low) lowNote else "") + Glossary.note(glossaryEntries, zh)
        var attempt = 0
        var th = ""
        while (true) {
            val sink = ClauseSpeaker(zh) { phrase -> speakNow(phrase) }
            val rawOut = translate(zh, history, extra) { part ->
                val p = Filters.cleanThai(part)
                updateLine(turn.id) { it.copy(th = p) }
                sink.feed(p)
            }
            th = Filters.cleanThai(rawOut)
            val badScript = th.isNotEmpty() && (Filters.HAN2.containsMatchIn(th) || !Filters.THAI.containsMatchIn(th))
            val invented = th.isNotEmpty() && Filters.tooLong(zh, th)
            if (attempt == 0 && (badScript || invented)) {
                speech?.flush()                                    // what was said so far was wrong: stop and redo
                extra += if (badScript) retryNote else longNote
                attempt++
                continue
            }
            if (th.isEmpty()) throw IllegalStateException("โมเดลไม่ตอบกลับ")
            if (th.startsWith("(ฟังไม่ชัด")) th = "(ฟังไม่ชัด)"
            else sink.finish(th)
            break
        }
        turn.th = th
        updateLine(turn.id) { it.copy(th = th, done = true) }
        Bus.error.value = ""
        Log.d(tag, "[done] Thai ready ${(System.currentTimeMillis() - tEnd) / 1000.0}s after the speaker stopped")
    }

    private fun translate(zh: String, history: List<Turn>, extra: String, onPartial: (String) -> Unit): String {
        val m = ArrayList<Pair<String, String>>()
        m.add("system" to systemPrompt + extra)
        for (h in history) { m.add("user" to h.zh); m.add("assistant" to h.th) }
        m.add("user" to zh)
        return groq.chat(m, 0.2, 400, onPartial)
    }

    /** speak only while earphones are connected (never out of the loudspeaker in a meeting room) */
    private fun speakNow(phrase: String) {
        if (!prefs.speak || Bus.paused.value) return
        if (Route.headset(app) == null) return
        speech?.say(phrase, prefs.rate)
    }
}

/**
 * Turns the growing Thai text into short phrases to say, so the voice starts after the first
 * few words instead of after the whole sentence. The first phrase is held back until it is
 * checked (no Chinese left in it, not "(ฟังไม่ชัด)").
 */
class ClauseSpeaker(private val zh: String, private val say: (String) -> Unit) {
    private var spoken = 0
    private var muted = false
    private val breaks = charArrayOf(' ', '\n', ',', '，', '。', '!', '！', '?', '？')

    fun feed(text: String) {
        if (muted || text.startsWith("(")) return
        if (Filters.HAN2.containsMatchIn(text) || Filters.tooLong(zh, text)) { muted = true; return }
        while (true) {
            val pending = text.substring(spoken.coerceAtMost(text.length))
            var cut = -1
            for (i in (C.MIN_CHUNK - 1) until pending.length) {
                if (pending[i] in breaks) { cut = i; break }
            }
            if (cut < 0) return
            val phrase = pending.substring(0, cut + 1).trim()
            spoken += cut + 1
            if (phrase.isNotEmpty() && Filters.THAI.containsMatchIn(phrase)) say(phrase)
        }
    }

    fun finish(full: String) {
        if (muted) return
        val rest = full.substring(spoken.coerceAtMost(full.length)).trim()
        if (rest.isNotEmpty() && !rest.startsWith("(") && Filters.THAI.containsMatchIn(rest)) say(rest)
        spoken = full.length
    }
}
