package com.ronan.qmusicwatch

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ronan.qmusicwatch.data.RecentEntity
import com.ronan.qmusicwatch.data.mergeRecent
import com.ronan.qmusicwatch.data.AppLog
import com.ronan.qmusicwatch.data.SettingsSnapshot
import com.ronan.qmusicwatch.data.redactDiagnosticMessage
import com.ronan.qmusicwatch.data.restoreSavedSession
import com.ronan.qmusicwatch.download.cachedArtworkFile
import com.ronan.qmusicwatch.download.cachedLyricsFile
import com.ronan.qmusicwatch.lyrics.LrcParser
import com.ronan.qmusicwatch.lyrics.LyricLine
import com.ronan.qmusicwatch.model.*
import com.ronan.qmusicwatch.network.normalizeLibraryData
import com.ronan.qmusicwatch.network.*
import com.ronan.qmusicwatch.playback.PlaybackErrorEvent
import com.ronan.qmusicwatch.playback.classifyPlaybackFailure
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

private const val PLAYBACK_RECOVERY_NOTICE_TIMEOUT_MS = 65_000L

data class AppUiState(
    val loading: Boolean = false, val sessionLoaded: Boolean = false, val message: String? = null, val home: HomeData? = null,
    val homeError: String? = null,
    val library: LibraryData? = null, val recent: List<Track> = emptyList(), val recentLoaded: Boolean = false,
    val libraryLoading: Set<LibrarySection> = emptySet(), val libraryErrors: Map<LibrarySection, String> = emptyMap(),
    val searchTracks: List<Track> = emptyList(),
    val searchCollections: List<MusicCollection> = emptyList(), val searchType: String = "track",
    val searchQuery: String = "", val searchCursor: String? = null, val searchLoading: Boolean = false,
    val searchError: String? = null,
    val qrStatus: String = "", val qrImageBase64: String = "", val qrMimeType: String = "", val qrExpiresAt: Long = 0,
    val currentTrack: Track? = null, val activeStreamQuality: String = QUALITY_UNVERIFIED,
    val lyrics: List<LyricLine> = emptyList(), val pendingSpeakerTrack: Track? = null, val playbackLoading: Boolean = false,
    val detail: CollectionDetail? = null, val detailDirectoryId: String? = null, val detailTitle: String = "",
    val detailLoading: Boolean = false, val detailError: String? = null, val playEvent: Long = 0,
    val diagnostic: String? = null, val profile: UserProfile? = null, val profileLoaded: Boolean = false,
    val profileError: String? = null, val offlineSnapshot: Boolean = false,
    val releaseInfo: ReleaseInfo? = null, val updateChecking: Boolean = false,
    val controlConfig: RemoteFeatureConfig = RemoteFeatureConfig(),
    val announcements: List<ControlAnnouncement> = emptyList(),
    val controlFetchedAt: Long = 0, val controlRefreshing: Boolean = false, val controlError: String? = null,
    val updateState: UpdateUiState = UpdateUiState.Idle,
    val diagnosticUploadState: DiagnosticUploadState = DiagnosticUploadState.Idle,
    val queueImportTitle: String = "", val queueImportTracks: List<Track> = emptyList(), val queueImportLoading: Boolean = false,
)

data class AppChromeUiState(
    val message: String? = null,
    val playEvent: Long = 0,
    val currentTrack: Track? = null,
    val lyrics: List<com.ronan.qmusicwatch.lyrics.LyricLine> = emptyList(),
    val pendingSpeakerTrack: Track? = null,
    val announcements: List<ControlAnnouncement> = emptyList(),
    val updateState: UpdateUiState = UpdateUiState.Idle,
)

internal fun insertNext(queue: List<Track>, currentId: String?, track: Track): List<Track> {
    val items = queue.filterNot { it.id == track.id }.toMutableList()
    val current = items.indexOfFirst { it.id == currentId }
    items.add((current + 1).coerceIn(0, items.size), track)
    return items
}

internal fun <T> movedQueue(queue: List<T>, from: Int, to: Int): List<T> {
    if (from !in queue.indices || to !in queue.indices || from == to) return queue
    return queue.toMutableList().apply { add(to, removeAt(from)) }
}

internal fun profileCacheNeedsRefresh(cache: CachedUserProfile?, accountId: String?, now: Long): Boolean {
    val profile = cache?.profile?.let(::normalizeUserProfile)
    val expiry = normalizeEpochSeconds(profile?.vipExpireAt)
    val expiredMembership = profile?.isVip != false && expiry?.let { it <= now / 1_000L } == true
    return cache == null || cache.accountId != accountId || expiredMembership
}

internal fun upsertAccountSnapshot(cache: CachedAccountSnapshots, value: CachedAccountSnapshot): CachedAccountSnapshots =
    CachedAccountSnapshots((listOf(value) + cache.items.filterNot { it.accountId == value.accountId }).take(4))

internal fun mergeSelectedQueue(queue: List<Track>, source: List<Track>, selectedIds: Set<String>): List<Track> =
    (queue + source.filter { it.id in selectedIds }).distinctBy(Track::id)

internal fun qualityFallbackMessage(preferred: String, resolved: String): String? = when (reportedQualityId(resolved)) {
    QUALITY_UNVERIFIED -> "正在播放，音质未确认"
    QUALITY_LEGACY_UNKNOWN -> "正在播放旧缓存，音质未知"
    normalizeQualityId(preferred) -> null
    else -> "${qualityLabel(preferred)}不可用，已自动使用${qualityLabel(resolved)}"
}

internal fun nextQueueIndex(size: Int, current: Int, delta: Int, mode: String, ended: Boolean): Int = when {
    size <= 0 -> -1
    ended && mode == "repeat_one" -> current.coerceIn(0, size - 1)
    current + delta in 0 until size -> current + delta
    mode == "loop_all" || mode == "shuffle" -> if (delta > 0) 0 else size - 1
    else -> -1
}

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val graph = application as QMusicApplication
    private val _state = MutableStateFlow(AppUiState())
    val state = _state.asStateFlow()
    internal val presence get() = graph.presence
    internal val presenceSession = state.map { it.sessionLoaded to accountId }.distinctUntilChanged()
    val chromeState = state.map {
        AppChromeUiState(
            message = it.message,
            playEvent = it.playEvent,
            currentTrack = it.currentTrack,
            lyrics = it.lyrics,
            pendingSpeakerTrack = it.pendingSpeakerTrack,
            announcements = it.announcements,
            updateState = it.updateState,
        )
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, AppChromeUiState())
    val downloads = graph.downloads.downloads.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    /** One root subscription prevents a cascade of DataStore-driven recompositions. */
    val settings = graph.settings.snapshot.stateIn(viewModelScope, SharingStarted.Eagerly, SettingsSnapshot())
    // Compatibility accessors used by business logic must stay current even
    // when the UI only collects the combined settings snapshot.
    val quality = settings.map { it.quality }.stateIn(viewModelScope, SharingStarted.Eagerly, QUALITY_STANDARD)
    /** Account-level options for the compact watch quality picker. */
    val qualityEntitlements = state.map { profileQualityOptions(it.profile) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, profileQualityOptions(null))
    // This setting is consulted from playback jobs, not only from a visible
    // settings screen. Keep it hot so a switch change is observed even when
    // there is no direct collector for this compatibility flow.
    val headphoneWarning = settings.map { it.headphoneWarning }.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val autoOpenPlayer = settings.map { it.autoOpenPlayer }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val playMode = settings.map { it.playMode }.stateIn(viewModelScope, SharingStarted.Eagerly, "sequential")
    val lyricSize = settings.map { it.lyricSize }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "normal")
    val lyricTranslation = settings.map { it.lyricTranslation }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val lyricOriginal = settings.map { it.lyricOriginal }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val lyricOffset = settings.map { it.lyricOffset }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)
    val lyricAnimation = settings.map { it.lyricAnimation }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "soft")
    val lyricAlignment = settings.map { it.lyricAlignment }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "left")
    val pureBlack = settings.map { it.pureBlack }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val lowPowerPlayer = settings.map { it.lowPowerPlayer }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val rotaryVolumeEnabled = settings.map { it.rotaryVolumeEnabled }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)
    val wifiOnlyDownload = settings.map { it.wifiOnlyDownload }.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val lastSleepMinutes = settings.map { it.lastSleepMinutes }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val dailyCount = settings.map { it.dailyCount }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 5)
    val searchHistory = settings.map { it.searchHistory }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val seenAnnouncements = settings.map { it.seenAnnouncements }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())
    val uiSize = settings.map { it.uiSize }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "compact")
    val artworkAccent = settings.map { it.artworkAccent }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")
    /** Shared real device volume for touch controls and the crown overlay. */
    val deviceVolume = graph.playback.deviceVolume
    private val _queue = MutableStateFlow<List<Track>>(emptyList())
    val queue = _queue.asStateFlow()
    private var shuffleRounds: ShuffleRounds? = null
    private fun activeOrder() = QueueOrder(_queue.value, shuffleRounds)
    private fun applyOrder(order: QueueOrder, trackId: String?) {
        shuffleRounds = order.shuffle
        _queue.value = order.tracks
        _queueIndex.value = order.tracks.indexOfFirst { it.id == trackId }
    }
    private val _queueIndex = MutableStateFlow(-1)
    val queueIndex = _queueIndex.asStateFlow()
    private val _queueReversed = MutableStateFlow(false)
    val queueReversed = _queueReversed.asStateFlow()
    val sleepRemaining = graph.playback.sleepRemaining
    private var pendingQueue: List<Track>? = null
    private var restoredPosition = 0L
    private var restoredTrackId: String? = null
    private var lastStreamUrl = ""
    private var lastStreamExpiresAt = 0L
    private var lastStreamQuality = QUALITY_STANDARD
    private var awaitingServiceRecoveryMediaId: String? = null
    private var recoveryNoticeJob: Job? = null
    private var playJob: Job? = null
    private var qualitySwitchJob: Job? = null
    private var searchJob: Job? = null
    private var detailJob: Job? = null
    private var libraryJob: Job? = null
    private val librarySectionJobs = mutableMapOf<LibrarySection, Job>()
    private var recentJob: Job? = null
    private var renewalJob: Job? = null
    private val pendingLikes = mutableSetOf<String>()
    private val likesConfirmedDuringRead = linkedMapOf<String, Pair<Track, Boolean>>()
    private val likedIds = state.map { value -> value.library?.liked }
        .distinctUntilChanged().map { songs -> songs.orEmpty().mapTo(hashSetOf(), Track::id) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    internal fun trackLiked(id: String): Flow<Boolean> = likedIds.map { id in it }.distinctUntilChanged()
    internal fun isTrackLiked(id: String): Boolean = id in likedIds.value
    private var detailRequest: Triple<String, MusicCollection, Boolean>? = null
    private var queueImportJob: Job? = null
    private var updateJob: Job? = null
    private var qrLoginJob: Job? = null
    private var sessionRestoreJob: Job? = null
    private val json = Json { ignoreUnknownKeys = true }
    private val sessionReady = CompletableDeferred<Unit>()
    private val profileCacheReady = CompletableDeferred<Unit>()
    private val snapshotMutex = Mutex()
    private val playbackSnapshotMutex = Mutex()
    // A policy change must not overtake a cache request after it has read the
    // old preference but before WorkManager has received the request.
    private val downloadPolicyMutex = Mutex()
    // Android Keystore access can involve Binder work and AES-GCM decryption.  Do
    // not perform it while the ViewModel is being constructed on the UI thread;
    // the first frame should be able to render before the session is restored.
    @Volatile private var currentSession: SessionTokens? = null
    @Volatile private var sessionGeneration = 0L
    val signedIn get() = currentSession != null
    val accountId get() = currentSession?.accountId
    val loginProvider get() = currentSession?.provider ?: "qq"

    init {
        graph.playback.onError = ::handlePlaybackError
        graph.playback.onMediaItemChanged = ::handleMediaItemChanged
        val restoreGeneration = sessionGeneration
        sessionRestoreJob = viewModelScope.launch(Dispatchers.IO) {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val restore = runCatching { restoreSavedSession(graph.vault::restore) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    AppLog.write("AUTH", "session_restore_error=${error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName}")
                }
            val restored = restore.getOrNull()
            withContext(Dispatchers.Main.immediate) {
                // A fast logout can happen before Keystore restoration returns.
                // Never let that old read resurrect a signed-in session.
                if (sessionReady.isCompleted || sessionGeneration != restoreGeneration) return@withContext
                currentSession = restored
                sessionReady.complete(Unit)
                // signedIn/accountId are deliberately lightweight properties rather
                // than another public Flow.  Emit one state change so the existing
                // screens redraw when the background restore finishes.
                _state.update { it.copy(
                    sessionLoaded = true,
                    message = if (restore.isFailure) "暂时无法读取已保存的登录，请重新打开应用再试" else it.message,
                ) }
                AppLog.write(
                    "PERF",
                    "session_load_ms=${android.os.SystemClock.elapsedRealtime() - startedAt} signed_in=${restored != null}",
                )
            }
        }
        viewModelScope.launch {
            sessionReady.await()
            val owner = accountId ?: return@launch
            runCatching {
                downloadPolicyMutex.withLock {
                    graph.downloads.updateQueuedNetworkPolicy(owner, graph.settings.wifiOnlyDownload.first())
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                AppLog.write("DOWNLOAD", "network_policy_restore ${error.javaClass.simpleName}")
            }
        }
        viewModelScope.launch {
            sessionReady.await()
            val generation = sessionGeneration
            val owner = accountId
            val rawSnapshot = graph.settings.playbackSnapshot.first()
            val snapshot = withContext(Dispatchers.Default) {
                runCatching { json.decodeFromString<PlaybackSnapshot>(rawSnapshot) }.getOrNull()
            }
            snapshot?.takeIf { it.belongsToAccount(owner) && generation == sessionGeneration }?.let { snapshot ->
                val mode = graph.settings.playMode.first()
                if (generation != sessionGeneration || _state.value.currentTrack != null) return@let
                val saved = QueueOrder(snapshot.queue.distinctBy(Track::id), snapshot.shuffle)
                applyOrder(saved.inMode(mode, snapshot.track?.id), snapshot.track?.id)
                _queueReversed.value = snapshot.queueReversed
                restoredPosition = snapshot.positionMs
                restoredTrackId = snapshot.track?.id
                lastStreamUrl = snapshot.streamUrl
                lastStreamExpiresAt = snapshot.streamExpiresAt
                lastStreamQuality = reportedQualityId(snapshot.quality)
                snapshot.track?.let { track ->
                    _state.update { it.copy(currentTrack = track, activeStreamQuality = lastStreamQuality) }
                    _queueIndex.value = _queue.value.indexOfFirst { item -> item.id == track.id }
                }
            }
        }
        viewModelScope.launch {
            sessionReady.await()
            val generation = sessionGeneration
            var refresh = false
            try {
                if (signedIn) {
                    val rawProfile = graph.settings.profileCache.first()
                    val cached = withContext(Dispatchers.Default) {
                        runCatching { json.decodeFromString<CachedUserProfile>(rawProfile) }
                            .getOrNull()?.let(::normalizeCachedUserProfile)
                    }
                    cached?.takeIf { it.accountId == accountId && generation == sessionGeneration }?.let { _state.update { state -> state.copy(profile = it.profile, profileLoaded = true, profileError = null) } }
                    refresh = profileCacheNeedsRefresh(cached, accountId, System.currentTimeMillis())
                }
            } finally { profileCacheReady.complete(Unit) }
            if (refresh && generation == sessionGeneration) {
                // Membership refresh is important, but it need not contend with
                // the first home frame on a low-power watch.
                delay(520)
                if (generation == sessionGeneration) loadProfile(force = true)
            }
        }
        viewModelScope.launch { while (isActive) { delay(10_000); if (_state.value.currentTrack != null) persistSnapshot() } }
        viewModelScope.launch {
            // Control-plane data is useful, but it should not compete with the
            // first home composition or the initial media-controller handshake.
            delay(700)
            restoreControlPlaneAndRefresh()
        }
        viewModelScope.launch {
            delay(1_000)
            restorePendingUpdate()
            checkForUpdateNow(showStatus = false)
        }
        viewModelScope.launch {
            while (isActive) {
                delay(60_000)
                val current = _state.value
                val cache = CachedControlPlane(current.controlConfig, current.announcements, current.controlFetchedAt)
                if (!current.controlRefreshing && !controlCacheIsFresh(cache, System.currentTimeMillis())) {
                    refreshControlPlane(showStatus = false)
                }
            }
        }
        // Home renders its cached snapshot first and refreshes after the first
        // frame. Library/recent are loaded on demand when the user opens "我的"
        // (and after an explicit login), avoiding duplicate cold-start requests.
        loadHome(deferNetwork = true)
    }

    fun consumeMessage(expectedMessage: String? = null) = _state.update {
        if (expectedMessage == null || it.message == expectedMessage) it.copy(message = null) else it
    }
    private fun fail(error: Throwable) {
        if (error is CancellationException) throw error
        AppLog.write("ERROR", generateSequence(error) { it.cause }.joinToString(" <- ") { "${it.javaClass.simpleName}:${it.message.orEmpty()}" })
        _state.update { it.copy(loading = false, searchLoading = false, message = error.message ?: "操作失败") }
    }

    private fun failPlayback(error: Throwable) {
        val failure = classifyPlaybackFailure(error)
        AppLog.write("PLAYBACK", "type=${failure.type} ${error.javaClass.simpleName}:${error.message.orEmpty()}")
        _state.update { it.copy(loading = false, playbackLoading = false, message = failure.message) }
    }

    private fun handlePlaybackError(event: PlaybackErrorEvent) {
        val track = _state.value.currentTrack
        val failure = classifyPlaybackFailure(event.error)
        val currentMatches = track != null && track.id == event.mediaId
        val serviceWillRecover = currentMatches && !event.isLocalFile && failure.retryable
        clearServiceRecovery()
        awaitingServiceRecoveryMediaId = event.mediaId.takeIf { serviceWillRecover }
        val message = if (serviceWillRecover) {
            "播放连接中断，正在自动恢复"
        } else {
            failure.message
        }
        _state.update { it.copy(playbackLoading = false, message = message) }
        if (serviceWillRecover) {
            recoveryNoticeJob = viewModelScope.launch {
                delay(PLAYBACK_RECOVERY_NOTICE_TIMEOUT_MS)
                if (awaitingServiceRecoveryMediaId != event.mediaId ||
                    _state.value.currentTrack?.id != event.mediaId
                ) return@launch
                awaitingServiceRecoveryMediaId = null
                recoveryNoticeJob = null
                if (graph.playback.isPlaying()) return@launch
                _state.update {
                    if (it.message?.contains("自动恢复") == true) {
                        it.copy(message = "自动恢复未成功，请检查网络后重试")
                    } else {
                        it
                    }
                }
            }
        }
    }

    private fun clearServiceRecovery() {
        recoveryNoticeJob?.cancel()
        recoveryNoticeJob = null
        awaitingServiceRecoveryMediaId = null
    }

    private fun handleMediaItemChanged(mediaId: String, uri: String) {
        if (mediaId.isBlank() || uri.isBlank()) return
        if (_state.value.currentTrack?.id == mediaId) {
            val recovered = awaitingServiceRecoveryMediaId == mediaId
            if (!recovered && uri == lastStreamUrl) return
            viewModelScope.launch {
                val snapshot = withTimeoutOrNull(2_000L) {
                    graph.settings.playbackSnapshot.mapNotNull { value ->
                        runCatching {
                            json.decodeFromString<PlaybackSnapshot>(value)
                        }.getOrNull()?.takeIf {
                            it.belongsToAccount(accountId) &&
                                it.track?.id == mediaId &&
                                it.streamUrl == uri &&
                                (uri.startsWith("file:") || it.streamExpiresAt > 0L)
                        }
                    }.first()
                } ?: runCatching {
                    json.decodeFromString<PlaybackSnapshot>(graph.settings.playbackSnapshot.first())
                }.getOrNull()?.takeIf { it.belongsToAccount(accountId) && it.track?.id == mediaId }
                if (graph.playback.currentMediaId() != mediaId || graph.playback.currentUri() != uri) return@launch
                val previousUri = lastStreamUrl
                val matchingSnapshot = snapshot?.takeIf { it.streamUrl == uri }
                lastStreamUrl = uri
                lastStreamExpiresAt = when {
                    uri.startsWith("file:") -> Long.MAX_VALUE
                    matchingSnapshot != null -> matchingSnapshot.streamExpiresAt
                    previousUri == uri -> lastStreamExpiresAt
                    else -> 0L
                }
                lastStreamQuality = reportedQualityId(matchingSnapshot?.quality ?: lastStreamQuality)
                if (recovered) clearServiceRecovery()
                _state.update {
                    it.copy(
                        activeStreamQuality = lastStreamQuality,
                        message = if (recovered) "播放已自动恢复" else it.message,
                    )
                }
            }
            return
        }
        qualitySwitchJob?.cancel(); qualitySwitchJob = null
        viewModelScope.launch {
            val snapshot = runCatching { json.decodeFromString<PlaybackSnapshot>(graph.settings.playbackSnapshot.first()) }.getOrNull()
            val snapshotQueue = snapshot?.takeIf { it.belongsToAccount(accountId) }?.queue.orEmpty().distinctBy(Track::id)
            val track = _queue.value.firstOrNull { it.id == mediaId }
                ?: snapshot?.track?.takeIf { it.id == mediaId }
                ?: snapshotQueue.firstOrNull { it.id == mediaId }
                ?: return@launch
            if (graph.playback.currentMediaId() != mediaId || graph.playback.currentUri() != uri) return@launch
            if (snapshotQueue.isNotEmpty()) applyOrder(QueueOrder(snapshotQueue, snapshot?.shuffle), mediaId)
            _queueIndex.value = _queue.value.indexOfFirst { it.id == mediaId }
            val matchingSnapshot = snapshot?.takeIf { it.track?.id == mediaId && it.streamUrl == uri }
            lastStreamUrl = uri
            lastStreamExpiresAt = matchingSnapshot?.streamExpiresAt
                ?: if (uri.startsWith("file:")) Long.MAX_VALUE else 0L
            lastStreamQuality = reportedQualityId(matchingSnapshot?.quality ?: QUALITY_UNVERIFIED)
            _state.update { it.copy(currentTrack = track, activeStreamQuality = lastStreamQuality, lyrics = emptyList(), message = null) }
            val localPath = android.net.Uri.parse(uri).takeIf { it.scheme == "file" }?.path
            val lines = runCatching { loadLyrics(track, localPath) }
                .onFailure { AppLog.write("LYRICS", "media key ${it.javaClass.simpleName}:${it.message.orEmpty()}") }
                .getOrDefault(emptyList())
            if (graph.playback.currentMediaId() == mediaId && graph.playback.currentUri() == uri) {
                _state.update { it.copy(lyrics = lines) }
            }
        }
    }

    fun loadHome(deferNetwork: Boolean = false) = viewModelScope.launch {
        sessionReady.await()
        val generation = sessionGeneration
        val owner = accountId ?: "guest"
        restoreAccountSnapshot()
        if (generation != sessionGeneration) return@launch
        if (deferNetwork) {
            // Let Compose commit the cached/empty first frame before opening a
            // network connection on a low-power wearable.
            yield()
            delay(160)
        }
        if (generation != sessionGeneration) return@launch
        renewInBackground()
        _state.update { it.copy(loading = it.home == null, homeError = null) }
        runCatching { graph.api.home() }.onSuccess { home ->
            if (generation != sessionGeneration) return@onSuccess
            _state.update { s -> s.copy(loading = false, home = home, homeError = null) }
            cacheAccountSnapshot(home = home, generation = generation, owner = owner)
        }.onFailure { error ->
            if (error is CancellationException) throw error
            if (generation == sessionGeneration) _state.update { s -> s.copy(
                loading = false, homeError = "推荐加载失败", offlineSnapshot = s.home != null,
            ) }
            AppLog.write("HOME", "refresh failed ${error.javaClass.simpleName}")
        }
    }

    private fun renewInBackground() {
        if (!signedIn || renewalJob?.isActive == true) return
        renewalJob = viewModelScope.launch { graph.api.renewCredentialIfNeeded(loginProvider) }
    }

    private fun cancelAccountReads() {
        libraryJob?.cancel(); libraryJob = null
        librarySectionJobs.values.forEach { it.cancel() }
        librarySectionJobs.clear()
        recentJob?.cancel(); recentJob = null
        renewalJob?.cancel(); renewalJob = null
        pendingLikes.clear()
        likesConfirmedDuringRead.clear()
    }
    fun startQrLogin(provider: String = "qqmusic") {
        qrLoginJob?.cancel()
        if (provider !in setOf("qq", "wechat", "qqmusic")) {
            _state.update { it.copy(qrStatus = "不支持的登录方式", qrImageBase64 = "", qrMimeType = "", qrExpiresAt = 0) }
            return
        }
        if (!featureEnabled("qrLogin")) {
            _state.update { it.copy(qrStatus = featureMessage("qrLogin").ifBlank { "扫码登录暂时维护" }, qrImageBase64 = "", qrMimeType = "", qrExpiresAt = 0) }
            return
        }
        qrLoginJob = viewModelScope.launch {
            var serverSessionId: String? = null
            val scanHint = when (provider) {
                "qqmusic" -> "使用 QQ音乐扫一扫"
                "wechat" -> "使用微信扫描"
                else -> "使用 QQ 扫描"
            }
            _state.update { it.copy(qrStatus = "正在生成二维码…", qrImageBase64 = "", qrMimeType = "", qrExpiresAt = 0) }
            try {
                val session = graph.controlPlane.createQrLogin(provider)
                serverSessionId = session.id
                _state.update { it.copy(
                    qrStatus = scanHint,
                    qrImageBase64 = session.imageBase64,
                    qrMimeType = session.mimeType,
                    qrExpiresAt = session.expiresAt,
                ) }
                var pollFailures = 0
                while (isActive) {
                    delay(session.pollAfterMs.coerceIn(1_000, 30_000))
                    if (System.currentTimeMillis() >= session.expiresAt) {
                        _state.update { it.copy(qrStatus = "二维码已过期，点刷新重试") }
                        return@launch
                    }
                    val result = try {
                        graph.controlPlane.pollQrLogin(session.id, provider)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        val retryDelay = qrPollRetryDelayMs(error, ++pollFailures, session.expiresAt, System.currentTimeMillis())
                            ?: throw error
                        AppLog.write("LOGIN", "server_qr_retry provider=$provider type=${error.javaClass.simpleName} attempt=$pollFailures")
                        _state.update { it.copy(qrStatus = "网络波动，正在重试…") }
                        delay(retryDelay)
                        continue
                    }
                    pollFailures = 0
                    AppLog.write("LOGIN", "server_qr provider=$provider status=${result.status}")
                    when (result.status) {
                        "waiting" -> _state.update { it.copy(qrStatus = scanHint) }
                        "scanned" -> _state.update { it.copy(qrStatus = "已扫码，请在手机确认") }
                        "complete" -> {
                            _state.update { it.copy(qrStatus = "已确认，正在完成登录…") }
                            completeServerLogin(provider, result.cookie)
                            return@launch
                        }
                        "expired" -> {
                            _state.update { it.copy(qrStatus = "二维码已过期，点刷新重试") }
                            return@launch
                        }
                        "rejected" -> {
                            _state.update { it.copy(qrStatus = "已取消登录，点刷新重试") }
                            return@launch
                        }
                        else -> {
                            _state.update { it.copy(qrStatus = result.message.ifBlank { "登录服务暂时不可用，点刷新重试" }) }
                            return@launch
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                AppLog.write("LOGIN", "server_qr ${error.javaClass.simpleName}:${error.message.orEmpty()}")
                _state.update { it.copy(qrStatus = "二维码加载失败，点刷新重试", qrImageBase64 = "", qrMimeType = "", qrExpiresAt = 0) }
            } finally {
                // Closing or refreshing a page cancels only its own QR listener.
                // A short call deadline keeps cleanup from holding a dead screen.
                serverSessionId?.let { id ->
                    withContext(NonCancellable) {
                        runCatching { graph.controlPlane.cancelQrLogin(id) }
                            .onFailure { AppLog.write("LOGIN", "server_qr_cleanup ${it.javaClass.simpleName}") }
                    }
                }
            }
        }
    }

    fun cancelQrLogin() {
        qrLoginJob?.cancel()
        qrLoginJob = null
        _state.update { it.copy(qrStatus = "", qrImageBase64 = "", qrMimeType = "", qrExpiresAt = 0) }
    }

    private suspend fun completeServerLogin(provider: String, cookie: String) {
        val generation = sessionGeneration
        try {
            val account = com.ronan.qmusicwatch.login.MusicCookie.accountId(cookie)
                ?: error("登录响应缺少账号标识")
            val session = SessionTokens(
                accountId = account,
                provider = com.ronan.qmusicwatch.login.MusicCookie.provider(cookie, provider),
                upstreamCookie = cookie,
            )
            runCatching { graph.downloads.pauseAll() }.onFailure {
                if (it is CancellationException) throw it
                AppLog.write("DOWNLOAD", "account switch ${it.javaClass.simpleName}:${it.message.orEmpty()}")
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (generation != sessionGeneration) return
            playJob?.cancel(); playJob = null
            qualitySwitchJob?.cancel(); qualitySwitchJob = null
            clearServiceRecovery()
            graph.playback.stopAndClear()
            pendingQueue = null
            shuffleRounds = null
            _queue.value = emptyList(); _queueIndex.value = -1; _queueReversed.value = false
            restoredPosition = 0; restoredTrackId = null; lastStreamUrl = ""; lastStreamExpiresAt = 0
            graph.vault.save(session)
            currentSession = session
            graph.presence.accountChanged()
            sessionGeneration++
            sessionRestoreJob?.cancel(); sessionRestoreJob = null
            if (!sessionReady.isCompleted) sessionReady.complete(Unit)
            searchJob?.cancel(); searchJob = null
            cancelAccountReads()
            detailJob?.cancel(); detailJob = null; detailRequest = null; queueImportJob?.cancel(); queueImportJob = null
            _state.update { s -> s.copy(
                sessionLoaded = true, currentTrack = null, lyrics = emptyList(), playbackLoading = false,
                home = null, homeError = null, library = null, libraryLoading = emptySet(), libraryErrors = emptyMap(),
                recent = emptyList(), recentLoaded = false, profile = null, profileLoaded = false, profileError = null,
                detail = null, detailDirectoryId = null, detailTitle = "", detailLoading = false, detailError = null, offlineSnapshot = false,
                pendingSpeakerTrack = null,
                queueImportTitle = "", queueImportTracks = emptyList(), queueImportLoading = false,
                searchTracks = emptyList(), searchCollections = emptyList(), searchCursor = null,
                searchLoading = false, searchError = null,
                qrStatus = "登录成功", qrImageBase64 = "", qrMimeType = "", qrExpiresAt = 0, message = "登录成功",
            ) }
            loadHome(); loadProfile(force = true); loadLibrary(); loadRecent()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            _state.update { s -> s.copy(qrStatus = "登录失败，请返回刷新二维码") }
            fail(error)
        }
    }
    fun logout() {
        sessionRestoreJob?.cancel()
        sessionRestoreJob = null
        // Unblock startup coroutines if the user logs out while the initial
        // Keystore read is still in flight.
        if (!sessionReady.isCompleted) sessionReady.complete(Unit)
        viewModelScope.launch { runCatching { graph.downloads.pauseAll() }.onFailure { AppLog.write("DOWNLOAD", "logout ${it.javaClass.simpleName}:${it.message.orEmpty()}") } }
        playJob?.cancel(); playJob = null
        qualitySwitchJob?.cancel(); qualitySwitchJob = null
        clearServiceRecovery()
        searchJob?.cancel(); searchJob = null; sessionGeneration++
        qrLoginJob?.cancel(); qrLoginJob = null
        detailJob?.cancel(); detailJob = null; detailRequest = null; queueImportJob?.cancel(); queueImportJob = null
        cancelAccountReads()
        graph.playback.stopAndClear(); graph.vault.clear(); currentSession = null
        graph.presence.accountChanged()
        pendingQueue = null
        shuffleRounds = null
        _queue.value = emptyList(); _queueIndex.value = -1; _queueReversed.value = false
        restoredPosition = 0; restoredTrackId = null; lastStreamUrl = ""; lastStreamExpiresAt = 0
        val logoutGeneration = sessionGeneration
        viewModelScope.launch {
            if (logoutGeneration != sessionGeneration) return@launch
            graph.settings.setPlaybackSnapshot("")
            if (logoutGeneration == sessionGeneration) graph.settings.setProfileCache("")
        }
        _state.update { it.copy(
            home = null, homeError = null, library = null, libraryLoading = emptySet(), libraryErrors = emptyMap(),
            recent = emptyList(), recentLoaded = false, profile = null, profileLoaded = false, profileError = null,
            searchTracks = emptyList(), searchCollections = emptyList(), searchCursor = null, searchLoading = false, searchError = null,
            currentTrack = null, lyrics = emptyList(), playbackLoading = false, pendingSpeakerTrack = null,
            sessionLoaded = true, detail = null, detailDirectoryId = null, detailTitle = "", detailLoading = false, detailError = null,
            queueImportTitle = "", queueImportTracks = emptyList(), queueImportLoading = false,
            qrStatus = "", qrImageBase64 = "", qrMimeType = "", qrExpiresAt = 0,
            offlineSnapshot = false, message = "已退出，离线文件已保留并锁定",
        ) }
        loadHome()
    }
    fun loadLibrary(): Job {
        libraryJob?.takeIf { it.isActive }?.let { return it }
        return viewModelScope.launch { LibrarySection.entries.map { loadLibrary(it) }.joinAll() }
            .also { libraryJob = it }
    }

    fun loadLibrary(section: LibrarySection): Job {
        librarySectionJobs[section]?.takeIf { it.isActive }?.let { return it }
        return viewModelScope.launch {
            sessionReady.await()
            val owner = accountId ?: return@launch fail(IllegalStateException("请先登录"))
            val generation = sessionGeneration
            _state.update { it.copy(libraryLoading = it.libraryLoading + section, libraryErrors = it.libraryErrors - section) }
            if (_state.value.library == null) restoreAccountSnapshot()
            if (generation != sessionGeneration) return@launch
            renewInBackground()
            if (refreshLibrarySection(section, generation)) cacheLibrary(generation, owner)
        }.also { librarySectionJobs[section] = it }
    }

    private suspend fun refreshLibrarySection(section: LibrarySection, generation: Long): Boolean {
        try {
            val loaded = when (section) {
                LibrarySection.Liked -> {
                    var tracks = graph.api.likedTracks()
                    if (generation != sessionGeneration) return false
                    // A previously started list read cannot undo an already confirmed change.
                    for ((track, liked) in likesConfirmedDuringRead.values) tracks = tracks.withLike(track, liked)
                    LibraryData(tracks, emptyList(), setOf(section))
                }
                LibrarySection.Created -> LibraryData(emptyList(), graph.api.createdPlaylists(), setOf(section))
                LibrarySection.Collected -> LibraryData(emptyList(), graph.api.favoritePlaylists(), setOf(section))
            }
            if (generation != sessionGeneration) return false
            _state.update { state ->
                val previous = state.library
                val keep = previous?.playlists.orEmpty().filter { playlist ->
                    when (section) {
                        LibrarySection.Liked -> true
                        LibrarySection.Created -> playlist.owned == false
                        LibrarySection.Collected -> playlist.owned != false
                    }
                }
                val library = normalizeLibraryData(LibraryData(
                    if (section == LibrarySection.Liked) loaded.liked else previous?.liked.orEmpty(),
                    keep + loaded.playlists,
                    previous?.knownSections.orEmpty() + section,
                ))
                state.copy(library = library, libraryLoading = state.libraryLoading - section)
            }
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (generation != sessionGeneration) return false
            val message = if (requiresNewQrLogin(error)) "登录已过期，请重新扫码" else "刷新失败，点击重试"
            _state.update { it.copy(
                libraryLoading = it.libraryLoading - section,
                libraryErrors = it.libraryErrors + (section to message),
            ) }
            AppLog.write("LIBRARY", "section=$section failed=${error.javaClass.simpleName}")
            return false
        } finally {
            if (section == LibrarySection.Liked && generation == sessionGeneration) likesConfirmedDuringRead.clear()
        }
    }

    private fun List<Track>.withLike(track: Track, liked: Boolean): List<Track> = when {
        !liked -> filterNot { it.id == track.id }
        any { it.id == track.id } -> this
        else -> listOf(track) + this
    }

    private suspend fun cacheLibrary(generation: Long, owner: String) {
        try {
            cacheAccountSnapshot(saveLibrary = true, generation = generation, owner = owner)
        } catch (error: IOException) {
            AppLog.write("LIBRARY", "snapshot_io=${error.javaClass.simpleName}")
        }
    }

    private suspend fun restoreAccountSnapshot() {
        val generation = sessionGeneration
        val owner = accountId ?: "guest"
        val raw = try { graph.settings.accountSnapshots.first() } catch (error: IOException) {
            AppLog.write("LIBRARY", "snapshot_read=${error.javaClass.simpleName}")
            return
        }
        val cached = withContext(Dispatchers.Default) {
            runCatching { json.decodeFromString<CachedAccountSnapshots>(raw) }.getOrNull()
        }?.items?.firstOrNull { it.accountId == owner } ?: return
        if (generation != sessionGeneration || owner != (accountId ?: "guest")) return
        _state.update { state -> state.copy(
            home = state.home ?: cached.home,
            library = state.library ?: cached.library?.let(::normalizeLibraryData),
            offlineSnapshot = true,
        ) }
    }

    private suspend fun cacheAccountSnapshot(
        home: HomeData? = null,
        saveLibrary: Boolean = false,
        generation: Long = sessionGeneration,
        owner: String = accountId ?: "guest",
    ) = snapshotMutex.withLock {
        if (generation != sessionGeneration || owner != (accountId ?: "guest")) return@withLock
        val raw = graph.settings.accountSnapshots.first()
        val cache = withContext(Dispatchers.Default) {
            runCatching { json.decodeFromString<CachedAccountSnapshots>(raw) }.getOrDefault(CachedAccountSnapshots())
        }
        val old = cache.items.firstOrNull { it.accountId == owner }
        if (generation != sessionGeneration || owner != (accountId ?: "guest")) return@withLock
        val normalizedLibrary = (if (saveLibrary) _state.value.library else old?.library)?.let(::normalizeLibraryData)
        val updated = CachedAccountSnapshot(owner, home ?: old?.home, normalizedLibrary, System.currentTimeMillis())
        val serialized = withContext(Dispatchers.Default) { json.encodeToString(upsertAccountSnapshot(cache, updated)) }
        if (generation == sessionGeneration && owner == (accountId ?: "guest")) graph.settings.setAccountSnapshots(serialized)
    }
    fun loadProfile(force: Boolean = false) = viewModelScope.launch {
        val generation = sessionGeneration
        profileCacheReady.await()
        if (!signedIn || (!force && _state.value.profileLoaded)) return@launch
        if (!featureEnabled("profile")) return@launch _state.update { it.copy(profileLoaded = true, profileError = featureMessage("profile").ifBlank { "账号资料服务暂时维护" }) }
        runCatching { graph.api.profile() }.onSuccess { rawProfile ->
            if (generation != sessionGeneration) return@onSuccess
            val profile = normalizeUserProfile(rawProfile)
            _state.update { it.copy(profile = profile, profileLoaded = true, profileError = null) }
            graph.settings.setProfileCache(json.encodeToString(CachedUserProfile(accountId.orEmpty(), profile, System.currentTimeMillis())))
            graph.presence.accountChanged()
        }
            .onFailure { error ->
                if (generation != sessionGeneration) return@onFailure
                AppLog.write("PROFILE", "${error.javaClass.simpleName}:${error.message.orEmpty()}")
                _state.update { it.copy(profileLoaded = true, profileError = "会员状态读取失败，可点检查登录重试") }
            }
    }
    /** Refreshes only the account profile, so the settings page can update VIP rights without a full playback diagnostic. */
    fun refreshMembership() = viewModelScope.launch {
        if (!signedIn) return@launch fail(IllegalStateException("请先登录"))
        _state.update { it.copy(profileError = null, message = "正在读取会员权益…") }
        loadProfile(force = true).join()
        val result = _state.value
        _state.update { it.copy(message = if (result.profileError == null) "会员权益已更新" else result.profileError) }
    }
    fun diagnose() = viewModelScope.launch {
        _state.update { it.copy(message = "正在检查登录、歌单和播放地址…") }
        val profileJob = loadProfile(force = true)
        runCatching { graph.api.diagnose() }
            .onSuccess { result -> _state.update { it.copy(message = result, diagnostic = result) } }
            .onFailure { error -> _state.update { it.copy(diagnostic = "诊断失败：${error.message ?: "未知错误"}") }; fail(error) }
        profileJob.join()
    }
    fun loadRecent(): Job {
        recentJob?.takeIf { it.isActive }?.let { return it }
        return viewModelScope.launch {
            sessionReady.await()
            val generation = sessionGeneration
            val owner = accountId ?: return@launch _state.update { it.copy(recent = emptyList(), recentLoaded = true) }
            suspend fun localTracks() = graph.db.recent().all(owner).map {
                Track(it.trackId, it.title, it.artists.split(" / "), it.album, it.artworkUrl, playedAt = it.playedAt)
            }
            val local = localTracks()
            if (generation != sessionGeneration) return@launch
            _state.update { it.copy(recent = mergeRecent(local, it.recent), recentLoaded = true) }
            try {
                renewInBackground()
                val cloud = graph.api.recent()
                val latestLocal = localTracks()
                if (generation == sessionGeneration) _state.update { it.copy(recent = mergeRecent(latestLocal, cloud)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.write("RECENT", "cloud unavailable ${error.javaClass.simpleName}")
            }
        }.also { recentJob = it }
    }
    fun search(query: String, type: String, loadMore: Boolean = false) {
        val term = query.trim().takeIf(String::isNotEmpty) ?: return
        val sameQuery = _state.value.searchQuery == term && _state.value.searchType == type
        val append = loadMore && sameQuery
        val cursor = _state.value.searchCursor.takeIf { append } ?: if (loadMore) return else null
        if (sameQuery && searchJob?.isActive == true) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _state.update { state -> state.copy(
                searchLoading = true, searchType = type, searchQuery = term, searchCursor = cursor, searchError = null,
                searchTracks = if (sameQuery) state.searchTracks else emptyList(),
                searchCollections = if (sameQuery) state.searchCollections else emptyList(),
            ) }
            try {
                if (!append) {
                    try { graph.settings.addSearchHistory(term) }
                    catch (_: java.io.IOException) { AppLog.write("SEARCH", "history unavailable") }
                }
                val (tracks, collections, next) = if (type == "track") graph.api.searchTracks(term, cursor).let { Triple(it.items, emptyList<MusicCollection>(), it.nextCursor) }
                else graph.api.searchCollections(type, term, cursor).let { Triple(emptyList<Track>(), it.items, it.nextCursor) }
                _state.update { state -> state.copy(searchTracks = (if (append) state.searchTracks + tracks else tracks).distinctBy(Track::id), searchCollections = (if (append) state.searchCollections + collections else collections).distinctBy(MusicCollection::id), searchCursor = next, searchLoading = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val message = when {
                    append -> "下一页加载失败"
                    error is java.io.IOException -> "网络异常，点击重试"
                    error is QqBusinessException -> "搜索服务暂不可用，点击重试"
                    else -> "搜索失败，点击重试"
                }
                _state.update { it.copy(searchLoading = false, searchError = message) }
                AppLog.write("SEARCH", "category=$type failed=${error.javaClass.simpleName}")
            }
        }
    }
    fun clearSearchHistory() = viewModelScope.launch { graph.settings.clearSearchHistory() }
    fun featureEnabled(name: String): Boolean = _state.value.controlConfig.featureEnabled(name)
    fun featureMessage(name: String): String = _state.value.controlConfig.messages[name].orEmpty()

    private suspend fun restoreControlPlaneAndRefresh() {
        val raw = graph.settings.controlPlaneCache.first()
        val cached = withContext(Dispatchers.Default) {
            runCatching { json.decodeFromString<CachedControlPlane>(raw) }.getOrNull()
        }
        val now = System.currentTimeMillis()
        cached?.let { value -> _state.update { it.copy(
            controlConfig = value.config.takeIf { controlCacheIsFresh(value, now) } ?: RemoteFeatureConfig(),
            announcements = visibleAnnouncements(value.announcements, BuildConfig.VERSION_CODE, now),
            controlFetchedAt = value.fetchedAt,
        ) } }
        // Render cached values immediately, then check for newly published data
        // once on every cold start even while the cache is still fresh.
        refreshControlPlane(showStatus = false)
    }

    fun refreshControlPlane(showStatus: Boolean = true) = viewModelScope.launch {
        if (_state.value.controlRefreshing) return@launch
        _state.update { it.copy(controlRefreshing = true, controlError = null) }
        val (configResult, announcementsResult) = coroutineScope {
            val config = async { runCatching { graph.controlPlane.config() } }
            val announcements = async { runCatching { graph.controlPlane.announcements() } }
            config.await() to announcements.await()
        }
        val previous = _state.value
        if (configResult.isSuccess || announcementsResult.isSuccess) {
            val now = System.currentTimeMillis()
            val previousCache = CachedControlPlane(previous.controlConfig, previous.announcements, previous.controlFetchedAt)
            val partialError = configResult.exceptionOrNull() ?: announcementsResult.exceptionOrNull()
            val cache = CachedControlPlane(
                config = configResult.getOrNull()
                    ?: previous.controlConfig.takeIf { controlCacheIsFresh(previousCache, now) }
                    ?: RemoteFeatureConfig(),
                announcements = visibleAnnouncements(
                    announcementsResult.getOrDefault(previous.announcements),
                    BuildConfig.VERSION_CODE,
                    now,
                ),
                fetchedAt = now.takeIf { configResult.isSuccess } ?: previous.controlFetchedAt,
            )
            graph.settings.setControlPlaneCache(json.encodeToString(cache))
            _state.update { it.copy(
                controlConfig = cache.config, announcements = cache.announcements, controlFetchedAt = cache.fetchedAt,
                controlRefreshing = false, controlError = partialError?.message?.take(160),
                message = (if (partialError == null) "服务配置已同步" else "部分服务暂不可用，音乐功能继续直连")
                    .takeIf { showStatus },
            ) }
        } else {
            val message = configResult.exceptionOrNull()?.message ?: announcementsResult.exceptionOrNull()?.message ?: "控制面不可用"
            _state.update { current ->
                val cached = CachedControlPlane(current.controlConfig, current.announcements, current.controlFetchedAt)
                current.copy(
                    controlConfig = current.controlConfig.takeIf { controlCacheIsFresh(cached, System.currentTimeMillis()) } ?: RemoteFeatureConfig(),
                    announcements = visibleAnnouncements(current.announcements, BuildConfig.VERSION_CODE, System.currentTimeMillis()),
                    controlRefreshing = false, controlError = message.take(160),
                    message = "服务暂不可用，音乐功能继续直连".takeIf { showStatus },
                )
            }
        }
    }

    fun markAnnouncementSeen(id: String) = viewModelScope.launch { graph.settings.markAnnouncementSeen(id) }

    private suspend fun restorePendingUpdate() {
        val serialized = graph.settings.pendingUpdateRelease.first()
        if (serialized.isBlank()) return
        val release = runCatching { json.decodeFromString<ControlUpdate>(serialized) }.getOrNull()
        if (release == null || !release.hasUpdate || release.versionCode <= BuildConfig.VERSION_CODE) {
            graph.settings.setPendingUpdateRelease(null)
            return
        }
        val recovered = runCatching { graph.updates.recover(release) }.getOrElse {
            graph.settings.setPendingUpdateRelease(null)
            return
        }
        _state.update { current ->
            if (current.updateState != UpdateUiState.Idle) current else current.copy(
                updateState = recovered.ready?.let { UpdateUiState.Ready(release, it.absolutePath) }
                    ?: UpdateUiState.Available(release),
                message = when {
                    recovered.ready != null -> "已恢复校验通过的更新安装包"
                    recovered.partialBytes > 0 -> "上次下载已保留，可继续下载"
                    else -> current.message
                },
            )
        }
    }

    fun checkForUpdate() = viewModelScope.launch { checkForUpdateNow(showStatus = true) }

    private suspend fun checkForUpdateNow(showStatus: Boolean) {
        val previous = _state.value.updateState
        if (showStatus || previous !is UpdateUiState.Ready) {
            _state.update { it.copy(updateState = UpdateUiState.Checking) }
        }
        try {
            val release = graph.controlPlane.latestRelease()
            runCatching { graph.settings.setPendingUpdateRelease(json.encodeToString(release).takeIf { release.hasUpdate }) }
            _state.update { current ->
                val ready = (previous as? UpdateUiState.Ready)
                    ?.takeIf { release.hasUpdate && it.release.releaseId == release.releaseId }
                current.copy(
                    updateState = ready ?: if (release.hasUpdate) UpdateUiState.Available(release) else UpdateUiState.NoUpdate,
                    message = if (showStatus) {
                        if (release.hasUpdate) "发现新版本 ${release.versionName}" else "当前已是最新版本"
                    } else current.message,
                )
            }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            _state.update { current ->
                current.copy(
                    updateState = (previous as? UpdateUiState.Ready)
                        ?: UpdateUiState.Error(error.message ?: "检查更新失败"),
                )
            }
        }
    }

    fun downloadUpdate(release: ControlUpdate) {
        updateJob?.cancel()
        updateJob = viewModelScope.launch {
            runCatching { graph.settings.setPendingUpdateRelease(json.encodeToString(release)) }
            _state.update {
                it.copy(
                    updateState = UpdateUiState.Downloading(release, 0, release.apk.sizeBytes),
                    message = "正在下载更新…",
                )
            }
            runCatching {
                graph.updates.downloadAndVerify(
                    release,
                    onProgress = { bytes, total -> _state.update { it.copy(updateState = UpdateUiState.Downloading(release, bytes, total)) } },
                    onVerifying = { _state.update { it.copy(updateState = UpdateUiState.Verifying(release)) } },
                )
            }.onSuccess { file -> _state.update { it.copy(updateState = UpdateUiState.Ready(release, file.absolutePath), message = "更新已校验，正在打开安装器") } }
                .onFailure { error ->
                    if (error !is CancellationException) {
                        val verifying = _state.value.updateState is UpdateUiState.Verifying
                        val stage = if (verifying) "校验" else "下载"
                        val reason = when (error) {
                            is java.io.InterruptedIOException -> "网络超时，请稍后重试"
                            is java.net.UnknownHostException -> "无法连接更新服务"
                            is java.io.IOException -> "连接或存储异常，请检查网络及剩余空间"
                            else -> error.message ?: "请稍后重试"
                        }
                        AppLog.write("UPDATE", "stage=$stage release=${release.releaseId} reason=${error.javaClass.simpleName}")
                        val message = "${stage}失败：$reason"
                        _state.update { it.copy(updateState = UpdateUiState.Error(message, release), message = message) }
                    }
                }
        }
    }

    fun submitDiagnostics() = viewModelScope.launch {
        if (!featureEnabled("diagnostics")) return@launch _state.update { it.copy(message = featureMessage("diagnostics").ifBlank { "诊断提交暂不可用" }) }
        _state.update { it.copy(diagnosticUploadState = DiagnosticUploadState.Uploading) }
        val logExcerpt = withContext(Dispatchers.IO) { AppLog.diagnosticExcerpt() }
        val payload = DiagnosticUpload(
            version = BuildConfig.VERSION_NAME, versionCode = BuildConfig.VERSION_CODE,
            sdk = android.os.Build.VERSION.SDK_INT,
            manufacturer = android.os.Build.MANUFACTURER.orEmpty().replace('\n', ' ').take(40),
            model = android.os.Build.MODEL.orEmpty().replace('\n', ' ').take(60),
            report = buildString {
                append("QMusic Watch diagnostics\n")
                append("version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
                append("sdk=${android.os.Build.VERSION.SDK_INT}\n")
                append("signedIn=${signedIn}\n")
                append("networkControl=${redactDiagnosticMessage(_state.value.controlError ?: "ok")}\n\n")
                append(logExcerpt)
            }.take(58_000),
        )
        runCatching { graph.controlPlane.uploadDiagnostics(payload) }
            .onSuccess { receipt -> _state.update { it.copy(diagnosticUploadState = DiagnosticUploadState.Success(receipt.requestId), message = "诊断已提交") } }
            .onFailure { error -> _state.update { it.copy(diagnosticUploadState = DiagnosticUploadState.Error(error.message ?: "诊断提交失败")) } }
    }

    fun resetDiagnosticUpload() = _state.update { it.copy(diagnosticUploadState = DiagnosticUploadState.Idle) }

    fun prepareUpdateInstall(release: ControlUpdate, filePath: String, onReady: (File) -> Unit) = viewModelScope.launch {
        val file = File(filePath)
        _state.update { it.copy(updateState = UpdateUiState.Verifying(release)) }
        runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { graph.updates.verifyDownloadedApk(file, release) }; file }
            .onSuccess { verified -> _state.update { it.copy(updateState = UpdateUiState.Ready(release, verified.absolutePath)) }; onReady(verified) }
            .onFailure { error ->
                if (error is CancellationException) throw error
                AppLog.write("UPDATE", "stage=preinstall release=${release.releaseId} reason=${error.javaClass.simpleName}")
                val message = "安装前校验失败：" + if (error is java.io.IOException) "无法读取安装包" else (error.message ?: "请重新下载")
                _state.update { it.copy(updateState = UpdateUiState.Error(message, release), message = message) }
            }
    }
    fun requestPlay(
        track: Track,
        allowSpeaker: Boolean = false,
        sourceQueue: List<Track>? = null,
        forceFreshStream: Boolean = false,
    ) = startTrack(track, allowSpeaker, sourceQueue, forceFreshStream)

    private fun startTrack(
        track: Track, allowSpeaker: Boolean, sourceQueue: List<Track>? = null,
        forceFreshStream: Boolean = false, step: QueueStep? = null, before: QueueOrder? = null,
    ) {
        clearServiceRecovery()
        qualitySwitchJob?.cancel(); qualitySwitchJob = null
        playJob?.cancel()
        playJob = viewModelScope.launch {
        sessionReady.await()
        _state.update { it.copy(playbackLoading = true, message = null) }
        if (!track.playable && !track.requiresVip) return@launch failPlayback(IllegalStateException("这首歌曲当前不可播放"))
        // Read the persisted snapshot for this play request. The previous
        // lazy compatibility flow could remain at its default `true`, causing
        // the warning to appear after the user had disabled it in Settings.
        // Reading the DataStore flow also closes the small race where a user
        // toggles the switch and starts playback immediately afterwards.
        val playbackSettings = graph.settings.snapshot.first()
        if (playbackSettings.headphoneWarning && !allowSpeaker && !com.ronan.qmusicwatch.playback.hasPrivateAudioOutput(getApplication())) {
            pendingQueue = sourceQueue
            _state.update { it.copy(pendingSpeakerTrack = track, playbackLoading = false) }; return@launch
        }
        val owner = accountId ?: return@launch failPlayback(IllegalStateException("请先登录后播放"))
        var issuedUrl = ""
        var issuedExpiresAt = 0L
        val requestedQuality = playbackSettings.quality
        var issuedQuality = requestedQuality
        var resolvedTrack = track
        runCatching {
            val local = graph.db.downloads().find(track.id, owner)?.takeIf { it.status == "complete" && File(it.filePath).exists() }
            if (local == null && !featureEnabled("stream")) error(featureMessage("stream").ifBlank { "在线播放暂时维护，仍可播放已缓存歌曲" })
            val stream = if (local == null) {
                renewInBackground()
                if (forceFreshStream) graph.api.refreshStream(track, requestedQuality)
                else graph.api.stream(track, requestedQuality)
            } else null
            val uri = local?.let { android.net.Uri.fromFile(File(it.filePath)).toString() } ?: stream!!.url
            local?.let { item -> cachedArtworkFile(item.filePath).takeIf(File::exists)?.let { resolvedTrack = track.copy(artworkUrl = android.net.Uri.fromFile(it).toString()) } }
            issuedUrl = uri
            issuedExpiresAt = stream?.expiresAt ?: Long.MAX_VALUE
            issuedQuality = stream?.quality ?: local?.quality ?: requestedQuality
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val mode = graph.settings.playMode.first()
            if (step != null && before != activeOrder()) {
                _state.update { it.copy(playbackLoading = false) }
                return@launch
            }
            val fresh = sourceQueue?.takeIf(List<Track>::isNotEmpty)
            if (fresh != null) _queueReversed.value = false
            val order = fresh?.let { QueueOrder(it.distinctBy(Track::id)) } ?: step?.order ?: activeOrder()
            val withTrack = if (order.tracks.none { it.id == track.id }) order.copy(tracks = order.tracks + track) else order
            applyOrder(withTrack.inMode(mode, track.id), track.id)
            pendingQueue = null
            lastStreamUrl = issuedUrl
            lastStreamExpiresAt = issuedExpiresAt
            lastStreamQuality = issuedQuality
            _state.update {
                it.copy(
                    currentTrack = resolvedTrack,
                    activeStreamQuality = reportedQualityId(issuedQuality),
                    lyrics = emptyList(),
                    pendingSpeakerTrack = null,
                    playbackLoading = false,
                    playEvent = System.nanoTime(),
                    message = qualityFallbackMessage(requestedQuality, issuedQuality),
                )
            }
            // A saved position belongs to one track, not to whichever song the
            // user selects first. Consume it before the optional lyric request.
            val initialPosition = restoredPosition.takeIf { restoredTrackId == track.id }?.coerceAtLeast(0L) ?: 0L
            restoredPosition = 0L
            restoredTrackId = null
            // The service can receive a load error immediately after prepare,
            // so make the new stream recoverable before handing it to Media3.
            persistSnapshotNow(initialPosition, allowMediaMismatch = true)
            graph.playback.play(track.id, uri, track.title, track.artists.joinToString(" / "), resolvedTrack.artworkUrl)
            if (initialPosition > 0 && _state.value.currentTrack?.id == track.id) graph.playback.seek(initialPosition)
            graph.db.recent().upsert(RecentEntity(track.id, owner, track.title, track.artists.joinToString(" / "), track.album, track.artworkUrl, System.currentTimeMillis()))
            try {
                loadLyrics(track, local?.filePath)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                AppLog.write("LYRICS", "track=${track.id} ${error.javaClass.simpleName}:${error.message.orEmpty()}")
                emptyList()
            }
        }.onSuccess { parsedLyrics ->
            if (_state.value.currentTrack?.id == track.id && graph.playback.currentMediaId() == track.id) {
                _state.update { it.copy(lyrics = parsedLyrics) }
            }
        }.onFailure { error -> if (error !is CancellationException) failPlayback(error) }
        }
    }
    fun continueOnSpeaker() { _state.value.pendingSpeakerTrack?.let { requestPlay(it, true, pendingQueue) } }
    fun dismissSpeakerPrompt() = _state.update { it.copy(pendingSpeakerTrack = null) }
    private suspend fun loadLyrics(track: Track, localAudioPath: String?): List<LyricLine> {
        var data = withContext(Dispatchers.IO) {
            localAudioPath?.let { cachedLyricsFile(it).takeIf(File::exists)?.let { file -> runCatching { json.decodeFromString<LyricsData>(file.readText()) }.getOrNull() } }
        }
        if (data == null) {
            if (!featureEnabled("lyrics")) return emptyList()
            data = graph.api.lyrics(track.id)
            localAudioPath?.let { path ->
                val encoded = json.encodeToString(data)
                runCatching { withContext(Dispatchers.IO) { cachedLyricsFile(path).writeText(encoded) } }
                    .onFailure {
                        if (it is CancellationException) throw it
                        AppLog.write("LYRICS", "cache_write_failed ${it.javaClass.simpleName}")
                    }
            }
        }
        return LrcParser.parse(data.original, data.translation, data.wordSync)
    }
    fun reloadLyrics() = viewModelScope.launch {
        val track = _state.value.currentTrack ?: return@launch
        val generation = sessionGeneration
        val owner = accountId ?: return@launch fail(IllegalStateException("请先登录"))
        val local = graph.db.downloads().find(track.id, owner)?.takeIf { it.status == "complete" && File(it.filePath).exists() }
        _state.update { it.copy(message = "正在重新加载歌词…") }
        runCatching { loadLyrics(track, local?.filePath) }
            .onSuccess { lines ->
                if (generation == sessionGeneration && _state.value.currentTrack?.id == track.id) {
                    _state.update { it.copy(lyrics = lines, message = if (lines.isEmpty()) "这首歌暂无歌词" else "歌词已重新加载") }
                }
            }
            .onFailure { error ->
                if (error is CancellationException) throw error
                if (generation == sessionGeneration && _state.value.currentTrack?.id == track.id) fail(error)
            }
    }
    fun cache(track: Track, groupName: String = "单曲缓存", requestedQuality: String? = null) {
        val owner = accountId ?: return fail(IllegalStateException("请先登录"))
        val generation = sessionGeneration
        viewModelScope.launch {
            // Read the persisted policy for this request, rather than a UI
            // compatibility flow that may not have a subscriber yet.
            runCatching {
                downloadPolicyMutex.withLock {
                    val preferences = graph.settings.snapshot.first()
                    if (generation != sessionGeneration || accountId != owner) throw CancellationException("下载所属账号已变更")
                    graph.downloads.enqueue(track, owner, requestedQuality ?: preferences.quality, preferences.wifiOnlyDownload, groupName)
                    preferences
                }
            }
                .onSuccess { preferences ->
                    if (generation == sessionGeneration) _state.update { s -> s.copy(message = if (preferences.wifiOnlyDownload) "已加入缓存，仅 Wi-Fi 下载" else "已加入离线缓存") }
                }
                .onFailure(::fail)
        }
    }
    fun cacheAll(tracks: List<Track>, groupName: String = "播放列表缓存") = tracks.forEach { cache(it, groupName) }
    fun resumeDownload(item: com.ronan.qmusicwatch.data.DownloadEntity) = cache(
        Track(item.trackId, item.title, item.artists.split(" / "), artworkUrl = item.artworkUrl, qualities = allAudioQualitySpecs().map(AudioQualitySpec::id)),
        item.groupName,
        item.quality,
    )
    fun pauseDownload(id: String) = viewModelScope.launch {
        val owner = accountId ?: return@launch
        runCatching { graph.downloads.pause(id, owner) }.onFailure(::fail)
    }
    fun deleteDownload(id: String, owner: String) = viewModelScope.launch {
        runCatching { graph.downloads.delete(id, owner) }.onFailure(::fail)
    }
    fun deleteInvalidDownloads() = viewModelScope.launch {
        val owner = accountId ?: return@launch
        runCatching { graph.downloads.deleteInvalid(owner) }
            .onSuccess { count -> _state.update { it.copy(message = if (count == 0) "没有失效缓存" else "已删除 $count 个失效缓存") } }
            .onFailure(::fail)
    }
    fun deleteLockedDownloads() = viewModelScope.launch {
        runCatching { graph.downloads.deleteLocked(accountId) }
            .onSuccess { count -> _state.update { it.copy(message = "已删除 $count 首其他账号锁定缓存") } }
            .onFailure(::fail)
    }
    fun deleteDownloadGroup(groupName: String) = viewModelScope.launch {
        val owner = accountId ?: return@launch fail(IllegalStateException("请先登录"))
        runCatching { graph.downloads.deleteGroup(owner, groupName) }
            .onSuccess { count -> _state.update { it.copy(message = "已删除“$groupName”中的 $count 首缓存") } }
            .onFailure(::fail)
    }
    fun like(track: Track, liked: Boolean) = viewModelScope.launch {
        if (!requirePlaylistWrites()) return@launch
        sessionReady.await()
        val owner = accountId ?: return@launch fail(IllegalStateException("请先登录"))
        val generation = sessionGeneration
        if (!pendingLikes.add(track.id)) return@launch
        try {
            if (_state.value.library == null) restoreAccountSnapshot()
            if (generation != sessionGeneration) return@launch
            graph.api.like(track, liked)
            if (generation != sessionGeneration) return@launch
            if (LibrarySection.Liked in _state.value.libraryLoading) likesConfirmedDuringRead[track.id] = track to liked
            _state.update { state ->
                val library = state.library ?: LibraryData(emptyList(), emptyList(), emptySet())
                state.copy(
                    library = library.copy(liked = library.liked.withLike(track, liked)),
                    message = if (liked) "已添加到我喜欢" else "已取消喜欢",
                )
            }
            cacheLibrary(generation, owner)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (generation == sessionGeneration) fail(error)
        } finally {
            if (generation == sessionGeneration) pendingLikes.remove(track.id)
        }
    }
    fun loadDetail(type: String, collection: MusicCollection, editable: Boolean = false) {
        detailJob?.cancel()
        val request = Triple(type, collection, editable)
        val samePlaylist = detailRequest == request
        detailRequest = request
        val directoryId = collection.directoryId.takeIf { editable }
        _state.update { it.copy(
            detail = it.detail.takeIf { samePlaylist }, detailDirectoryId = directoryId,
            detailTitle = collection.title, detailLoading = true, detailError = null,
        ) }
        detailJob = viewModelScope.launch {
            sessionReady.await()
            val generation = sessionGeneration
            val owner = accountId
            val cacheKey = collection.playlistSnapshotKey().takeIf { type == "playlist" }
            if (owner != null && cacheKey != null && _state.value.detail == null) {
                val cached = playlistSnapshotIo { graph.playlistSnapshots.read(owner, cacheKey) }
                if (generation != sessionGeneration) return@launch
                if (cached != null) _state.update { it.copy(detail = cached) }
            }
            try {
                val value = graph.api.collection(type, collection)
                if (generation != sessionGeneration) return@launch
                if (owner != null && cacheKey != null) playlistSnapshotIo { graph.playlistSnapshots.save(owner, cacheKey, value) }
                if (generation == sessionGeneration) _state.update { it.copy(detail = value, detailLoading = false, detailError = null) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation != sessionGeneration) return@launch
                _state.update { state -> state.copy(detailLoading = false, detailError = when {
                    state.detail != null && error is IOException -> "离线歌单"
                    state.detail != null && requiresNewQrLogin(error) -> "登录已过期"
                    state.detail != null -> "歌单刷新失败"
                    cacheKey != null && error is IOException -> "尚无离线歌单记录，联网打开一次后可查看"
                    error is IOException -> "网络不可用，请联网重试"
                    requiresNewQrLogin(error) -> "QQ 音乐登录已过期，请在设置中重新扫码"
                    else -> error.message?.takeIf(String::isNotBlank) ?: "歌单读取失败"
                }) }
                AppLog.write("DETAIL", "load_failed=${error.javaClass.simpleName}")
            }
        }
    }

    private fun MusicCollection.playlistSnapshotKey(): String? {
        val identity = qqPlaylistDetailIdentity(this)
        return when {
            identity.directoryId > 0 -> "dir:${identity.directoryId}"
            identity.dissId > 0 -> "diss:${identity.dissId}"
            else -> null
        }
    }

    private suspend fun <T> playlistSnapshotIo(block: suspend () -> T): T? = try {
        block()
    } catch (error: IOException) {
        AppLog.write("DETAIL", "snapshot_io=${error.javaClass.simpleName}")
        null
    }
    fun retryDetail() {
        detailRequest?.let { (type, collection, editable) ->
            loadDetail(type, collection, editable)
        }
    }
    private fun refreshCreatedAfterWrite() {
        // A request started before the write can still return the old list.
        librarySectionJobs.remove(LibrarySection.Created)?.cancel()
        loadLibrary(LibrarySection.Created)
    }

    fun createPlaylist(title: String) = viewModelScope.launch {
        if (!requirePlaylistWrites()) return@launch
        sessionReady.await()
        val generation = sessionGeneration
        runCatching { graph.api.createPlaylist(title) }.onSuccess {
            if (generation == sessionGeneration) refreshCreatedAfterWrite()
        }.onFailure { if (generation == sessionGeneration) fail(it) }
    }
    fun renamePlaylist(id: String, title: String) = viewModelScope.launch {
        if (!requirePlaylistWrites()) return@launch
        val owner = accountId
        val generation = sessionGeneration
        runCatching { graph.api.renamePlaylist(id, title) }.onSuccess {
            if (generation != sessionGeneration) return@onSuccess
            if (owner != null) playlistSnapshotIo { graph.playlistSnapshots.update(owner, "dir:$id") { it.copy(title = title) } }
            if (generation == sessionGeneration) refreshCreatedAfterWrite()
        }.onFailure { if (generation == sessionGeneration) fail(it) }
    }
    fun deletePlaylist(id: String) = viewModelScope.launch {
        if (!requirePlaylistWrites()) return@launch
        val owner = accountId
        val generation = sessionGeneration
        runCatching { graph.api.deletePlaylist(id) }.onSuccess {
            if (generation != sessionGeneration) return@onSuccess
            if (owner != null) playlistSnapshotIo { graph.playlistSnapshots.delete(owner, "dir:$id") }
            if (generation == sessionGeneration) refreshCreatedAfterWrite()
        }.onFailure { if (generation == sessionGeneration) fail(it) }
    }
    fun addToPlaylist(track: Track, id: String) = viewModelScope.launch {
        if (!requirePlaylistWrites()) return@launch
        val owner = accountId
        val generation = sessionGeneration
        runCatching { graph.api.changePlaylistTrack(id, track, true) }.onSuccess {
            if (generation != sessionGeneration) return@onSuccess
            if (owner != null) playlistSnapshotIo {
                graph.playlistSnapshots.update(owner, "dir:$id") { detail ->
                    if (detail.tracks.any { it.id == track.id }) detail else detail.copy(
                        tracks = detail.tracks + track,
                        trackCount = if (detail.trackCount < 0) -1 else detail.trackCount + 1,
                    )
                }
            }
            if (generation == sessionGeneration) {
                _state.update { it.copy(message = "已加入歌单") }
                refreshCreatedAfterWrite()
            }
        }.onFailure { if (generation == sessionGeneration) fail(it) }
    }
    fun removeFromPlaylist(track: Track, id: String) = viewModelScope.launch {
        if (!requirePlaylistWrites()) return@launch
        val owner = accountId
        val generation = sessionGeneration
        val sourceDetailRequest = detailRequest
        runCatching { graph.api.changePlaylistTrack(id, track, false) }
            .onSuccess {
                if (generation != sessionGeneration) return@onSuccess
                if (owner != null) playlistSnapshotIo {
                    graph.playlistSnapshots.update(owner, "dir:$id") { it.withoutTrack(track.id) }
                }
                if (generation != sessionGeneration) return@onSuccess
                _state.update { state ->
                    if (detailRequest === sourceDetailRequest && state.detailDirectoryId == id) {
                        state.copy(message = "已从歌单移除", detail = state.detail?.withoutTrack(track.id))
                    } else state.copy(message = "已从歌单移除")
                }
                refreshCreatedAfterWrite()
            }
            .onFailure { error ->
                if (error is CancellationException) throw error
                if (generation == sessionGeneration) fail(error)
            }
    }
    private fun CollectionDetail.withoutTrack(id: String): CollectionDetail {
        val remaining = tracks.filterNot { it.id == id }
        return copy(tracks = remaining, trackCount = if (trackCount < 0) -1 else
            (trackCount - (tracks.size - remaining.size)).coerceAtLeast(0))
    }
    internal suspend fun trackQualityFiles(mid: String): Map<String, Boolean> {
        if (!signedIn || !featureEnabled("stream")) return emptyMap()
        return try {
            graph.api.trackQualityFiles(mid)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.write("QUALITY", "detail unavailable ${error.javaClass.simpleName}")
            emptyMap()
        }
    }

    fun setQuality(value: String) {
        qualitySwitchJob?.cancel()
        qualitySwitchJob = viewModelScope.launch {
            val requested = normalizeQualityId(value)
            val profile = _state.value.profile
            val entitlement = profileQualityOptions(profile).first { it.id == requested }
            if (!entitlement.available) {
                _state.update {
                    it.copy(message = entitlement.reason.ifBlank { "当前账号不能使用${qualityLabel(requested)}" })
                }
                return@launch
            }
            graph.settings.setQuality(requested)
            val track = _state.value.currentTrack
            if (track == null || lastStreamUrl.startsWith("file:") || lastStreamUrl.isBlank()) {
                _state.update { it.copy(message = "默认音质已设为${qualityLabel(requested)}") }
                return@launch
            }
            if (!featureEnabled("stream")) {
                _state.update { it.copy(message = "默认音质已设为${qualityLabel(requested)}，下次在线播放时生效") }
                return@launch
            }
            _state.update { it.copy(message = "正在切换到${qualityLabel(requested)}…") }
            try {
                // List metadata can omit higher tiers. Let the official stream
                // response validate the selected default, just as on next play.
                val stream = graph.api.stream(track, requested)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (_state.value.currentTrack?.id != track.id || graph.playback.currentMediaId() != track.id) return@launch
                val position = graph.playback.position()
                val playWhenReady = graph.playback.playWhenReady()
                graph.playback.replaceStream(
                    id = track.id,
                    uri = stream.url,
                    title = track.title,
                    artist = track.artists.joinToString(" / "),
                    artwork = track.artworkUrl,
                    startPositionMs = position,
                    playWhenReady = playWhenReady,
                )
                lastStreamUrl = stream.url
                lastStreamExpiresAt = stream.expiresAt
                lastStreamQuality = stream.quality
                persistSnapshot(position)
                _state.update {
                    it.copy(
                        activeStreamQuality = reportedQualityId(stream.quality),
                        message = qualityFallbackMessage(requested, stream.quality)
                            ?: "已切换到${qualityLabel(stream.quality)}",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                failPlayback(error)
            }
        }
    }
    fun setHeadphoneWarning(value: Boolean) = viewModelScope.launch {
        graph.settings.setHeadphoneWarning(value)
    }
    fun setAutoOpenPlayer(value: Boolean) = viewModelScope.launch { graph.settings.setAutoOpenPlayer(value) }
    fun setPlayMode(value: String) = viewModelScope.launch {
        graph.settings.setPlayMode(value)
        val current = _state.value.currentTrack?.id
        val order = activeOrder()
        val changed = order.inMode(value, current)
        if (changed != order) {
            applyOrder(changed, current)
            persistSnapshotNow(playbackPositionForSnapshot())
        }
    }
    fun setLyricSize(value: String) = viewModelScope.launch { graph.settings.setLyricSize(value) }
    fun setLyricTranslation(value: Boolean) = viewModelScope.launch { graph.settings.setLyricTranslation(value) }
    fun setLyricOriginal(value: Boolean) = viewModelScope.launch { graph.settings.setLyricOriginal(value) }
    fun setLyricOffset(value: Long) = viewModelScope.launch { graph.settings.setLyricOffset(value) }
    fun setLyricAnimation(value: String) = viewModelScope.launch { graph.settings.setLyricAnimation(value) }
    fun setLyricAlignment(value: String) = viewModelScope.launch { graph.settings.setLyricAlignment(value) }
    fun setPureBlack(value: Boolean) = viewModelScope.launch { graph.settings.setPureBlack(value) }
    fun setLowPowerPlayer(value: Boolean) = viewModelScope.launch { graph.settings.setLowPowerPlayer(value) }
    fun setRotaryVolumeEnabled(value: Boolean) = viewModelScope.launch { graph.settings.setRotaryVolumeEnabled(value) }
    fun setRotaryReversed(value: Boolean) = viewModelScope.launch { graph.settings.setRotaryReversed(value) }
    fun setRotaryVolumeKeysScroll(value: Boolean) = viewModelScope.launch { graph.settings.setRotaryVolumeKeysScroll(value) }
    fun setWifiOnlyDownload(value: Boolean) = viewModelScope.launch {
        runCatching {
            downloadPolicyMutex.withLock {
                graph.settings.setWifiOnlyDownload(value)
                accountId?.let { graph.downloads.updateQueuedNetworkPolicy(it, value) }
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            fail(error)
        }
    }
    fun setDailyCount(value: Int) = viewModelScope.launch { graph.settings.setDailyCount(value) }
    fun setUiSize(value: String) = viewModelScope.launch { graph.settings.setUiSize(value) }
    fun cacheArtworkAccent(artworkUrl: String, argb: Long) = viewModelScope.launch {
        graph.settings.setArtworkAccent("${artworkUrl.take(400)}|$argb")
    }
    fun addToQueue(track: Track) { if (_queue.value.none { it.id == track.id }) _queue.value = _queue.value + track; persistSnapshot(); _state.update { it.copy(message = "已加入播放列表") } }
    fun enqueueNext(track: Track) {
        val items = insertNext(_queue.value, _state.value.currentTrack?.id, track)
        _queue.value = items
        _queueIndex.value = _state.value.currentTrack?.let { playing -> items.indexOfFirst { it.id == playing.id } } ?: -1
        persistSnapshot()
        _state.update { it.copy(message = "已设为下一首") }
    }
    fun removeFromQueue(index: Int) {
        val items = _queue.value.toMutableList()
        if (index !in items.indices) return
        items.removeAt(index); _queue.value = items
        _queueIndex.value = _state.value.currentTrack?.let { playing -> items.indexOfFirst { it.id == playing.id } } ?: -1
        persistSnapshot()
    }
    fun clearQueue() { applyOrder(QueueOrder(emptyList()), null); persistSnapshot() }
    fun removeQueueDuplicates() {
        val before = _queue.value.size
        _queue.value = _queue.value.distinctBy(Track::id)
        _queueIndex.value = _state.value.currentTrack?.let { playing -> _queue.value.indexOfFirst { it.id == playing.id } } ?: -1
        persistSnapshot(); _state.update { it.copy(message = "已移除 ${before - _queue.value.size} 首重复歌曲") }
    }
    fun reverseQueue() {
        _queue.value = _queue.value.reversed(); _queueReversed.value = !_queueReversed.value
        _queueIndex.value = _state.value.currentTrack?.let { playing -> _queue.value.indexOfFirst { it.id == playing.id } } ?: -1
        persistSnapshot()
    }
    fun moveQueueItem(source: List<Track>, from: Int, to: Int) {
        // A gesture belongs to one particular order. Never overwrite a queue
        // modified by another action while the finger was down.
        if (_queue.value != source) return
        val items = movedQueue(source, from, to)
        if (items === source) return
        _queue.value = items
        _queueIndex.value = _state.value.currentTrack?.let { playing ->
            items.indexOfFirst { it.id == playing.id }
        } ?: -1
        persistSnapshot()
    }
    fun playQueueItem(index: Int) { _queue.value.getOrNull(index)?.let { requestPlay(it, true) } }
    fun skipNext() = playAdjacent(1, false)
    fun skipPrevious() = playAdjacent(-1, false)
    private fun playAdjacent(delta: Int, ended: Boolean) {
        viewModelScope.launch {
            val mode = graph.settings.playMode.first()
            val before = activeOrder()
            val step = before.step(_state.value.currentTrack?.id, delta, mode, ended) ?: return@launch
            startTrack(step.order.tracks[step.index], true, step = step, before = before)
        }
    }
    fun saveQueueAsPlaylist(title: String) = viewModelScope.launch {
        if (!requirePlaylistWrites()) return@launch
        sessionReady.await()
        val generation = sessionGeneration
        val tracks = _queue.value
        var created = false
        runCatching {
            val playlist = graph.api.createPlaylist(title)
            created = true
            for (track in tracks) {
                if (generation != sessionGeneration) return@launch
                graph.api.changePlaylistTrack(playlist.directoryId, track, true)
            }
        }.onSuccess {
            if (generation == sessionGeneration) _state.update { it.copy(message = "播放列表已保存为歌单") }
        }.onFailure { error ->
            if (generation == sessionGeneration) fail(error)
        }
        if (created && generation == sessionGeneration) refreshCreatedAfterWrite()
    }

    private fun requirePlaylistWrites(): Boolean {
        if (featureEnabled("playlistWrites")) return true
        fail(IllegalStateException(featureMessage("playlistWrites").ifBlank { "收藏与歌单编辑暂时维护" }))
        return false
    }
    fun loadQueueImportLiked() { queueImportJob?.cancel(); queueImportJob = null; _state.update { it.copy(queueImportTitle = "我喜欢", queueImportTracks = it.library?.liked.orEmpty(), queueImportLoading = false) } }
    fun loadQueueImportPlaylist(collection: MusicCollection) {
        queueImportJob?.cancel()
        val generation = sessionGeneration
        queueImportJob = viewModelScope.launch {
        _state.update { it.copy(queueImportTitle = collection.title, queueImportTracks = emptyList(), queueImportLoading = true) }
        try {
            val detail = graph.api.collection("playlist", collection)
            if (generation == sessionGeneration) _state.update { it.copy(queueImportTitle = detail.title, queueImportTracks = detail.tracks, queueImportLoading = false) }
        } catch (cancelled: CancellationException) { throw cancelled } catch (error: Throwable) {
            if (generation == sessionGeneration) { _state.update { it.copy(queueImportTitle = "", queueImportTracks = emptyList(), queueImportLoading = false) }; fail(error) }
        }
        }
    }
    fun clearQueueImport() { queueImportJob?.cancel(); queueImportJob = null; _state.update { it.copy(queueImportTitle = "", queueImportTracks = emptyList(), queueImportLoading = false) } }
    fun addSelectedQueueTracks(ids: Set<String>) {
        val before = _queue.value.size
        _queue.value = mergeSelectedQueue(_queue.value, _state.value.queueImportTracks, ids)
        _queueIndex.value = _state.value.currentTrack?.let { current -> _queue.value.indexOfFirst { it.id == current.id } } ?: -1
        val added = _queue.value.size - before
        persistSnapshot(); clearQueueImport(); _state.update { it.copy(message = "已加入 $added 首歌曲") }
    }
    fun startSleepTimer(minutes: Int, finishCurrent: Boolean = false) { graph.playback.startSleepTimer(minutes, finishCurrent); viewModelScope.launch { graph.settings.setLastSleepMinutes(minutes) }; _state.update { it.copy(message = if (finishCurrent) "$minutes 分钟后播完当前歌曲关闭" else "将在 $minutes 分钟后停止播放") } }
    fun cancelSleepTimer() { graph.playback.cancelSleepTimer(); _state.update { it.copy(message = "已取消定时关闭") } }
    fun playbackPosition() = graph.playback.position()
    fun playbackDuration() = graph.playback.duration()
    fun isPlaying() = graph.playback.isPlaying()
    fun playbackSnapshot() = graph.playback.snapshot()
    fun pausePlayback() { graph.playback.pause(); persistSnapshot() }
    fun resumePlayback() {
        if (_state.value.playbackLoading) return
        if (graph.playback.duration() == 0L) {
            _state.value.currentTrack?.let { requestPlay(it, allowSpeaker = true, forceFreshStream = true) }
        } else {
            graph.playback.resume()
        }
    }
    fun seek(position: Long) = graph.playback.seek(position)
    fun refreshDeviceVolume() = graph.playback.refreshDeviceVolume()
    fun adjustVolume(direction: Int, showSystemUi: Boolean = true): Boolean =
        graph.playback.adjustVolume(direction, showSystemUi)
    fun savePlaybackState() = persistSnapshot()
    private fun playbackPositionForSnapshot(): Long =
        if (graph.playback.currentMediaId().isBlank() && restoredTrackId == _state.value.currentTrack?.id) restoredPosition
        else graph.playback.position()
    private fun persistSnapshot(position: Long = playbackPositionForSnapshot()): Job {
        val generation = sessionGeneration
        val trackId = _state.value.currentTrack?.id
        return viewModelScope.launch { persistSnapshotNow(position, expectedGeneration = generation, expectedTrackId = trackId) }
    }
    private suspend fun persistSnapshotNow(
        position: Long,
        allowMediaMismatch: Boolean = false,
        expectedGeneration: Long = sessionGeneration,
        expectedTrackId: String? = _state.value.currentTrack?.id,
    ) = playbackSnapshotMutex.withLock {
        if (expectedGeneration != sessionGeneration || expectedTrackId != _state.value.currentTrack?.id) return@withLock
        val owner = accountId ?: return@withLock
        val track = _state.value.currentTrack
        val activeMediaId = graph.playback.currentMediaId()
        if (!allowMediaMismatch && activeMediaId.isNotBlank() && track?.id != activeMediaId) return@withLock
        val activeUri = graph.playback.currentUri().takeUnless { allowMediaMismatch }.orEmpty()
            .takeIf { activeMediaId == track?.id && it.isNotBlank() }
            .orEmpty()
        graph.settings.updatePlaybackSnapshot { currentValue ->
            if (expectedGeneration != sessionGeneration || owner != accountId || expectedTrackId != _state.value.currentTrack?.id) {
                return@updatePlaybackSnapshot currentValue
            }
            val current = runCatching {
                json.decodeFromString<PlaybackSnapshot>(currentValue)
            }.getOrNull()
            val streamUrl = activeUri.ifBlank { lastStreamUrl }
            val matchingStream = current?.takeIf {
                it.belongsToAccount(owner) &&
                    it.track?.id == track?.id &&
                    it.streamUrl == streamUrl
            }
            val streamExpiresAt = when {
                streamUrl.startsWith("file:") -> Long.MAX_VALUE
                matchingStream != null -> maxOf(lastStreamExpiresAt, matchingStream.streamExpiresAt)
                streamUrl == lastStreamUrl -> lastStreamExpiresAt
                else -> 0L
            }
            val streamQuality = matchingStream
                ?.takeIf { it.streamExpiresAt >= lastStreamExpiresAt }
                ?.quality
                ?: lastStreamQuality
            lastStreamUrl = streamUrl
            lastStreamExpiresAt = streamExpiresAt
            lastStreamQuality = streamQuality
            json.encodeToString(
                PlaybackSnapshot(
                    track,
                    _queue.value,
                    position,
                    _queueReversed.value,
                    streamUrl,
                    streamExpiresAt,
                    streamQuality,
                    owner,
                    shuffleRounds,
                ),
            )
        }
    }
    override fun onCleared() {
        clearServiceRecovery()
        graph.playback.onError = null
        graph.playback.onMediaItemChanged = null
        super.onCleared()
    }
}
