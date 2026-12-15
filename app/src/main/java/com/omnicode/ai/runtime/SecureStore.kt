package com.omnicode.ai.runtime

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
 * Stores the user's API key encrypted with an Android Keystore AES-GCM key,
 * instead of plain text in SharedPreferences. Old plain-text keys are migrated
 * on first read and then removed.
 */
object SecureStore {
    private const val PREFS = "omnicode_keys"
    private const val KEY_ALIAS = "omnicode_api_key"
    private const val ENC_KEY = "api_key_enc"
    private const val PLAIN_KEY = "api_key"

    fun getApiKey(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val enc = prefs.getString(ENC_KEY, null)
        if (!enc.isNullOrEmpty()) {
            decrypt(enc)?.let { return it }
        }
        // Migrate a legacy plain-text key, then wipe it.
        val plain = prefs.getString(PLAIN_KEY, "") ?: ""
        if (plain.isNotEmpty()) {
            setApiKey(context, plain)
        }
        return plain
    }

    fun setApiKey(context: Context, value: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (value.isEmpty()) {
            prefs.edit().remove(ENC_KEY).remove(PLAIN_KEY).apply()
            return
        }
        val enc = encrypt(value)
        if (enc != null) {
            prefs.edit().putString(ENC_KEY, enc).remove(PLAIN_KEY).apply()
        } else {
            // Keystore unavailable (very old/broken device): keep working.
            prefs.edit().putString(PLAIN_KEY, value).apply()
        }
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let {
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String? = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val bytes = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(iv + bytes, Base64.NO_WRAP)
    } catch (e: Exception) {
        null
    }

    private fun decrypt(encoded: String): String? = try {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        val iv = raw.copyOfRange(0, 12)
        val bytes = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(bytes), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }
}
