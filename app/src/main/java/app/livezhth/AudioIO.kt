package app.livezhth

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Which earphones are connected right now. */
object Route {
    private fun types(): List<Int> {
        val t = mutableListOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID,
        )
        if (Build.VERSION.SDK_INT >= 31) t.add(AudioDeviceInfo.TYPE_BLE_HEADSET)
        return t
    }

    fun headset(ctx: Context): AudioDeviceInfo? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val ok = types()
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in ok }
    }

    fun describe(ctx: Context): String {
        val d = headset(ctx) ?: return "ไม่พบหูฟัง: จะไม่พูดออกลำโพง (แสดงเป็นข้อความอย่างเดียว)"
        val name = d.productName?.toString().orEmpty()
        return "ส่งเสียงเข้าหูฟัง: " + if (name.isNotBlank()) name else "เชื่อมต่ออยู่"
    }
}

/**
 * Records from the PHONE's own microphone (never the earphone mic: using it would switch Bluetooth
 * into call mode and make the sound in your ears mono and muffled).
 */
class AudioCapture(
    private val ctx: Context,
    private val onBlock: (ShortArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var running = false
    private var rec: AudioRecord? = null
    private var thread: Thread? = null

    @Suppress("MissingPermission")
    fun start() {
        val min = AudioRecord.getMinBufferSize(C.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)   // VOICE_RECOGNITION's noise suppression mutes distant speakers on many phones
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(C.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            )
            .setBufferSizeInBytes(maxOf(min, C.SAMPLE_RATE * 4))
            .build()
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            onError("เปิดไมโครโฟนไม่ได้ (อาจมีแอปอื่นหรือสายโทรเข้าใช้อยู่)")
            return
        }
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            ?.let { r.setPreferredDevice(it) }
        rec = r
        running = true
        r.startRecording()
        thread = Thread({
            val block = ShortArray(C.BLOCK)
            while (running) {
                var got = 0
                while (got < C.BLOCK && running) {
                    val n = r.read(block, got, C.BLOCK - got, AudioRecord.READ_BLOCKING)
                    if (n < 0) { onError("ไมโครโฟนหยุดทำงาน (รหัส $n)"); running = false; break }
                    got += n
                }
                if (running && got == C.BLOCK) onBlock(block.copyOf())
            }
        }, "mic").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun stop() {
        running = false
        try { thread?.join(500) } catch (_: InterruptedException) {}
        rec?.let { try { it.stop() } catch (_: IllegalStateException) {}; it.release() }
        rec = null
    }
}

/**
 * Speaks Thai into the earphones with Android's own TextToSpeech (no network, starts instantly).
 * Phrases queue up; when the speaker is faster than we can talk, the voice speeds up a little,
 * and a long backlog is dropped so you always hear what is being said NOW.
 */
class SpeechOut(private val ctx: Context) : TextToSpeech.OnInitListener {
    private val tts = TextToSpeech(ctx, this)
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val live = ConcurrentHashMap.newKeySet<String>()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var ready = false
    private var focus: AudioFocusRequest? = null

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) { Bus.error.value = "เครื่องไม่มีตัวอ่านออกเสียง (TTS)"; return }
        val r = tts.setLanguage(Locale("th", "TH"))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            Bus.error.value = "ยังไม่มีเสียงภาษาไทยในเครื่อง: ตั้งค่า > ระบบ > ภาษา > การอ่านออกเสียง แล้วดาวน์โหลดเสียงไทย"
            return
        }
        tts.setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) = finished(id)
            @Deprecated("deprecated in API") override fun onError(id: String?) = finished(id)
            override fun onStop(id: String?, interrupted: Boolean) = finished(id)
        })
        ready = true
    }

    private fun finished(id: String?) {
        if (id != null) live.remove(id)
        if (live.isEmpty()) main.postDelayed({ if (live.isEmpty()) abandonFocus() }, 1500)
    }

    val pending: Int get() = live.size

    fun say(text: String, baseRate: Float) {
        if (!ready || text.isBlank()) return
        if (live.size >= C.MAX_PENDING) flush()                       // far behind: forget the old, say the new
        takeFocus()
        val rate = (baseRate * (1f + 0.12f * maxOf(0, live.size - 1))).coerceAtMost(1.6f)
        tts.setSpeechRate(rate)
        val id = UUID.randomUUID().toString()
        live.add(id)
        tts.speak(text, TextToSpeech.QUEUE_ADD, null, id)
    }

    fun flush() {
        live.clear()
        if (ready) tts.stop()
    }

    private fun takeFocus() {
        if (focus != null) return
        val f = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            ).build()
        am.requestAudioFocus(f)
        focus = f
    }

    private fun abandonFocus() {
        focus?.let { am.abandonAudioFocusRequest(it) }
        focus = null
    }

    fun shutdown() {
        flush(); abandonFocus()
        tts.shutdown()
    }
}
