package com.kenshi.multimanager.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AndroidKeyStore AES-GCM encrypted cookie vault for saved accounts and virtual user slots.
 * Replaces plaintext SharedPreferences cookie storage while preventing disk/prefs contention.
 */
object CryptoVault {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "kenshi_vault_aes_v2"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_LEN_BITS = 128

    private val lock = Any()

    private fun vaultDir(context: Context): File {
        return File(context.applicationContext.filesDir, "vault").apply {
            if (!exists()) mkdirs()
        }
    }

    private fun getOrCreateKey(): SecretKey? {
        return runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return@runCatching existing

            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            gen.generateKey()
        }.getOrNull()
    }

    fun encryptText(plain: String): String {
        val key = getOrCreateKey() ?: return "RAW:" + Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val obj = JSONObject()
                .put("v", 2)
                .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                .put("ct", Base64.encodeToString(enc, Base64.NO_WRAP))
            obj.toString()
        }.getOrElse {
            "RAW:" + Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
    }

    fun decryptText(encoded: String): String? {
        if (encoded.isBlank()) return null
        if (encoded.startsWith("RAW:")) {
            return runCatching {
                String(Base64.decode(encoded.removePrefix("RAW:"), Base64.NO_WRAP), Charsets.UTF_8)
            }.getOrNull()
        }
        val key = getOrCreateKey() ?: return null
        return runCatching {
            val obj = JSONObject(encoded)
            val iv = Base64.decode(obj.getString("iv"), Base64.NO_WRAP)
            val ct = Base64.decode(obj.getString("ct"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LEN_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    fun sha256Short(input: String): String {
        if (input.isBlank()) return ""
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    fun writeInstanceCookie(context: Context, userId: Int, cookie: String) {
        synchronized(lock) {
            val f = File(vaultDir(context), "instance_$userId.txt")
            if (cookie.isBlank()) {
                if (f.exists()) f.delete()
                return
            }
            val payload = JSONObject()
                .put("cookie", cookie)
                .put("hash", sha256Short(cookie))
                .put("updatedAt", System.currentTimeMillis())
                .toString()
            val enc = encryptText(payload)
            val tmp = File(vaultDir(context), "instance_$userId.tmp")
            tmp.writeText(enc, Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(enc, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun readInstanceCookie(context: Context, userId: Int): Pair<String, Long>? {
        synchronized(lock) {
            val f = File(vaultDir(context), "instance_$userId.txt")
            if (!f.exists()) return null
            val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return null
            val plain = decryptText(raw) ?: return null
            return runCatching {
                val obj = JSONObject(plain)
                val ck = obj.optString("cookie", "")
                val ts = obj.optLong("updatedAt", f.lastModified())
                if (ck.isBlank()) null else (ck to ts)
            }.getOrNull()
        }
    }

    fun saveAccountCookie(context: Context, accountId: String, cookie: String) {
        synchronized(lock) {
            val f = File(vaultDir(context), "acc_$accountId.txt")
            if (cookie.isBlank()) {
                if (f.exists()) f.delete()
                return
            }
            f.writeText(encryptText(cookie), Charsets.UTF_8)
        }
    }

    fun readAccountCookie(context: Context, accountId: String): String? {
        synchronized(lock) {
            val f = File(vaultDir(context), "acc_$accountId.txt")
            if (!f.exists()) return null
            val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return null
            return decryptText(raw)
        }
    }

    fun removeAccountCookie(context: Context, accountId: String) {
        synchronized(lock) {
            File(vaultDir(context), "acc_$accountId.txt").delete()
        }
    }
}
