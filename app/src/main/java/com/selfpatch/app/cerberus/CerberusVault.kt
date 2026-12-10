package com.selfpatch.app.cerberus

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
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
 * Task 1 (CERBERUS / t1-7): Hardware-backed AES-256-GCM Vault using Android Keystore / StrongBox.
 */
class CerberusVault private constructor(private val app: Context) {

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "cerberus_master_aes256_gcm_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PREFS_NAME = "cerberus_vault_enc"
        private const val PREFIX = "v1:"
        private const val IV_LEN = 12
        private const val TAG_BITS = 128

        @Volatile private var inst: CerberusVault? = null

        fun get(context: Context): CerberusVault =
            inst ?: synchronized(this) {
                inst ?: CerberusVault(context.applicationContext).also { inst = it }
            }
    }

    private val prefs: SharedPreferences = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile var strongBoxSupported: Boolean = false
        private set
    @Volatile var strongBoxActive: Boolean = false
        private set
    @Volatile var lastError: String = ""
        private set

    init {
        strongBoxSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            app.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        runCatching { getOrCreateKey() }.onFailure { lastError = it.message ?: it.javaClass.simpleName }
    }

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        if (strongBoxSupported && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val sbKey = runCatching {
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setIsStrongBoxBacked(true)
                    .build()
                kg.init(spec)
                kg.generateKey()
            }.getOrNull()
            if (sbKey != null) {
                strongBoxActive = true
                return sbKey
            }
        }

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    @Synchronized
    fun encryptBytes(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)
        return ByteArray(iv.size + ct.size).apply {
            System.arraycopy(iv, 0, this, 0, iv.size)
            System.arraycopy(ct, 0, this, iv.size, ct.size)
        }
    }

    @Synchronized
    fun decryptBytes(blob: ByteArray): ByteArray {
        if (blob.size <= IV_LEN) throw IllegalArgumentException("Vault ciphertext too short")
        val iv = blob.copyOfRange(0, IV_LEN)
        val ct = blob.copyOfRange(IV_LEN, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ct)
    }

    fun putSecret(key: String, value: String): Boolean {
        val clean = value.trim()
        if (clean.isEmpty()) {
            removeSecret(key)
            return true
        }
        return runCatching {
            val enc = encryptBytes(clean.toByteArray(Charsets.UTF_8))
            val encoded = PREFIX + Base64.encodeToString(enc, Base64.NO_WRAP)
            prefs.edit().putString(key, encoded).apply()
            lastError = ""
            true
        }.getOrElse {
            lastError = it.message ?: it.javaClass.simpleName
            false
        }
    }

    fun getSecret(key: String): String {
        val raw = prefs.getString(key, "") ?: return ""
        if (!raw.startsWith(PREFIX)) return ""
        return runCatching {
            val blob = Base64.decode(raw.removePrefix(PREFIX), Base64.NO_WRAP)
            String(decryptBytes(blob), Charsets.UTF_8)
        }.getOrElse {
            lastError = it.message ?: it.javaClass.simpleName
            ""
        }
    }

    fun removeSecret(key: String) {
        prefs.edit().remove(key).apply()
    }

    /** One-time transparent migration from legacy plaintext SharedPreferences into Keystore Vault. */
    fun migratePlaintext(legacyPrefs: SharedPreferences, legacyKey: String, vaultKey: String) {
        val oldVal = legacyPrefs.getString(legacyKey, "")?.trim().orEmpty()
        if (oldVal.isEmpty()) return
        if (getSecret(vaultKey).isEmpty()) {
            if (putSecret(vaultKey, oldVal)) {
                legacyPrefs.edit().remove(legacyKey).apply()
            }
        } else {
            legacyPrefs.edit().remove(legacyKey).apply()
        }
    }

    /** Round-trip hardware encryption self-test returning latency in ms (-1 on failure). */
    fun selfTestMs(): Long {
        val t0 = System.nanoTime()
        return runCatching {
            val probe = "cerberus_probe_${System.currentTimeMillis()}"
            val ct = encryptBytes(probe.toByteArray(Charsets.UTF_8))
            val pt = String(decryptBytes(ct), Charsets.UTF_8)
            if (pt == probe) ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L) else -1L
        }.getOrDefault(-1L)
    }

    fun statusJson(): JSONObject = JSONObject().apply {
        val ksReady = runCatching {
            KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }.containsAlias(KEY_ALIAS)
        }.getOrDefault(false)
        put("keyReady", ksReady)
        put("strongBoxSupported", strongBoxSupported)
        put("strongBoxActive", strongBoxActive)
        put("backend", if (strongBoxActive) "STRONGBOX" else if (ksReady) "TEE_AES256" else "UNINIT")
        put("storedKeys", prefs.all.size)
        put("lastError", lastError)
    }
}