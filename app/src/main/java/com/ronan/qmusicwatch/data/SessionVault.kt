package com.ronan.qmusicwatch.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.ronan.qmusicwatch.model.SessionTokens
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class SessionReadException(cause: Exception) : IllegalStateException("无法读取已保存的登录", cause)

internal suspend fun restoreSavedSession(load: () -> SessionTokens?): SessionTokens? {
    for (backoff in listOf(150L, 500L)) {
        try {
            return load()
        } catch (_: SessionReadException) {
            delay(backoff)
        }
    }
    return load()
}

class SessionVault(context: Context) {
    private val preferences = context.getSharedPreferences("session", Context.MODE_PRIVATE)
    private val json = Json
    private val alias = "qmusic-watch-session"
    private val lock = Any()
    @Volatile private var cached: SessionTokens? = null
    @Volatile private var cacheValid = false

    fun save(tokens: SessionTokens) = synchronized(lock) {
        saveLocked(tokens)
    }

    /** Atomically rotates a cookie only if the session is still the expected one. */
    fun updateCookieIfCurrent(expectedCookie: String, refreshedCookie: String): Boolean = synchronized(lock) {
        if (expectedCookie.isBlank() || refreshedCookie.isBlank()) return@synchronized false
        val current = loadLocked() ?: return@synchronized false
        if (current.upstreamCookie != expectedCookie) return@synchronized false
        saveLocked(current.copy(upstreamCookie = refreshedCookie))
        true
    }

    private fun saveLocked(tokens: SessionTokens) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, existingKey() ?: createKey()) }
        val encrypted = cipher.doFinal(json.encodeToString(SessionTokens.serializer(), tokens).encodeToByteArray())
        check(
            preferences.edit().putString("value", Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)).commit(),
        ) { "会话保存失败" }
        cached = tokens
        cacheValid = true
    }

    /**
     * Memoized read: cookie() is consulted several times per request path, and
     * every miss previously ran a full AndroidKeyStore AES-GCM decrypt (Binder
     * IPC + GCM math) on the caller's thread.
     */
    fun load(): SessionTokens? = try {
        restore()
    } catch (_: SessionReadException) {
        null
    }

    internal fun restore(): SessionTokens? = synchronized(lock) {
        loadLocked()
    }

    private fun loadLocked(): SessionTokens? {
        if (cacheValid) return cached
        if (!preferences.contains("value")) return null
        val tokens = try {
            val packed = Base64.decode(preferences.getString("value", null), Base64.NO_WRAP)
            // A failed read must not generate a key or replace the saved ciphertext.
            val key = checkNotNull(existingKey()) { "会话密钥暂不可用" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, packed.copyOfRange(0, 12))) }
            json.decodeFromString(SessionTokens.serializer(), cipher.doFinal(packed.copyOfRange(12, packed.size)).decodeToString())
        } catch (error: Exception) {
            throw SessionReadException(error)
        }
        cached = tokens
        cacheValid = true
        return tokens
    }

    fun clear() = synchronized(lock) {
        check(preferences.edit().clear().commit()) { "会话清除失败" }
        cached = null
        cacheValid = true
    }
    private fun existingKey(): SecretKey? = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        .getKey(alias, null) as? SecretKey

    private fun createKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        generateKey()
    }
}
