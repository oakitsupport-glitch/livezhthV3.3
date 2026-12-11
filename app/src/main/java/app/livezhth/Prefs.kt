package app.livezhth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Settings. The Groq key is stored encrypted (Android Keystore). */
class Prefs(ctx: Context) {
    private val sp: SharedPreferences = try {
        val mk = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            ctx, "secure_prefs", mk,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    } catch (e: Exception) {
        ctx.getSharedPreferences("plain_prefs", Context.MODE_PRIVATE)
    }

    var groqKey: String
        get() = sp.getString("groq_key", "") ?: ""
        set(v) = sp.edit().putString("groq_key", v).apply()
    var topic: String
        get() = sp.getString("topic", "") ?: ""
        set(v) = sp.edit().putString("topic", v).apply()
    var glossary: String
        get() = sp.getString("glossary", "") ?: ""
        set(v) = sp.edit().putString("glossary", v).apply()
    var speak: Boolean
        get() = sp.getBoolean("speak", true)
        set(v) = sp.edit().putBoolean("speak", v).apply()
    var micGain: Float
        get() = sp.getFloat("mic_gain", C.DEFAULT_MIC_GAIN)
        set(v) = sp.edit().putFloat("mic_gain", v).apply()
    var rate: Float
        get() = sp.getFloat("rate", 1.1f)
        set(v) = sp.edit().putFloat("rate", v).apply()
}
