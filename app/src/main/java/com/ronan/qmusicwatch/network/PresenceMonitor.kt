package com.ronan.qmusicwatch.network

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.graphics.createBitmap
import android.util.Base64
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.ronan.qmusicwatch.QMusicApplication
import com.ronan.qmusicwatch.data.*
import com.ronan.qmusicwatch.model.CachedUserProfile
import com.ronan.qmusicwatch.model.SessionTokens
import com.ronan.qmusicwatch.model.UserProfile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json

/** One loop per process, also when playback outlives the activity. No alarms or wake locks. */
internal class PresenceMonitor(
    private val app: QMusicApplication,
    private val store: PresenceStore = PresenceStore(app),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    val mode = store.state.map { it.mode }.distinctUntilChanged()
    val saveError = MutableStateFlow(false)
    private val foreground = MutableStateFlow(false)
    private val playing = MutableStateFlow(false)
    private val signals = MutableStateFlow(0L)
    private var sent: Pair<Long, UserProfile>? = null
    private var lastProfile: SharedProfile? = null

    fun foreground(value: Boolean) { foreground.value = value }
    fun playing(value: Boolean) { playing.value = value }
    fun accountChanged() { signals.update { it + 1 } }

    fun choose(mode: PresenceMode, accountId: String?) {
        scope.launch {
            try {
                saveError.value = false
                store.update {
                    val session = if (mode == PresenceMode.PROFILE) {
                        requireNotNull(app.vault.restore()?.takeIf { it.accountId == accountId })
                    } else null
                    it.choose(mode, session)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                saveError.value = true
            }
        }
    }

    init {
        scope.launch {
            var timer: Job? = null
            val activity = combine(foreground, playing) { visible, audio -> visible || audio }.distinctUntilChanged()
            // Let the single in-flight request finish before handling the newest state. Cancelling
            // an already accepted POST on a profile refresh would discard its acknowledgement.
            combine(store.state, activity, signals) { consent, active, tick -> Triple(consent, active, tick) }
                .retryWhen { _, _ -> delay(30_000); true }
                .conflate()
                .collect { (consent, active) ->
                    timer?.cancel()
                    if (consent.mode != PresenceMode.PROFILE || consent.pendingClear) {
                        sent = null
                        lastProfile = null
                    }
                    if (consent.key.isEmpty()) return@collect
                    try {
                        val session = if (consent.mode == PresenceMode.PROFILE) app.vault.restore() else null
                        val checked = consent.checkOwner(session)
                        if (consent != checked) {
                            store.update { if (it == consent) checked else it }
                            return@collect
                        }
                        if (consent.pendingClear) {
                            app.controlPlane.sendPresence(consent.request(null))
                            store.update { if (it == consent) it.copy(pendingClear = false) else it }
                            return@collect
                        }
                        if (!consent.shouldSend(active, false)) return@collect
                        beat(consent, session)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // Offline: never queue historical usage, keep a pending removal until acknowledged.
                    }
                    if (consent.pendingClear || consent.shouldSend(active, false)) {
                        timer = launch {
                            delay(if (consent.pendingClear) 45_000L else HEARTBEAT_INTERVAL)
                            signals.update { it + 1 }
                        }
                    }
                }
        }
    }

    private suspend fun beat(consent: PresenceConsent, session: SessionTokens?) {
        val profile = session?.let {
            val raw = app.settings.profileCache.first()
            runCatching { Json.decodeFromString<CachedUserProfile>(raw) }.getOrNull()
                ?.takeIf { it.accountId == session.accountId }?.profile
        }
        val snapshot = profile?.let { consent.revision to it }
        var thumbnailPending = false
        val changed = if (profile != null && snapshot != sent) {
            val name = profile.displayName.filterNot { it.isISOControl() || it in '\u202a'..'\u202e' }.trim().take(64)
                .trimEnd { it.isHighSurrogate() }.takeUnless { it == session.accountId }.orEmpty()
            val url = trustedQMusicImageUrl(profile.avatarUrl).ifBlank {
                if (session.provider == "qq") qmusicAvatarUrl(session.accountId) else ""
            }
            val rgba = if (url.isBlank()) "" else withTimeoutOrNull(4_000) {
                try { thumbnail(url) } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
            }
            thumbnailPending = url.isNotBlank() && rgba.isNullOrEmpty()
            SharedProfile(name, rgba.orEmpty()).takeIf {
                it != lastProfile && (name.isNotBlank() || it.rgba.isNotEmpty())
            }
        } else null
        currentCoroutineContext().ensureActive()
        if (session != null && consent.checkOwner(app.vault.restore()) != consent) return
        if (store.state.first() != consent || !consent.shouldSend(foreground.value, playing.value)) return
        app.controlPlane.sendPresence(consent.request(changed))
        if (changed != null) lastProfile = changed
        if (!thumbnailPending) sent = snapshot
    }

    // Send only fixed-size pixels, never the source URL, encoded file metadata or account number.
    private suspend fun thumbnail(url: String): String? {
        val request = ImageRequest.Builder(app).data(url).size(40).allowHardware(false).build()
        val drawable = (app.imageLoader.execute(request) as? SuccessResult)?.drawable?.mutate() ?: return null
        val bitmap = createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(0, 0, 40, 40)
            drawable.draw(Canvas(bitmap))
            val pixels = IntArray(1600)
            bitmap.getPixels(pixels, 0, 40, 0, 0, 40, 40)
            val rgba = ByteArray(6400)
            pixels.forEachIndexed { i, argb ->
                rgba[i * 4] = (argb ushr 16).toByte()
                rgba[i * 4 + 1] = (argb ushr 8).toByte()
                rgba[i * 4 + 2] = argb.toByte()
                rgba[i * 4 + 3] = (argb ushr 24).toByte()
            }
            return Base64.encodeToString(rgba, Base64.NO_WRAP)
        } finally {
            bitmap.recycle()
        }
    }
}
