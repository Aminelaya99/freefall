package dev.freefall.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Settings in SharedPreferences. API keys are encrypted with an AES-GCM key
 * that lives in the Android Keystore and never leaves it; the app keeps no
 * backup (allowBackup=false).
 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("freefall", Context.MODE_PRIVATE)

    var provider: Provider
        get() = Provider.of(sp.getString("provider", null))
        set(v) = sp.edit().putString("provider", v.name).apply()

    fun model(p: Provider = provider): String = sp.getString("model_${p.name}", "")!!.trim().ifBlank { p.defaultModel }
    fun typedModel(p: Provider = provider): String = sp.getString("model_${p.name}", "")!!
    fun setModel(p: Provider, v: String) = sp.edit().putString("model_${p.name}", v.trim()).apply()

    var baseUrl: String
        get() = sp.getString("base_url", Provider.LOCAL.baseUrl)!!
        set(v) = sp.edit().putString("base_url", v.trim()).apply()

    var mode: Mode
        get() = Mode.of(sp.getString("mode", null))
        set(v) = sp.edit().putString("mode", v.key).apply()

    var voiceLanguage: String
        get() = sp.getString("voice_language", "")!!
        set(v) = sp.edit().putString("voice_language", v).apply()

    var maxSteps: Int
        get() = sp.getInt("max_steps", 25)
        set(v) = sp.edit().putInt("max_steps", v.coerceIn(3, 80)).apply()

    fun accepted(company: String) = sp.getStringSet("accepted", emptySet())!!.contains(company)
    fun accept(company: String) = sp.edit().putStringSet("accepted", sp.getStringSet("accepted", emptySet())!! + company).apply()

    fun hasKey(p: Provider) = sp.contains("key_${p.name}")

    fun key(p: Provider): String? {
        val stored = sp.getString("key_${p.name}", null) ?: return null
        return try {
            val raw = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, raw, 0, 12))
            String(cipher.doFinal(raw, 12, raw.size - 12))
        } catch (e: Exception) {
            null
        }
    }

    fun saveKey(p: Provider, key: String) {
        val k = key.trim()
        if (k.isEmpty()) {
            sp.edit().remove("key_${p.name}").apply()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, secret())
        val out = cipher.iv + cipher.doFinal(k.toByteArray())
        sp.edit().putString("key_${p.name}", Base64.encodeToString(out, Base64.NO_WRAP)).apply()
    }

    private fun secret(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private companion object {
        const val ALIAS = "freefall-api-keys"
        const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
