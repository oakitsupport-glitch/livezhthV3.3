package app.livezhth

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** One-pole high-pass filter that remembers its state between 0.1 s blocks. */
class HighPass(cutoffHz: Double = C.HP_CUTOFF_HZ) {
    private val a: Double
    private var prevIn = 0.0
    private var prevOut = 0.0

    init {
        val rc = 1.0 / (2.0 * Math.PI * cutoffHz)
        val dt = 1.0 / C.SAMPLE_RATE
        a = rc / (rc + dt)
    }

    fun process(b: ShortArray): ShortArray {
        val out = ShortArray(b.size)
        for (i in b.indices) {
            val x = b[i].toDouble()
            val y = a * (prevOut + x - prevIn)
            prevIn = x; prevOut = y
            out[i] = y.toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }
}

object Dsp {
    fun rms(b: ShortArray): Double {
        if (b.isEmpty()) return 0.0
        var s = 0.0
        for (x in b) s += x.toDouble() * x
        return sqrt(s / b.size)
    }

    /** numpy-style linear percentile */
    fun percentile(values: List<Double>, p: Double): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        val pos = p / 100.0 * (s.size - 1)
        val lo = floor(pos).toInt()
        val hi = min(lo + 1, s.size - 1)
        return s[lo] + (s[hi] - s[lo]) * (pos - lo)
    }

    /** Amplify a quiet piece (far speaker). Never lowers the volume. */
    fun boostQuiet(pcm: ShortArray): ShortArray {
        if (pcm.isEmpty()) return pcm
        val a = IntArray(pcm.size) { abs(pcm[it].toInt()) }
        a.sort()
        val pos = 0.995 * (a.size - 1)
        val lo = floor(pos).toInt()
        val hi = min(lo + 1, a.size - 1)
        val level = a[lo] + (a[hi] - a[lo]) * (pos - lo)
        if (level < 1.0) return pcm
        val gain = min(C.GAIN_MAX, C.GAIN_TARGET / level)
        if (gain <= 1.05) return pcm
        return ShortArray(pcm.size) { (pcm[it] * gain).toInt().coerceIn(-32768, 32767).toShort() }
    }

    /** RMS of the loudest 0.1 s block, before amplification */
    fun audioPeak(pcm: ShortArray): Double {
        val n = pcm.size / C.BLOCK
        if (n == 0) return rms(pcm)
        var best = 0.0
        for (i in 0 until n) best = max(best, rms(pcm.copyOfRange(i * C.BLOCK, (i + 1) * C.BLOCK)))
        return best
    }

    fun wav(pcm: ShortArray): ByteArray {
        val dataLen = pcm.size * 2
        val out = ByteArrayOutputStream(44 + dataLen)
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + dataLen); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
        h.putInt(C.SAMPLE_RATE); h.putInt(C.SAMPLE_RATE * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(dataLen)
        out.write(h.array())
        val body = ByteBuffer.allocate(dataLen).order(ByteOrder.LITTLE_ENDIAN)
        for (x in pcm) body.putShort(x)
        out.write(body.array())
        return out.toByteArray()
    }
}
