package com.folotoy.passportrecorder.feishu

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Secrets are tied to this app installation. The field name is authenticated with the value. */
internal class FeishuSecrets(private val prefs: SharedPreferences) {
    fun read(name: String, default: String = ""): String {
        val stored = prefs.getString(name, null) ?: return default
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(PREFIX)) {
            // Upgrade values saved by older versions. Never write back plaintext.
            return runCatching {
                put(prefs.edit(), name, stored).apply()
                stored
            }.getOrDefault("")
        }
        return runCatching {
            val bytes = Base64.getDecoder().decode(stored.removePrefix(PREFIX))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(name.toByteArray())
            cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
        }.getOrDefault("")
    }

    fun put(editor: SharedPreferences.Editor, name: String, value: String): SharedPreferences.Editor {
        if (value.isBlank()) return editor.putString(name, "")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.toByteArray())
        val bytes = cipher.iv + cipher.doFinal(value.toByteArray())
        return editor.putString(name, PREFIX + Base64.getEncoder().encodeToString(bytes))
    }

    private companion object {
        const val PREFIX = "sealed.v1."
        const val ALIAS = "passport.feishu.v1"

        @Synchronized
        fun key(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = store.getKey(ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val spec = KeyGenParameterSpec.Builder(
                ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                .apply { init(spec) }.generateKey()
        }
    }
}
