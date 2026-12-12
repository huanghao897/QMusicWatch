package com.ronan.qmusicwatch.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ronan.qmusicwatch.model.SessionTokens
import com.ronan.qmusicwatch.network.PresenceMessage
import com.ronan.qmusicwatch.network.SharedProfile
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal enum class PresenceMode(val label: String) {
    UNSET("未选择"), OFF("关闭"), ANONYMOUS("匿名统计"), PROFILE("分享昵称和头像")
}

private fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

// This salted account check is local only and is never part of the network message.
private fun SessionTokens.ownerTag(key: String) = MessageDigest.getInstance("SHA-256")
    .digest("$key:$provider:$accountId".toByteArray()).hex()

@Serializable
internal data class PresenceConsent(
    val mode: PresenceMode = PresenceMode.UNSET,
    val key: String = "",
    val owner: String = "",
    val revision: Long = 0,
    val pendingClear: Boolean = false,
) {
    fun choose(next: PresenceMode, session: SessionTokens?): PresenceConsent {
        if (next == PresenceMode.UNSET || (next == PresenceMode.PROFILE && session == null)) return this
        val token = if (key.isEmpty() && next != PresenceMode.OFF)
            ByteArray(32).also { SecureRandom().nextBytes(it) }.hex() else key
        val tag = if (next == PresenceMode.PROFILE) requireNotNull(session).ownerTag(token) else ""
        if (mode == next && owner == tag) return this
        return PresenceConsent(next, token, tag, revision + 1, pendingClear ||
            (mode == PresenceMode.PROFILE && owner != tag) || (next == PresenceMode.OFF && key.isNotBlank()))
    }

    fun checkOwner(session: SessionTokens?) =
        if (mode == PresenceMode.PROFILE && session?.ownerTag(key) != owner)
            choose(PresenceMode.ANONYMOUS, null) else this

    fun shouldSend(foreground: Boolean, playing: Boolean) =
        (foreground || playing) && (mode == PresenceMode.ANONYMOUS || mode == PresenceMode.PROFILE)

    fun request(profile: SharedProfile?): PresenceMessage {
        val op = when {
            pendingClear && mode == PresenceMode.OFF -> "forget"
            pendingClear -> "clear"
            else -> "beat"
        }
        val share = mode == PresenceMode.PROFILE && !pendingClear
        return PresenceMessage(key, revision, op, share, profile.takeIf { share },
            com.ronan.qmusicwatch.BuildConfig.VERSION_NAME, com.ronan.qmusicwatch.BuildConfig.VERSION_CODE)
    }
}

private val Context.presenceStore by preferencesDataStore("usage_consent")
internal class PresenceStore(private val store: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.presenceStore)
    private val value = stringPreferencesKey("choice")
    private fun decode(raw: String?) = raw?.let { runCatching { Json.decodeFromString<PresenceConsent>(it) }.getOrNull() }
        ?: PresenceConsent()
    val state = store.data.map { decode(it[value]) }.distinctUntilChanged()
    suspend fun update(transform: (PresenceConsent) -> PresenceConsent) {
        store.edit { prefs ->
            val current = decode(prefs[value])
            val changed = transform(current)
            if (current != changed) prefs[value] = Json.encodeToString(changed)
        }
    }
}
