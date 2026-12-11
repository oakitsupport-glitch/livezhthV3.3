package app.livezhth

import kotlin.math.max
import kotlin.math.min

/**
 * Cuts the continuous microphone stream (0.1 s blocks) into sentence-sized pieces.
 * Port of segmenter() in live_zh_th.py: adaptive room-noise level, hysteresis, cut at the quietest
 * spot of a long sentence. (Silero VAD is not included; see README.)
 */
class Segmenter(
    private val onSegment: (Segment) -> Unit,
    private val onLevel: (Float) -> Unit,
    private val onDrop: (String) -> Unit = {},
) {
    class Segment(val pcm: ShortArray, val tEndMs: Long, val forced: Boolean)

    private val pre = java.util.ArrayDeque<ShortArray>()
    private var buf = ArrayList<ShortArray>()
    private var rs = ArrayList<Double>()
    private var voiced = 0
    private var silent = 0
    private var speaking = false
    private var peak = 0.0
    private val calib = ArrayList<Double>()
    private var noise = 0.0
    private var calibrated = false

    @Synchronized
    fun reset() {
        clearSpeaking()
    }

    private fun clearSpeaking() {
        buf = ArrayList(); rs = ArrayList()
        voiced = 0; silent = 0; speaking = false; peak = 0.0
        pre.clear()
    }

    private fun threshold() = max(C.MIN_THRESHOLD, noise * C.NOISE_FACTOR)

    @Synchronized
    fun feed(block: ShortArray) {
        val r = Dsp.rms(block)
        if (!calibrated) {
            calib.add(r)
            onLevel((r / 1500.0).coerceIn(0.0, 1.0).toFloat())
            if (calib.size >= 10) {
                noise = min(C.NOISE_CAP, Dsp.percentile(calib, 30.0))
                calibrated = true
            }
            return
        }
        val th = threshold()
        onLevel((r / (th * 4.0)).coerceIn(0.0, 1.0).toFloat())

        if (!speaking) {
            if (r > th) {
                speaking = true
                buf = ArrayList(pre); buf.add(block)
                rs = arrayListOf(r)
                voiced = 1; silent = 0; peak = r
            } else {
                pre.addLast(block)
                while (pre.size > C.PRE_ROLL_BLOCKS) pre.removeFirst()
                noise = min(C.NOISE_CAP, 0.98 * noise + 0.02 * r)  // follow the room noise slowly
            }
            return
        }

        buf.add(block); rs.add(r)
        peak = max(peak, r)
        if (r > th * C.CONT_FACTOR) { voiced++; silent = 0 } else silent++

        val need = if (buf.size < C.LONG_SEG_BLOCKS) C.END_SILENCE_BLOCKS else C.LONG_END_SILENCE_BLOCKS
        if (silent >= need) {
            val body = max(1, buf.size - silent)
            val keep = body + min(silent, C.TAIL_KEEP_BLOCKS)  // keep a little silence at the end, drop the rest
            emit(buf.subList(0, keep).toList(), voiced, body, peak, false, silent, th)
            clearSpeaking()
        } else if (buf.size >= C.MAX_SEG_BLOCKS) {
            if (rs.min() > th * 0.9) {
                // not one quiet block in 15 s: constant noise (fan, hum), not a person
                noise = min(C.NOISE_CAP, max(noise, Dsp.percentile(rs, 10.0) / 2.5))
                onDrop("มีเสียงรบกวนคงที่ (พัดลม/แอร์) ข้าม")
                clearSpeaking()
                return
            }
            // cut at the quietest block of the last few seconds
            val lo = max(1, buf.size - C.CUT_SEARCH_BLOCKS)
            var cut = buf.size - 1
            var best = Double.MAX_VALUE
            for (i in lo until buf.size - 1) if (rs[i] < best) { best = rs[i]; cut = i }
            if (rs[cut] > th * C.CONT_FACTOR * 1.5) cut = buf.size - 1  // no real dip
            val head = buf.subList(0, cut + 1).toList()
            val headRs = rs.subList(0, cut + 1).toList()
            val restBuf = ArrayList(buf.subList(cut + 1, buf.size))
            val restRs = ArrayList(rs.subList(cut + 1, rs.size))
            buf = restBuf; rs = restRs
            val nHead = headRs.count { it > th * C.CONT_FACTOR }
            emit(head, nHead, head.size, headRs.max(), true, buf.size, th)
            voiced = rs.count { it > th * C.CONT_FACTOR }
            silent = 0
            for (x in rs.asReversed()) { if (x > th * C.CONT_FACTOR) break; silent++ }
            peak = rs.maxOrNull() ?: 0.0
        }
    }

    private fun emit(blocks: List<ShortArray>, nVoiced: Int, body: Int, pk: Double, forced: Boolean, tailBlocks: Int, th: Double) {
        val ok = nVoiced >= C.MIN_VOICED_BLOCKS && body > 0 &&
            nVoiced.toDouble() / body >= C.MIN_VOICED_RATIO && pk >= th * C.PEAK_FACTOR
        if (!ok) { onDrop("ได้ยินเสียงแต่สั้น/เบาเกินไป ข้าม (ลองเพิ่มความไวไมค์หรือวางมือถือใกล้คนพูด)"); return }
        var n = 0
        for (b in blocks) n += b.size
        val pcm = ShortArray(n)
        var o = 0
        for (b in blocks) { System.arraycopy(b, 0, pcm, o, b.size); o += b.size }
        onSegment(Segment(pcm, System.currentTimeMillis() - tailBlocks * 100L, forced))
    }
}
