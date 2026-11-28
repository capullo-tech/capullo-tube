package tech.capullo.tubecapullo.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The model the agent uses: an OpenCode model id `<provider>/<model>`, and an optional API key for
 * that provider. Without a key only OpenCode's free models answer.
 */
class ModelSettings(private val context: Context) {
    private val prefs get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val vault = KeyVault(context)

    var model: String
        get() = prefs.getString(MODEL, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL
        set(value) = prefs.edit().putString(MODEL, value.trim()).apply()

    /** The provider part of the model id: `anthropic` for `anthropic/claude-opus-5-5`. */
    val provider: String get() = model.substringBefore('/')

    /** True on OpenCode's shared free tier, which needs no key. */
    val isFreeTier: Boolean get() = provider == FREE_PROVIDER && !hasKey()

    fun hasKey(): Boolean = vault.has(provider)

    fun key(): String? = vault.get(provider)

    /** Stores the key for the current [provider]; null or blank removes it. */
    fun saveKey(key: String?) = vault.put(provider, key)

    /** OpenCode's auth store for this provider, or null when no key is set. */
    fun authJson(): String? {
        val key = key() ?: return null
        return buildJsonObject {
            put(
                provider,
                buildJsonObject {
                    put("type", "api")
                    put("key", key)
                },
            )
        }.toString()
    }

    companion object {
        const val DEFAULT_MODEL = "opencode/big-pickle"
        const val FREE_PROVIDER = "opencode"
        private const val PREFS = "agent_model"
        private const val MODEL = "model"

        /** Free OpenCode Zen models rotate; these are tried in order if the first one errors out. */
        val FALLBACK_MODELS = listOf("opencode/deepseek-v4.1-flash-free", "opencode/mimo-v2.6-flash-free")
    }
}

/**
 * API keys, encrypted with an AES-GCM key that lives in the Android Keystore (never leaves it).
 * Only the ciphertext is stored, in app-private SharedPreferences.
 */
class KeyVault(private val context: Context) {
    private val prefs = context.getSharedPreferences("agent_vault", Context.MODE_PRIVATE)

    fun get(name: String): String? {
        val blob = prefs.getString(name, null) ?: return null
        return runCatching {
            val bytes = Base64.decode(blob, Base64.NO_WRAP)
            val iv = bytes.copyOfRange(0, 12)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
        }.getOrNull()
    }

    fun has(name: String): Boolean = prefs.contains(name)

    fun put(name: String, secret: String?) {
        if (secret.isNullOrBlank()) {
            prefs.edit().remove(name).apply()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val out = cipher.iv + cipher.doFinal(secret.trim().toByteArray(Charsets.UTF_8))
        prefs.edit().putString(name, Base64.encodeToString(out, Base64.NO_WRAP)).apply()
    }

    private fun key(): SecretKey {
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
        const val ALIAS = "tubecapullo-agent-api-keys"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
