package io.pagewise.reader

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore vault (AES-256-GCM) for AI provider credentials.
 * Ensures `pagewise.db` (`native_core_settings.json`) never persists plaintext API keys.
 */
internal class NativeCredentialVault(
    context: Context,
) {
    private val prefs =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "pagewise_ai_credential_v1"
        private const val PREFS_NAME = "pagewise-credential-vault"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val ACTIVE_SLOT_PREFIX = "provider:"
        private const val KEY_VERSION_MARKER = "aiVaultVersion"
        private const val KEY_VERSION_VALUE = 1
    }

    private fun getOrCreateKey(): SecretKey? =
        runCatching {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null)
            if (existing is SecretKey) return existing
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec =
                KeyGenParameterSpec
                    .Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            generator.init(spec)
            generator.generateKey()
        }.getOrNull()

    fun putSecret(
        slot: String,
        plaintext: String,
    ) {
        if (slot.isBlank()) return
        if (plaintext.isEmpty()) {
            prefs.edit().remove(slot).apply()
            return
        }
        val key = getOrCreateKey() ?: return
        runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val encoded =
                Base64.encodeToString(iv, Base64.NO_WRAP) +
                    ":" +
                    Base64.encodeToString(encrypted, Base64.NO_WRAP)
            prefs.edit().putString(slot, encoded).apply()
        }
    }

    fun getSecret(slot: String): String {
        if (slot.isBlank()) return ""
        val packed = prefs.getString(slot, null) ?: return ""
        val sep = packed.indexOf(':')
        if (sep <= 0 || sep >= packed.length - 1) return ""
        val key = getOrCreateKey() ?: return ""
        return runCatching {
            val iv = Base64.decode(packed.substring(0, sep), Base64.NO_WRAP)
            val ciphertext = Base64.decode(packed.substring(sep + 1), Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun slotFor(providerId: String): String = "$ACTIVE_SLOT_PREFIX${providerId.trim().lowercase()}"

    /**
     * Extracts active and per-profile API keys into the Keystore vault and returns a scrubbed
     * deep copy safe to persist in `native_core_settings.json`.
     */
    fun scrubForPersistence(settings: JSONObject): JSONObject {
        val copy = JSONObject(settings.toString())
        val activeProvider = copy.optString("aiProvider").trim()
        val profiles = copy.optJSONObject("aiProfiles")
        if (profiles != null) {
            val iter = profiles.keys()
            while (iter.hasNext()) {
                val providerId = iter.next()
                val profile = profiles.optJSONObject(providerId) ?: continue
                if (profile.has("apiKey")) {
                    val keyVal = profile.optString("apiKey", "")
                    if (providerId != activeProvider) {
                        putSecret(slotFor(providerId), keyVal)
                    }
                    profile.put("apiKey", "")
                }
            }
        }
        if (activeProvider.isNotEmpty() && copy.has("aiApiKey")) {
            putSecret(slotFor(activeProvider), copy.optString("aiApiKey", ""))
        }
        if (copy.has("aiApiKey")) {
            copy.put("aiApiKey", "")
        }
        copy.put(KEY_VERSION_MARKER, KEY_VERSION_VALUE)
        return copy
    }

    data class HydrateResult(
        val settings: JSONObject,
        val migrated: Boolean,
    )

    /**
     * Hydrates runtime settings from the Keystore vault. If legacy plaintext API keys are found in
     * SQLite JSON, migrates them into the vault and flags `migrated = true` so the caller scrubs SQLite.
     */
    fun hydrateFromVault(settings: JSONObject): HydrateResult {
        val copy = JSONObject(settings.toString())
        copy.remove(KEY_VERSION_MARKER)
        var migrated = false
        val activeProvider = copy.optString("aiProvider").trim()
        val profiles = copy.optJSONObject("aiProfiles")
        if (profiles != null) {
            val iter = profiles.keys()
            while (iter.hasNext()) {
                val providerId = iter.next()
                val profile = profiles.optJSONObject(providerId) ?: continue
                val slot = slotFor(providerId)
                val legacy = profile.optString("apiKey", "")
                if (legacy.isNotEmpty()) {
                    putSecret(slot, legacy)
                    migrated = true
                }
                val secret = if (legacy.isNotEmpty()) legacy else getSecret(slot)
                profile.put("apiKey", secret)
            }
        }
        if (activeProvider.isNotEmpty()) {
            val slot = slotFor(activeProvider)
            val legacyActive = copy.optString("aiApiKey", "")
            if (legacyActive.isNotEmpty()) {
                putSecret(slot, legacyActive)
                migrated = true
            }
            val secret = if (legacyActive.isNotEmpty()) legacyActive else getSecret(slot)
            copy.put("aiApiKey", secret)
        }
        return HydrateResult(copy, migrated)
    }
}
