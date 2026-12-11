package app.livezhth

/** Numbers ported 1:1 from live_zh_th.py. QUIET_PEAK / MIN_THRESHOLD were tuned on a PC microphone:
 *  if the phone mic behaves differently, these are the first things to adjust. */
object C {
    const val SAMPLE_RATE = 16000
    const val BLOCK = 1600                    // 0.1 s
    const val END_SILENCE_BLOCKS = 6          // 0.6 s of silence ends a sentence
    const val LONG_SEG_BLOCKS = 80
    const val LONG_END_SILENCE_BLOCKS = 4
    const val MAX_SEG_BLOCKS = 150            // force a cut after 15 s
    const val CUT_SEARCH_BLOCKS = 30
    const val MIN_VOICED_BLOCKS = 3
    const val MIN_VOICED_RATIO = 0.20
    const val PEAK_FACTOR = 1.15
    const val CONT_FACTOR = 0.6
    const val NOISE_CAP = 400.0
    const val MIN_THRESHOLD = 45.0     // phone mics are much quieter than a PC headset mic
    const val NOISE_FACTOR = 2.5
    const val PRE_ROLL_BLOCKS = 5          // keep 0.5 s before the first loud block (soft Mandarin onsets)
    const val TAIL_KEEP_BLOCKS = 3            // keep 0.3 s of silence after the last word

    const val HP_CUTOFF_HZ = 90.0             // cut handling rumble / table thumps / AC hum below this
    const val STT_CONTEXT_CHARS = 40          // tail of the previous Chinese sentence given to Whisper
    const val STT_CONTEXT_MAX_GAP_MS = 8_000L // ...only if the previous sentence ended this recently

    const val GAIN_TARGET = 9000.0
    const val GAIN_MAX = 5.0

    const val FORCED_ZH_MIN_LOGPROB = -0.9
    const val FORCED_ZH_MIN_CHARS = 3
    const val SHORT_UNSURE = -0.9
    const val LOW_CONF = -0.8
    const val SECOND_OPINION_BELOW = -1.0     // only then spend a 2nd Whisper call (Groq free tier: ~20 calls/min)
    const val QUIET_PEAK = 120.0
    const val DEFAULT_MIC_GAIN = 3.0f         // software gain applied to the phone mic before everything else

    const val HISTORY_PAIRS = 8
    const val MERGE_MAX_CHARS = 70
    const val DUP_WINDOW_MS = 20_000L

    // --- phone / earphone output ---
    const val MIN_CHUNK = 14        // speak a Thai phrase as soon as it has this many characters and a natural break
    const val MAX_PENDING = 7       // more spoken phrases than this waiting -> drop the backlog

    const val STT_MODEL = "whisper-large-v3"
    const val STT_FALLBACK = "whisper-large-v3-turbo"   // separate quota; used when the main one is rate-limited / unavailable
    const val DEFAULT_CHAT_MODEL = "openai/gpt-oss-120b"
    // llama-3.3-70b-versatile was shut down by Groq on 2026-08-16 (and qwen3-32b / llama-4-scout on 07-17): never use them
    val CHAT_FALLBACKS = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3.6-27b")
}
