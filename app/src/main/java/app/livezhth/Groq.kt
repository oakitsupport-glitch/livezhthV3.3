package app.livezhth

import android.os.SystemClock
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.max

class ApiException(val code: Int, message: String) : Exception(message)
class SttSeg(val text: String, val noSpeech: Double, val logprob: Double, val ratio: Double)
class SttResult(val language: String, val text: String, val segs: List<SttSeg>)

class Groq(private val key: String) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var closed = false
    @Volatile var chatModel: String = C.DEFAULT_CHAT_MODEL
    @Volatile private var sttModel: String = C.STT_MODEL

    /** stop every request that is running right now (used when the user presses stop) */
    fun cancelAll() {
        closed = true
        calls.forEach { it.cancel() }
        calls.clear()
    }

    private fun <T> request(build: () -> Request, retries: Int, maxWaitMs: Long, block: (Response) -> T): T {
        var attempt = 0
        while (true) {
            if (closed) throw IOException("closed")
            val call = http.newCall(build())
            calls.add(call)
            var retry = false
            var waitMs = 0L
            var out: T? = null
            try {
                call.execute().use { resp ->
                    if (resp.code in RETRYABLE && attempt < retries) {
                        retry = true
                        val sec = resp.header("retry-after")?.toDoubleOrNull() ?: 1.5
                        waitMs = (sec * 1000).toLong().coerceIn(500L, maxWaitMs)
                    } else {
                        if (resp.code != 200) {
                            val body = resp.body?.string().orEmpty().take(200)
                            val hint = if (resp.code == 429) " (ใช้เกินโควตาของ Groq ต่อนาที/ต่อวัน)" else ""
                            throw ApiException(resp.code, "HTTP ${resp.code}$hint $body")
                        }
                        out = block(resp)
                    }
                }
            } finally {
                calls.remove(call)
            }
            if (retry) { attempt++; Thread.sleep(waitMs); continue }
            @Suppress("UNCHECKED_CAST")
            return out as T
        }
    }

    fun stt(wav: ByteArray, language: String?, prompt: String?): SttResult {
        val model = sttModel
        try {
            return sttOnce(model, wav, language, prompt)
        } catch (e: ApiException) {
            if (e.code !in intArrayOf(400, 403, 404, 429) || model == C.STT_FALLBACK) throw e
            val out = sttOnce(C.STT_FALLBACK, wav, language, prompt)   // turbo has its own quota
            if (e.code != 429) sttModel = C.STT_FALLBACK
            return out
        }
    }

    private fun sttOnce(model: String, wav: ByteArray, language: String?, prompt: String?): SttResult {
        val text = request({
            val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", "audio.wav", wav.toRequestBody("audio/wav".toMediaType()))
                .addFormDataPart("model", model)
                .addFormDataPart("response_format", "verbose_json")
                .addFormDataPart("temperature", "0")
            if (language != null) mb.addFormDataPart("language", language)
            if (!prompt.isNullOrEmpty()) mb.addFormDataPart("prompt", prompt)
            Request.Builder().url("$BASE/audio/transcriptions")
                .header("Authorization", "Bearer $key").post(mb.build()).build()
        }, 2, 4000) { it.body!!.string() }
        val j = JSONObject(text)
        val segs = ArrayList<SttSeg>()
        val arr = j.optJSONArray("segments")
        if (arr != null) for (i in 0 until arr.length()) {
            val s = arr.getJSONObject(i)
            segs.add(SttSeg(s.optString("text", ""), s.optDouble("no_speech_prob", 0.0),
                s.optDouble("avg_logprob", 0.0), s.optDouble("compression_ratio", 1.0)))
        }
        return SttResult(j.optString("language", ""), j.optString("text", ""), segs)
    }

    /** messages = (role, content). onPartial gets the cleaned text so far (streaming). */
    fun chat(messages: List<Pair<String, String>>, temperature: Double, maxTokens: Int, onPartial: ((String) -> Unit)?): String {
        val first = chatModel
        val order = listOf(first) + C.CHAT_FALLBACKS.filter { it != first }
        var firstErr: ApiException? = null
        var lastErr: ApiException? = null
        for (m in order) {
            try {
                val out = chatTry(m, messages, temperature, maxTokens, onPartial)
                // first model gone / forbidden -> switch for good; only rate-limited -> borrow this one once
                if (m != first && firstErr != null && firstErr.code != 429) chatModel = m
                return out
            } catch (e: ApiException) {
                if (e.code !in intArrayOf(400, 403, 404, 429)) throw e
                if (firstErr == null) firstErr = e
                lastErr = e
            }
        }
        throw lastErr ?: IOException("chat failed")
    }

    private fun chatTry(model: String, m: List<Pair<String, String>>, t: Double, max: Int, onPartial: ((String) -> Unit)?): String {
        try {
            return chatOnce(model, m, t, max, onPartial)
        } catch (e: IOException) {
            if (closed || onPartial == null) throw e
            return chatOnce(model, m, t, max, null)   // stream broke: once more without streaming
        }
    }

    private fun chatOnce(model: String, messages: List<Pair<String, String>>, temperature: Double, maxTokens: Int, onPartial: ((String) -> Unit)?): String {
        val stream = onPartial != null
        val msgs = JSONArray()
        messages.forEach { (role, content) -> msgs.put(JSONObject().put("role", role).put("content", content)) }
        val p = JSONObject().put("model", model).put("messages", msgs)
            .put("temperature", temperature).put("top_p", 0.9).put("max_tokens", maxTokens)
        if ("gpt-oss" in model.lowercase()) {
            p.put("reasoning_effort", "low").put("include_reasoning", false).put("max_tokens", max(maxTokens, 1500))
        }
        if (stream) p.put("stream", true)
        val body = p.toString().toRequestBody("application/json".toMediaType())
        return request({
            Request.Builder().url("$BASE/chat/completions")
                .header("Authorization", "Bearer $key").post(body).build()
        }, 1, 2000) { resp ->
            if (!stream) {
                val msg = JSONObject(resp.body!!.string()).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                Filters.cleanLlm(if (msg.isNull("content")) "" else msg.getString("content"))
            } else {
                val src = resp.body!!.source()
                val raw = StringBuilder()
                var last = 0L
                while (true) {
                    val line = src.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val chunk = line.substring(5).trim()
                    if (chunk == "[DONE]") break
                    val delta = try {
                        val d = JSONObject(chunk).getJSONArray("choices").getJSONObject(0).optJSONObject("delta")
                        if (d == null || d.isNull("content")) "" else d.getString("content")
                    } catch (e: Exception) { "" }
                    if (delta.isEmpty()) continue
                    raw.append(delta)
                    val now = SystemClock.elapsedRealtime()
                    if (now - last >= 80) {
                        last = now
                        val part = Filters.cleanLlm(raw.toString())
                        if (part.isNotEmpty()) onPartial!!(part)
                    }
                }
                Filters.cleanLlm(raw.toString())
            }
        }
    }

    companion object {
        private const val BASE = "https://api.groq.com/openai/v1"
        private val RETRYABLE = intArrayOf(429, 500, 502, 503, 504)
    }
}
