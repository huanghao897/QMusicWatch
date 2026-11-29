package com.ronan.qmusicwatch.network

import android.content.Context
import com.ronan.qmusicwatch.login.MusicCookie
import com.ronan.qmusicwatch.model.*
import com.ronan.qmusicwatch.data.AppLog
import com.ronan.qmusicwatch.lyrics.QqQrcDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal fun normalizeHttpsUrl(value: String): String =
    preferDirectQMusicArtworkUrl(normalizeQqHttpsUrl(value))

private val invalidQqSongMids = setOf("null", "undefined", "nil")

internal fun isUsableQqSongMid(value: String): Boolean {
    val normalized = value.trim()
    return normalized.isNotEmpty() &&
        normalized.any { it != '0' } &&
        normalized.lowercase() !in invalidQqSongMids
}

private fun firstUsableQqSongMid(vararg values: String): String =
    values.asSequence().map(String::trim).firstOrNull(::isUsableQqSongMid).orEmpty()

internal class QqBusinessException(val businessCode: Int, message: String) : IllegalStateException(message)
internal class QqCredentialExpiredException(message: String) : IllegalStateException(message)
internal class QqCredentialRetryException : IllegalStateException("登录状态正在同步，请稍后重试")
internal class QqHttpException(
    val statusCode: Int,
    message: String,
    val retryAfterMs: Long = 0L,
) : IllegalStateException(message)
internal class QqResponseException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal fun isIdempotentQqReadMethod(method: String): Boolean =
    method.startsWith("Get") ||
        method.startsWith("CgiGet") ||
        method.startsWith("UrlGet") ||
        method.startsWith("DoSearch") ||
        method == "IsSongFanByMid" ||
        method == "uniform_get_Dissinfo" ||
        method.startsWith("get_") ||
        method.startsWith("query", ignoreCase = true) ||
        method == "vip_login_base"

internal fun isRecoverableQqReadFailure(error: Throwable): Boolean = when (error) {
    is QqResponseException -> true
    is QqCredentialRetryException -> true
    is QqHttpException -> error.statusCode == 429 || error.statusCode in 500..599
    is IOException -> true
    else -> false
}

internal fun qqReadRetryDelayMs(error: Throwable): Long = when (error) {
    is QqHttpException -> when (error.statusCode) {
        429 -> error.retryAfterMs.coerceIn(500L, 2_000L)
        else -> 350L
    }
    is QqResponseException -> 250L
    else -> 300L
}

internal fun isCurrentStreamGeneration(captured: Long, current: Long?): Boolean =
    current == captured

private fun requireCurrentStreamGeneration(captured: Long, current: Long?) {
    if (!isCurrentStreamGeneration(captured, current)) {
        throw CancellationException("stream request superseded")
    }
}

internal fun shouldProbePlaybackCredential(
    qualityIndex: Int,
    hasFallback: Boolean,
    allowRecovery: Boolean,
): Boolean = qualityIndex == 0 && !hasFallback && allowRecovery

internal data class QqCredentialRefreshRequest(
    val comm: JsonObject,
    val param: JsonObject,
)

internal fun qqCredentialRefreshRequest(
    musicId: String,
    musicKey: String,
    openId: String,
    accessToken: String,
    refreshToken: String,
    refreshKey: String,
    unionId: String,
    expiredAt: Long,
    guid: String,
    wid: String,
    deviceName: String,
): QqCredentialRefreshRequest {
    val numericMusicId = musicId.toLongOrNull()?.takeIf { it > 0L }
        ?: throw IllegalArgumentException("账号标识无效")
    require(musicKey.isNotBlank() && openId.isNotBlank() && accessToken.isNotBlank() && refreshToken.isNotBlank()) {
        "登录续期凭据不完整"
    }
    require(guid.isNotBlank() && wid.matches(Regex("\\d{1,20}")) && deviceName.isNotBlank()) {
        "登录设备标识无效"
    }
    val expiry = expiredAt.coerceAtLeast(0L)
    return QqCredentialRefreshRequest(
        param = objOf(
            "access_token" to accessToken,
            "appid" to 100497308,
            "deviceName" to deviceName,
            "deviceType" to "Windows",
            "expired_in" to expiry,
            "forceRefreshToken" to 0,
            "musicid" to numericMusicId,
            "musickey" to musicKey,
            "onlyNeedAccessToken" to 0,
            "openid" to openId,
            "refresh_key" to refreshKey,
            "refresh_token" to refreshToken,
        ),
        comm = objOf(
            "_channelid" to "0",
            "_os_version" to "6.2.9200-2",
            "authst" to musicKey,
            "ct" to "19",
            "cv" to "2192",
            "guid" to guid,
            "patch" to "118",
            "psrf_access_token_expiresAt" to expiry,
            "psrf_qqaccess_token" to accessToken,
            "psrf_qqopenid" to openId,
            "psrf_qqunionid" to unionId,
            "tmeAppID" to "qqmusic",
            "tmeLoginType" to 2,
            "uin" to musicId,
            "wid" to wid,
        ),
    )
}

private fun objOf(vararg entries: Pair<String, Any?>): JsonObject =
    buildJsonObject { entries.forEach { (key, value) -> put(key, jsonValue(value)) } }

private fun jsonValue(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    else -> JsonPrimitive(value.toString())
}

private const val LOGIN_USER_INFO_MODULE = "music.UserInfo.userInfoServer"
private const val LOGIN_CREDENTIAL_PROBE_METHOD = "GetLoginUserInfo"
private const val MAX_QQ_RESPONSE_BYTES = 4 * 1024 * 1024
private val passthroughCookieNames = listOf(
    "login_type", "tmeLoginMethod", "wxuin", "p_lskey", "euin",
    "wxopenid", "openid", "unionid", "access_token", "refresh_key",
    "refresh_token", "p_skey", "skey", "expired_at", "musickeyCreateTime",
    "keyExpiresIn",
)

internal fun shouldRefreshCredential(module: String, method: String, code: Int): Boolean =
    code in setOf(104400, 104401) ||
        (code == 1000 && module == LOGIN_USER_INFO_MODULE && method == LOGIN_CREDENTIAL_PROBE_METHOD)

private fun isLoginCredentialProbe(module: String, method: String): Boolean =
    module == LOGIN_USER_INFO_MODULE && method == LOGIN_CREDENTIAL_PROBE_METHOD

internal fun requiresNewQrLogin(error: Throwable): Boolean =
    error is QqCredentialExpiredException

internal fun requireSameQqAccount(expectedCookie: String, currentCookie: String?) {
    val expectedAccount = MusicCookie.accountId(expectedCookie)
    val currentAccount = currentCookie?.let(MusicCookie::accountId)
    if (expectedAccount == null || currentAccount != expectedAccount) {
        throw CancellationException("QQ Music session changed")
    }
}

internal fun parseQqQualityIds(item: JsonObject): List<String> =
    qqTrackQualityFiles(item).filterValues { it }.keys.toList().ifEmpty { listOf(QUALITY_STANDARD) }

internal fun qqStreamFileName(quality: String, mediaMid: String): String {
    require(mediaMid.isNotBlank()) { "歌曲缺少媒体标识" }
    val (prefix, extension) = when (normalizeQualityId(quality)) {
        QUALITY_SQ -> "F000" to "flac"
        QUALITY_HQ -> "M800" to "mp3"
        QUALITY_HI_RES -> throw IllegalArgumentException("Hi-Res 资源格式尚未完成兼容验证")
        else -> "M500" to "mp3"
    }
    return "$prefix$mediaMid.$extension"
}

internal data class QqStreamPath(val value: String, val sourceKey: String)

internal fun inferQqStreamQuality(path: String, sourceKey: String): String {
    val filename = path.substringBefore('?').substringBefore('#').substringAfterLast('/').uppercase()
    return when {
        filename.startsWith("F000") && filename.endsWith(".FLAC") -> QUALITY_SQ
        filename.startsWith("M800") && filename.endsWith(".MP3") -> QUALITY_HQ
        filename.startsWith("M500") && filename.endsWith(".MP3") -> QUALITY_STANDARD
        filename.startsWith("C400") && filename.endsWith(".M4A") -> QUALITY_LOW_BITRATE
        sourceKey == "opi128kurl" -> QUALITY_STANDARD
        sourceKey == "opi96kurl" -> QUALITY_LOW_BITRATE
        else -> QUALITY_UNVERIFIED
    }
}

internal fun higherQualityStream(current: StreamData?, candidate: StreamData): StreamData =
    if (current == null || qualityRank(candidate.quality) > qualityRank(current.quality)) candidate else current

private val systemLikedPlaylistTitles = setOf(
    "我喜欢", "我喜欢的音乐", "我喜欢的歌曲",
    "我喜歡", "我喜歡的音樂", "我喜歡的歌曲",
)

internal fun isSystemLikedPlaylist(value: MusicCollection): Boolean {
    val directoryId = value.directoryId.trim().toLongOrNull()
    if (directoryId == 201L) return true

    val normalizedTitle = value.title.filterNot(Char::isWhitespace)
    return value.owned == false && directoryId == 0L && normalizedTitle in systemLikedPlaylistTitles
}

private fun stableTrackArtwork(track: Track): Track {
    val current = preferDirectQMusicArtworkUrl(track.artworkUrl)
    val stable = current.ifBlank { qmusicSongArtworkUrl(track.id) }
    return if (stable == track.artworkUrl) track else track.copy(artworkUrl = stable)
}

internal fun normalizeLibraryData(value: LibraryData): LibraryData =
    value.copy(
        liked = value.liked.map(::stableTrackArtwork),
        playlists = deduplicatePlaylists(value.playlists.filterNot(::isSystemLikedPlaylist)),
    )

private fun playlistIdentityKey(value: MusicCollection): String? =
    value.directoryId.trim().takeIf(String::isNotBlank)?.let { "directory:${value.owned != false}:$it" }
        ?: value.id.trim().takeIf(String::isNotBlank)?.let { "id:$it" }

private fun deduplicatePlaylists(values: List<MusicCollection>): List<MusicCollection> {
    val seen = mutableSetOf<String>()
    return values.filter { value ->
        playlistIdentityKey(value)?.let(seen::add) ?: true
    }
}

internal fun mergeLibraryPlaylists(
    accountPlaylists: List<MusicCollection>,
    favoritePlaylists: List<MusicCollection>,
): List<MusicCollection> {
    val favorites = deduplicatePlaylists(favoritePlaylists.filterNot(::isSystemLikedPlaylist))
    val favoriteKeys = favorites.mapNotNullTo(mutableSetOf(), ::playlistIdentityKey)
    val account = deduplicatePlaylists(
        accountPlaylists.filterNot(::isSystemLikedPlaylist).filter { playlist ->
            playlistIdentityKey(playlist) !in favoriteKeys
        },
    )
    return account + favorites
}

internal fun parseAccountPlaylists(root: JsonElement): List<MusicCollection> {
    fun objects(value: JsonElement, ownedHint: Boolean? = null): Sequence<Pair<JsonObject, Boolean?>> = sequence {
        when (value) {
            is JsonObject -> {
                yield(value to ownedHint)
                value.forEach { (key, child) ->
                    val hint = when {
                        key.contains("collect", true) || key.contains("favorite", true) -> false
                        key.contains("create", true) || key.contains("playlist", true) -> true
                        else -> ownedHint
                    }
                    yieldAll(objects(child, hint))
                }
            }
            is JsonArray -> value.forEach { yieldAll(objects(it, ownedHint)) }
            else -> Unit
        }
    }
    fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
    fun JsonObject.number(vararg names: String) = names.firstNotNullOfOrNull {
        (this[it] as? JsonPrimitive)?.intOrNull?.takeIf { value -> value >= 0 }
    } ?: -1
    return objects(root).mapNotNull { (item, ownedHint) ->
        val dirId = item.text("dirId").ifBlank { item.text("dirid") }
        val id = item.text("tid").ifBlank { item.text("id") }.ifBlank { dirId }
        val title = item.text("dirName").ifBlank { item.text("title") }.ifBlank { item.text("name") }
        val owned = item.text("isOwn").ifBlank { item.text("is_self") }.toIntOrNull()?.let { it > 0 } ?: ownedHint
        if (dirId.isBlank() || id.isBlank() || title.isBlank()) null else MusicCollection(
            id, title, normalizeHttpsUrl(item.text("picUrl").ifBlank { item.text("picurl") }),
            item.number("songNum", "songnum", "song_count"), dirId, owned,
        )
    }.distinctBy { it.directoryId }.filterNot(::isSystemLikedPlaylist).toList()
}

internal fun parseFavoritePlaylists(root: JsonElement): List<MusicCollection> {
    fun objects(value: JsonElement): Sequence<JsonObject> = sequence {
        when (value) {
            is JsonObject -> { yield(value); value.values.forEach { yieldAll(objects(it)) } }
            is JsonArray -> value.forEach { yieldAll(objects(it)) }
            else -> Unit
        }
    }
    fun JsonObject.text(vararg names: String) = names.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.orEmpty()
    fun JsonObject.number(vararg names: String) = names.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.intOrNull } ?: -1
    return objects(root).mapNotNull { item ->
        val id = item.text("tid", "dissid", "id", "dirId", "dirid")
        val title = item.text("dissname", "dirName", "title", "name")
        val hasPlaylistShape = item.keys.any { it in setOf("tid", "dissid", "songNum", "songnum", "song_count") }
        if (!hasPlaylistShape || id.isBlank() || title.isBlank()) null else MusicCollection(
            id, title, normalizeHttpsUrl(item.text("picUrl", "picurl", "logo", "imgurl", "pic")),
            item.number("songNum", "songnum", "song_count", "total"),
            directoryId = item.text("dirId", "dirid").ifBlank { id }, owned = false,
        )
    }.distinctBy(MusicCollection::directoryId).filterNot(::isSystemLikedPlaylist).toList()
}

private data class MembershipEvidence(
    val enabled: Boolean?,
    val expiry: Long?,
    val label: String,
    val type: String,
    val rank: Int,
)

private val membershipStatusKeys = arrayOf(
    "isVip", "is_vip", "isSVip", "is_svip", "isSvip", "vip", "svip",
    "vipFlag", "vip_flag", "svipFlag", "svip_flag", "svip_status", "vipStatus",
    "HugeVip", "LMFlag",
)
private val membershipTypeKeys = arrayOf(
    "vip_type", "vipType", "viptype", "svip_type", "svipType",
    "music_vip_level", "green_vip_level", "luxury_vip_level", "super_vip_level",
)
private val membershipExpiryKeys = arrayOf(
    "HugeVipEnd", "LMEnd", "vipEndTime", "vip_end_time", "vip_endtime", "svipEndTime", "svip_end_time",
    "vipExpireTime", "vip_expire_time", "vipExpireDate", "vip_expire_date",
    "expireTime", "expire_time", "expireDate", "expire_date", "endTime", "end_time", "endDate",
    "expiry", "expiration", "expire",
)

private fun membershipBoolean(value: String): Boolean? = when (value.trim().lowercase()) {
    "1", "true", "yes", "on", "vip", "svip", "valid", "active" -> true
    "0", "false", "no", "off", "none", "invalid", "inactive" -> false
    else -> value.trim().toLongOrNull()?.let { it > 0 }
}

private fun membershipTypeFrom(rank: Int, path: String, label: String): String = when {
    rank >= 3 || path.contains("svip", true) || label.contains("超级") || label.contains("SVIP", true) -> "svip"
    rank == 2 || path.contains("green", true) || path.contains("luxury", true) || label.contains("绿钻") -> "green_diamond"
    rank == 1 || label.isNotBlank() -> "vip"
    else -> ""
}

private fun rankForMembership(path: String, label: String, typeCode: Int?, superFlag: Boolean): Int = when {
    superFlag || path.contains("svip", true) || label.contains("超级") || label.contains("SVIP", true) -> 3
    typeCode != null && typeCode >= 11 -> 3
    path.contains("green", true) || path.contains("luxury", true) || label.contains("绿钻") -> 2
    typeCode != null && typeCode >= 2 -> 2
    label.contains("会员") || label.contains("vip", true) || typeCode == 1 -> 1
    else -> 0
}

private fun avatarPreferenceScore(value: String): Int {
    val url = value.lowercase()
    return value.length + when {
        "thirdwx.qlogo.cn" in url || "wx.qlogo.cn" in url -> 2_000
        "qlogo.cn" in url -> 1_500
        "default" in url || "placeholder" in url -> -2_000
        else -> 0
    }
}

internal fun parseUserProfile(root: JsonElement): UserProfile? {
    fun objects(value: JsonElement, path: String = "root"): Sequence<Pair<String, JsonObject>> = sequence {
        when (value) {
            is JsonObject -> {
                yield(path to value)
                value.forEach { (key, child) -> yieldAll(objects(child, "$path.$key")) }
            }
            is JsonArray -> value.forEachIndexed { index, child -> yieldAll(objects(child, "$path[$index]")) }
            else -> Unit
        }
    }
    val all = objects(root).toList()
    fun JsonObject.value(vararg names: String) = names.firstNotNullOfOrNull { name -> (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
    fun JsonObject.values(vararg names: String): List<String> = names.mapNotNull { name ->
        (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    }
    val identity = all.firstOrNull { (_, item) -> item.value("nick", "nickname", "nickName", "userName") != null }?.second
    val name = identity?.value("nick", "nickname", "nickName", "userName").orEmpty()
    val avatarKeys = arrayOf(
        "logo", "logoUrl", "headurl", "headUrl", "headpic", "headPic", "head_pic", "headPicUrl",
        "headimgurl", "headImgUrl", "avatar", "avatarurl", "avatarUrl", "portrait",
    )
    val avatar = buildList {
        identity?.value(*avatarKeys)?.let(::add)
        all.mapNotNullTo(this) { (_, item) -> item.value(*avatarKeys) }
    }.asSequence().map(::normalizeHttpsUrl).filter(String::isNotBlank).maxByOrNull(::avatarPreferenceScore).orEmpty()
    val now = System.currentTimeMillis() / 1000
    val memberships = all.mapNotNull { (path, item) ->
        val rawStatuses = item.values(*membershipStatusKeys).mapNotNull(::membershipBoolean)
        val rawTypes = item.values(*membershipTypeKeys).mapNotNull { it.toIntOrNull() }
        val superFlag = item.values("isSVip", "is_svip", "isSvip", "svip", "HugeVip", "svipFlag", "svip_flag", "svip_status")
            .mapNotNull(::membershipBoolean).any { it }
        val labelRaw = item.value("vipName", "vip_name", "vipLevelName", "levelName", "svipName", "name", "title").orEmpty()
        val pathAndLabel = "$path $labelRaw"
        val expiry = item.values(*membershipExpiryKeys).mapNotNull(::profileEpoch).maxOrNull()
        val typeCode = rawTypes.maxOrNull()
        val rank = rankForMembership(path, labelRaw, typeCode, superFlag)
        val label = when {
            pathAndLabel.contains("听书", true) || pathAndLabel.contains("book", true) -> "听书会员"
            rank >= 3 -> "超级会员（SVIP）"
            pathAndLabel.contains("绿钻", true) || pathAndLabel.contains("green", true) || pathAndLabel.contains("luxury", true) || rank == 2 -> "豪华绿钻"
            labelRaw.contains("会员") || labelRaw.contains("vip", true) -> labelRaw
            else -> ""
        }
        val pathParts = path.lowercase().replace('[', '.').replace(']', '.').split('.')
        val songContext = pathParts.any { it in setOf("song", "track", "songinfo", "trackinfo", "songlist", "searchsong") }
        val pathMembership = path.contains("vip", true) || path.contains("member", true) ||
            path.contains("identity", true) || path.contains("userinfo", true)
        val rootMembership = path == "root" && (rawStatuses.isNotEmpty() || rawTypes.isNotEmpty() || expiry != null)
        val membershipPath = !songContext && (pathMembership || rootMembership)
        val hasMembershipSignal = membershipPath || (!songContext && (rawStatuses.isNotEmpty() || rawTypes.isNotEmpty() || expiry != null || label.isNotBlank()))
        if (!hasMembershipSignal) null else {
            val enabled = when {
                rawStatuses.any { it } -> true
                rawStatuses.any { !it } -> false
                rawTypes.any { it > 0 } -> true
                rawTypes.isNotEmpty() -> false
                else -> null
            }
            MembershipEvidence(enabled, expiry, label, membershipTypeFrom(rank, path, label), rank)
        }
    }
    val active = memberships.filter { evidence ->
        when {
            evidence.enabled == true -> evidence.expiry == null || evidence.expiry > now
            evidence.enabled == false -> false
            else -> evidence.expiry?.let { it > now } == true
        }
    }.maxWithOrNull(compareBy<MembershipEvidence> { it.rank }.thenBy { it.expiry ?: 0L })
    val known = memberships.maxWithOrNull(compareBy<MembershipEvidence> { it.rank }.thenBy { it.expiry ?: 0L })
    val expire = active?.expiry ?: memberships.mapNotNull(MembershipEvidence::expiry).maxOrNull()
    val isVip = when {
        active != null -> true
        memberships.isNotEmpty() -> false
        else -> null
    }
    val chosen = active ?: known
    val vipName = chosen?.label.orEmpty().ifBlank { if (active != null) "QQ 音乐会员" else "" }
    val provisional = UserProfile(
        displayName = name, avatarUrl = avatar, isVip = isVip, vipExpireAt = expire, vipName = vipName,
        vipType = chosen?.type.orEmpty(), vipLevel = chosen?.rank ?: 0,
    )
    return provisional.copy(qualityEntitlements = profileQualityOptions(provisional, now * 1_000L))
        .takeIf { it.displayName.isNotBlank() || it.avatarUrl.isNotBlank() || it.isVip != null || it.vipExpireAt != null }
}

private fun membershipRank(name: String): Int = when {
    name.contains("SVIP", true) || name.contains("\u8d85\u7ea7") -> 3
    name.contains("\u7eff\u94bb") -> 2
    name.contains("\u4f1a\u5458") || name.isNotBlank() -> 1
    else -> 0
}

/**
 * QQ Music has returned this value as seconds, milliseconds, compact dates,
 * and both local/ISO date strings over time. Keep the conversion in one place
 * and reject counters such as `userinfo.expire=9`.
 */
internal fun profileEpoch(value: String): Long? {
    val text = value.trim()
    if (text.isBlank()) return null

    fun parse(pattern: String, input: String, timezone: java.util.TimeZone = java.util.TimeZone.getDefault()): Long? {
        val format = java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply {
            isLenient = false
            timeZone = timezone
        }
        val position = java.text.ParsePosition(0)
        val parsed = format.parse(input, position) ?: return null
        return parsed.time.div(1_000L).takeIf { position.index == input.length && it >= 946_684_800L }
    }

    // Compact calendar values need to be checked before treating them as an epoch.
    if (text.length == 14 && text.startsWith("20") && text.all(Char::isDigit)) {
        parse("yyyyMMddHHmmss", text)?.let { return it }
    }
    if (text.length == 8 && text.startsWith("20") && text.all(Char::isDigit)) {
        parse("yyyyMMdd", text)?.let { return it }
    }

    text.toLongOrNull()?.let { raw ->
        val seconds = when {
            raw >= 100_000_000_000_000_000L -> raw / 1_000_000_000L
            raw >= 100_000_000_000_000L -> raw / 1_000_000L
            raw >= 100_000_000_000L -> raw / 1_000L
            else -> raw
        }
        if (seconds >= 946_684_800L) return seconds
    }

    // Keep timestamp precision while retaining the device-local interpretation
    // for date-only values.
    val normalizedFraction = Regex("(\\.\\d{3})\\d+").replace(text) { it.value.take(4) }
    val timezonePatterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd HH:mm:ss.SSSXXX", "yyyy-MM-dd HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSX", "yyyy-MM-dd'T'HH:mm:ssX",
    )
    timezonePatterns.firstNotNullOfOrNull { pattern -> parse(pattern, normalizedFraction) }?.let { return it }
    listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSS", "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd HH:mm:ss.SSS", "yyyy-MM-dd HH:mm:ss",
        "yyyy/MM/dd HH:mm:ss.SSS", "yyyy/MM/dd HH:mm:ss",
        "yyyy-MM-dd", "yyyy/MM/dd",
    ).firstNotNullOfOrNull { pattern -> parse(pattern, normalizedFraction) }?.let { return it }
    return null
}

internal fun mergeUserProfiles(values: List<UserProfile>): UserProfile? {
    if (values.isEmpty()) return null
    val nowMillis = System.currentTimeMillis()
    val normalized = values.map(::normalizeUserProfile)
    val active = normalized.filter { it.isVipActive(nowMillis) }
        .maxWithOrNull(compareBy<UserProfile> { maxOf(it.vipLevel, membershipRank(it.vipName)) }.thenBy { it.vipExpireAt ?: 0L })
    val known = normalized.maxWithOrNull(compareBy<UserProfile> { maxOf(it.vipLevel, membershipRank(it.vipName)) }.thenBy { it.vipExpireAt ?: 0L })
    val hasMembershipSignal = normalized.any { it.isVip != null || it.vipExpireAt != null || it.vipName.isNotBlank() }
    val isVip = when {
        active != null -> true
        hasMembershipSignal -> false
        else -> null
    }
    val expire = active?.vipExpireAt ?: normalized.mapNotNull(UserProfile::vipExpireAt).maxOrNull()
    val chosen = active ?: known
    val merged = UserProfile(
        displayName = normalized.firstNotNullOfOrNull { it.displayName.takeIf(String::isNotBlank) }.orEmpty(),
        avatarUrl = normalized.map(UserProfile::avatarUrl).filter(String::isNotBlank).maxByOrNull(::avatarPreferenceScore).orEmpty(),
        isVip = isVip,
        vipExpireAt = expire,
        vipName = chosen?.vipName.orEmpty(),
        vipType = chosen?.vipType.orEmpty(),
        vipLevel = chosen?.vipLevel ?: 0,
    )
    return merged.copy(qualityEntitlements = profileQualityOptions(merged, nowMillis))
}

internal fun isVersionNewer(latest: String, current: String): Boolean {
    fun parts(value: String) = value.trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    val left = parts(latest); val right = parts(current)
    return (0 until maxOf(left.size, right.size)).firstNotNullOfOrNull { index ->
        val difference = left.getOrElse(index) { 0 }.compareTo(right.getOrElse(index) { 0 })
        difference.takeIf { it != 0 }
    }?.let { it > 0 } ?: false
}

internal fun parseGitHubRelease(root: JsonObject, currentVersion: String): ReleaseInfo {
    val tag = root["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val notes = root["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val assets = root["assets"] as? JsonArray ?: JsonArray(emptyList())
    val apk = assets.mapNotNull { it as? JsonObject }.firstOrNull { asset ->
        asset["name"]?.jsonPrimitive?.contentOrNull?.endsWith(".apk", true) == true
    }
    val apkUrl = apk?.get("browser_download_url")?.jsonPrimitive?.contentOrNull.orEmpty()
        .takeIf { it.startsWith("https://github.com/huanghao897/QMusicWatch/releases/download/") }.orEmpty()
    val digest = apk?.get("digest")?.jsonPrimitive?.contentOrNull.orEmpty().removePrefix("sha256:")
    val bodyDigest = Regex("(?i)sha-?256\\s*[:=]\\s*([a-f0-9]{64})").find(notes)?.groupValues?.getOrNull(1).orEmpty()
    return ReleaseInfo(
        tag = tag, title = root["name"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { tag }, notes = notes,
        pageUrl = root["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty().takeIf { it.startsWith("https://github.com/huanghao897/QMusicWatch/releases/") }.orEmpty(),
        apkUrl = apkUrl, sha256 = digest.takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) } ?: bodyDigest,
        newer = isVersionNewer(tag, currentVersion),
    )
}

private fun parseSearchTrackItem(item: JsonObject): Track? {
    fun text(name: String) = (item[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
    fun number(name: String) = (item[name] as? JsonPrimitive)?.longOrNull ?: 0
    val file = item["file"] as? JsonObject ?: JsonObject(emptyMap())
    fun fileText(name: String) = (file[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val mid = firstUsableQqSongMid(text("songmid"), text("mid"), text("song_mid"))
    val title = text("songname").ifBlank { text("title") }.ifBlank { text("name") }
    if (!isUsableQqSongMid(mid) || title.isBlank()) return null
    val pay = item["pay"] as? JsonObject ?: JsonObject(emptyMap())
    fun pay(name: String) = (pay[name] as? JsonPrimitive)?.intOrNull ?: 0
    val album = item["album"] as? JsonObject ?: JsonObject(emptyMap())
    val albumMid = text("albummid").ifBlank { (album["mid"] as? JsonPrimitive)?.contentOrNull.orEmpty() }
    val albumName = text("albumname").ifBlank { (album["title"] as? JsonPrimitive)?.contentOrNull.orEmpty() }.ifBlank { (album["name"] as? JsonPrimitive)?.contentOrNull.orEmpty() }
    return Track(mid, title, (item["singer"] as? JsonArray).orEmpty().mapNotNull { ((it as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull }, albumName, qmusicAlbumArtworkUrl(albumMid).ifBlank { qmusicSongArtworkUrl(mid) }, true, parseQqQualityIds(item), numericId = number("songid").takeIf { it > 0 } ?: number("id"), mediaMid = fileText("media_mid"), songType = number("type").toInt(), requiresVip = text("isonly") == "1" || pay("payplay") != 0 || pay("pay_play") != 0)
}

internal fun parseSearchTrack(item: JsonObject): Track? =
    parseSearchTrackItem(item)
        ?: listOf("track", "track_info", "songInfo", "musicData").firstNotNullOfOrNull { key ->
            (item[key] as? JsonObject)?.let(::parseSearchTrackItem)
        }
        ?: (item["grp"] as? JsonArray)
        .orEmpty()
        .firstNotNullOfOrNull { (it as? JsonObject)?.let(::parseSearchTrackItem) }

internal fun playlistDirectoryNumber(value: String): Long =
    value.toLongOrNull()?.takeIf { it > 0 } ?: throw IllegalArgumentException("歌单目录标识无效")

internal data class QqPlaylistTrackWrite(
    val module: String,
    val method: String,
    val param: JsonObject,
)

internal data class QqPlaylistDetailIdentity(
    val dissId: Long,
    val directoryId: Long,
)

internal fun qqPlaylistDetailIdentity(collection: MusicCollection): QqPlaylistDetailIdentity {
    val directoryId = collection.directoryId.toLongOrNull()?.takeIf { it > 0 } ?: 0
    val dissId = collection.id.toLongOrNull()?.takeIf { it > 0 } ?: 0
    return if (collection.owned == true && directoryId > 0) {
        QqPlaylistDetailIdentity(dissId = 0, directoryId = directoryId)
    } else {
        QqPlaylistDetailIdentity(dissId = dissId, directoryId = 0)
    }
}

internal fun qqPlaylistTrackWrite(
    directoryId: Long,
    track: Track,
    add: Boolean,
): QqPlaylistTrackWrite {
    require(directoryId > 0) { "歌单目录标识无效" }
    require(track.numericId > 0) { "歌曲数字标识无效" }
    return QqPlaylistTrackWrite(
        module = "music.musicasset.PlaylistDetailWrite",
        method = if (add) "AddSonglist" else "DelSonglist",
        param = buildJsonObject {
            put("dirId", directoryId)
            put("tid", 0)
            put("bFmtUtf8", true)
            putJsonArray("v_songInfo") {
                addJsonObject {
                    put("songId", track.numericId)
                    put("songType", track.songType)
                }
            }
        },
    )
}

internal fun qqFavoriteTrackWrite(track: Track, liked: Boolean): QqPlaylistTrackWrite {
    val songMid = track.id.trim()
    require(isUsableQqSongMid(songMid)) { "歌曲 MID 无效" }
    require(track.numericId > 0) { "歌曲数字标识无效" }
    return QqPlaylistTrackWrite(
        module = "music.musicasset.SongFavWrite",
        method = if (liked) "AddSongFav" else "DeleteSongFav",
        param = buildJsonObject {
            put("v_songMid", songMid)
            put("v_songId", track.numericId.toString())
        },
    )
}

internal fun qqFavoritePlaylistFallback(track: Track, liked: Boolean): QqPlaylistTrackWrite =
    qqPlaylistTrackWrite(201L, track.copy(songType = 0), liked)

internal fun qqFavoriteComm(accountId: String): JsonObject = buildJsonObject {
    require(accountId.matches(Regex("\\d{1,24}"))) { "账号标识无效" }
    put("ct", 19)
    put("cv", 1845)
    put("uin", accountId)
}

internal fun qqWriteBusinessCode(data: JsonObject): Int? {
    val value = data["retCode"] ?: data["retcode"] ?: return null
    return (value as? JsonPrimitive)?.intOrNull ?: throw QqResponseException("QQ 音乐返回的修改结果无效")
}

internal fun requirePlaylistWriteAccepted(data: JsonObject, directory: Long? = null) {
    val code = qqWriteBusinessCode(data) ?: throw QqResponseException("QQ 音乐未确认修改，请刷新歌单查看")
    if (code != 0) throw QqBusinessException(code, "QQ 音乐没有保存这次修改 ($code)")
    val echoedId = (data["result"] as? JsonObject)?.get("dirId")
    if (directory != null && echoedId != null && (echoedId as? JsonPrimitive)?.longOrNull !in setOf(0L, directory)) {
        throw QqResponseException("QQ 音乐未确认目标歌单，请刷新查看")
    }
}

internal fun qqMusicuPayload(
    comm: JsonObject,
    module: String,
    method: String,
    param: JsonObject,
    requestKey: String = "req_0",
): JsonObject = buildJsonObject {
    put("comm", comm)
    putJsonObject(requestKey) {
        put("module", module)
        put("method", method)
        put("param", param)
    }
}

/**
 * QQ Music client. Post-login requests go from the watch directly to official
 * QQ Music hosts. The Ronan server is used only by ControlPlaneClient and QR login.
 */
class ApiClient(
    context: Context,
    private val cookie: () -> String?,
    /** Persists a refreshed cookie; returns false when persistence did not happen. */
    private val updateCookie: (staleCookie: String, refreshedCookie: String) -> Boolean = { _, _ -> false },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient.Builder()
        .callTimeout(18, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val prefs = context.getSharedPreferences("qq_direct_api", Context.MODE_PRIVATE)
    private val random = SecureRandom()
    private val credentialRefreshLock = Mutex()
    private data class CachedStream(val data: StreamData, val generation: Long)
    private val streamCache = ConcurrentHashMap<String, CachedStream>()
    private val streamGenerations = ConcurrentHashMap<String, Long>()
    @Volatile private var verifiedCredentialCookie = ""
    @Volatile private var credentialVerifiedUntil = 0L
    @Volatile private var recentlyRefreshedCookie = ""
    @Volatile private var recentlyRefreshedAt = 0L
    private var lastProactiveAttemptCookie = ""
    private var lastProactiveAttemptAt = 0L

    private val guid = saved("guid") { (random.nextLong().ushr(1) % 10_000_000_000L).toString() }
    private val refreshWid = saved("refresh_wid") { random.nextLong().ushr(1).toString() }
    private val refreshDeviceName = saved("refresh_device_name") {
        "QMusicWatch-${random.nextLong().ushr(1).toString(16).takeLast(8).uppercase()}"
    }

    suspend fun refreshCredential(provider: String): Boolean = withContext(Dispatchers.IO) {
        require(provider in setOf("qq", "wechat")) { "不支持的登录方式" }
        val staleCookie = cookie().orEmpty()
        if (staleCookie.isBlank()) return@withContext false
        refreshCredentialBlocking(staleCookie, provider)
    }

    internal suspend fun renewCredentialIfNeeded(provider: String): Boolean = withContext(Dispatchers.IO) {
        val stale = cookie()?.takeIf(String::isNotBlank) ?: return@withContext false
        try {
            refreshCredentialBlocking(stale, MusicCookie.provider(stale, provider), proactive = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.write("AUTH", "background renewal unavailable ${error.javaClass.simpleName}")
            false
        }
    }

    suspend fun home(): HomeData = withContext(Dispatchers.IO) {
        val session = cookie().orEmpty()
        if (session.isBlank()) {
            val data = post(webComm(), "newsong.NewSongServer", "get_new_song_info", obj("type" to 5), requestCookie = null)
            requireQqDataSuccess(data, "新歌推荐")
            val songs = findTracks(data).ifEmpty { throw QqResponseException("QQ 音乐暂未返回新歌推荐") }
            HomeData(songs, emptyList())
        } else {
            val data = post(
                playbackComm(android = true), "music.srfDissInfo.aiDissInfo", "uniform_get_Dissinfo",
                obj("dirid" to 202, "optype" to 3, "tag" to 1, "userinfo" to 0, "pic_dpi" to 300),
                requestCookie = session, normalizeRequestCookie = true,
            )
            HomeData(parseDailySongs(data), emptyList(), personalized = true)
        }
    }

    suspend fun searchTracks(query: String, cursor: String? = null): PagedTracks = withContext(Dispatchers.IO) {
        searchPage(query, QqSearchKind.Track, cursor, ::parseSearchTrack).let { (items, next) ->
            PagedTracks(items.distinctBy(Track::id), next)
        }
    }

    suspend fun searchCollections(type: String, query: String, cursor: String? = null): PagedCollections = withContext(Dispatchers.IO) {
        val kind = when (type) {
            "artist" -> QqSearchKind.Artist
            "album" -> QqSearchKind.Album
            "playlist" -> QqSearchKind.Playlist
            else -> throw IllegalArgumentException("不支持的搜索类型")
        }
        searchPage(query, kind, cursor) { parseQqSearchCollection(kind, it) }.let { (items, next) ->
            PagedCollections(items.distinctBy(MusicCollection::id), next)
        }
    }

    private suspend fun <T : Any> searchPage(
        query: String,
        kind: QqSearchKind,
        cursor: String?,
        parse: (JsonObject) -> T?,
    ): Pair<List<T>, String?> {
        require(query.isNotBlank() && query.length <= 100) { "搜索内容无效" }
        suspend fun fetch(position: QqSearchCursor): Pair<List<T>, String?> {
            val page = position.page
            val data = when (position.source) {
                QqSearchSource.Web -> webSearch(query, page, if (kind == QqSearchKind.Album) 8 else 0)
                QqSearchSource.Desktop -> api(
                    "music.search.SearchCgiService", "DoSearchForQQMusicDesktop",
                    obj("remoteplace" to "txt.yqq.center", "search_type" to kind.code, "query" to query,
                        "page_num" to page, "num_per_page" to QQ_SEARCH_PAGE_SIZE, "grp" to 1),
                )
                QqSearchSource.Lite -> {
                    val session = cookie().orEmpty()
                    val anonymous = session.isBlank()
                    val comm = if (anonymous) obj("ct" to 11, "cv" to "1003006", "v" to "1003006",
                        "tmeAppID" to "qqmusiclight", "nettype" to "NETWORK_WIFI", "udid" to "0", "uid" to "0")
                    else playbackComm(android = true)
                    post(
                        comm, "music.search.SearchCgiService", "DoSearchForQQMusicLite",
                        obj("search_id" to (100_000_000_000_000_000L + random.nextLong().ushr(1) % 900_000_000_000_000_000L).toString(),
                            "remoteplace" to "search.android.keyboard", "query" to query,
                            "search_type" to if (anonymous && kind == QqSearchKind.Track) 7 else kind.code,
                            "num_per_page" to QQ_SEARCH_PAGE_SIZE, "page_num" to page,
                            "highlight" to 0, "nqc_flag" to 0, "page_id" to 1, "grp" to 1),
                        requestCookie = session.takeIf(String::isNotBlank), normalizeRequestCookie = !anonymous,
                    )
                }
            }
            val result = parseQqSearchPage(data, kind, position)
            val items = result.items.mapNotNull { (it as? JsonObject)?.let(parse) }
            if (result.items.isNotEmpty() && items.isEmpty()) {
                throw QqResponseException("QQ 音乐搜索条目无法识别，请重试")
            }
            return items to result.nextCursor
        }
        // Once the first page chooses a source, later pages must stay on it.
        if (cursor != null) return fetch(QqSearchCursor.decode(cursor))
        if (query.length <= 60) try {
            return fetch(QqSearchCursor(QqSearchSource.Lite, 1))
        } catch (error: Exception) {
            if (error !is QqResponseException && error !is QqBusinessException) throw error
            AppLog.write("SEARCH", "lite unavailable ${error.javaClass.simpleName}; using compatibility search")
        }
        val fallback = if (kind == QqSearchKind.Track || kind == QqSearchKind.Album) QqSearchSource.Web else QqSearchSource.Desktop
        return fetch(QqSearchCursor(fallback, 1))
    }

    suspend fun lyrics(id: String): LyricsData = withContext(Dispatchers.IO) {
        coroutineScope {
            val textTask = async {
                webApi(
                    "music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo",
                    obj("songMid" to id, "crypt" to 0, "qrc" to 0, "qrc_t" to 0, "trans" to 1, "trans_t" to 0, "roma" to 0, "roma_t" to 0, "type" to 1, "ct" to 24, "cv" to 4_747_474),
                )
            }
            val qrcTask = async {
                runCatching {
                    webApi(
                        "music.musichallSong.PlayLyricInfo", "GetPlayLyricInfo",
                        obj("songMid" to id, "crypt" to 1, "qrc" to 1, "qrc_t" to 0, "trans" to 0, "trans_t" to 0, "roma" to 0, "roma_t" to 0, "type" to 1, "ct" to 24, "cv" to 4_747_474),
                        callTimeoutMs = 2_500,
                    ).string("lyric").takeIf { it.isNotBlank() }?.let(QqQrcDecoder::decode)
                }.onFailure {
                    AppLog.write("LYRICS", "qrc ${it.javaClass.simpleName}:${it.message.orEmpty()}")
                }.getOrNull()
            }
            val data = textTask.await()
            val qrc = qrcTask.await()
            LyricsData(
                decodeText(data.string("lyric")),
                decodeText(data.string("trans")).ifBlank { null },
                qrc,
            )
        }
    }

    suspend fun stream(track: Track, quality: String): StreamData =
        stream(track, quality, allowCredentialRecovery = true, allowCached = true)

    fun invalidateStream(trackId: String) {
        val account = accountId()
        val scopeKey = "$account:$trackId"
        streamGenerations.merge(scopeKey, 1L, Long::plus)
        streamCache.keys.removeIf { key ->
            key.startsWith("$scopeKey:")
        }
        AppLog.write("STREAM", "cache-invalidated track=$trackId")
    }

    suspend fun refreshStream(track: Track, quality: String): StreamData {
        invalidateStream(track.id)
        return stream(track, quality, allowCredentialRecovery = true, allowCached = false)
    }

    private suspend fun stream(
        track: Track,
        quality: String,
        allowCredentialRecovery: Boolean,
        allowCached: Boolean,
    ): StreamData = withContext(Dispatchers.IO) {
        if (!isUsableQqSongMid(track.id)) {
            AppLog.write("STREAM", "blocked invalid track id")
            error("歌曲信息已失效，请重新搜索后播放")
        }
        requireLogin()
        val preferred = normalizeQualityId(quality)
        val scopeKey = "${accountId()}:${track.id}"
        val generation = streamGenerations.getOrPut(scopeKey) { 0L }
        val cacheKey = "$scopeKey:$preferred"
        streamCache[cacheKey]?.takeIf {
            allowCached &&
                it.generation == generation &&
                it.data.expiresAt > System.currentTimeMillis() + 30_000L &&
                trustedQMusicMediaUrl(it.data.url).isNotBlank()
        }?.data?.let {
            AppLog.write("STREAM", "cache-hit track=${track.id} quality=${it.quality}")
            return@withContext it
        }
        AppLog.write("STREAM", "request track=${track.id} preferred=$preferred vip=${track.requiresVip}")
        val complete = if (track.mediaMid.isBlank()) trackDetail(track.id) else track
        val qualities = qualityFallbackOrder(preferred)
        var firstFailure: Throwable? = null
        var receivedResponse = false
        var bestFallback: StreamData? = null
        qualities.forEachIndexed { qualityIndex, requested ->
            val filename = qqStreamFileName(requested, complete.mediaMid)
            val param = obj(
                "uin" to accountId(), "filename" to listOf(filename), "guid" to guid,
                "songmid" to listOf(complete.id), "songtype" to listOf(complete.songType),
                "loginflag" to 1, "platform" to "20", "ctx" to 0
            )
            listOf(
                Triple(playbackComm(android = false), "vkey.GetVkeyServer", "CgiGetVkey"),
                Triple(playbackComm(android = true), "music.vkey.GetVkey", "UrlGetVkey"),
            ).forEach attempt@{ (comm, module, method) ->
                val data = try {
                    post(comm, module, method, param, tolerateBusinessError = true)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    if (requiresNewQrLogin(error)) throw error
                    if (firstFailure == null) firstFailure = error
                    AppLog.write("STREAM", "attempt=$module failed ${error.javaClass.simpleName}:${error.message.orEmpty()}")
                    return@attempt
                }
                receivedResponse = true
                val path = streamPath(data) ?: return@attempt
                if (path.value.isNotBlank()) {
                    val bases = walkObjects(data).flatMap { item ->
                        (item["sip"] as? JsonArray).orEmpty().asSequence()
                    }.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        .filter(String::isNotBlank)
                        .distinct()
                        .toList()
                    val url = resolveQqStreamUrl(path.value, bases)
                    if (url.isBlank()) error("音乐服务器返回了不受信任的播放地址")
                    val actual = inferQqStreamQuality(path.value, path.sourceKey)
                    val stream = StreamData(url, actual, System.currentTimeMillis() + data.long("expiration", 3600) * 1000)
                    AppLog.write("STREAM", "issued requested=$requested actual=$actual via=$module")
                    bestFallback = higherQualityStream(bestFallback, stream)
                    if (actual == requested) {
                        // A superseded request must not return an old address to
                        // a caller that is already switching tracks/quality.
                        requireCurrentStreamGeneration(generation, streamGenerations[scopeKey])
                        cacheStream(cacheKey, scopeKey, generation, bestFallback!!)
                        return@withContext bestFallback!!
                    }
                }
            }
            if (shouldProbePlaybackCredential(qualityIndex, bestFallback != null, allowCredentialRecovery)) {
                val refreshed = try {
                    probePlaybackCredential()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    if (!isRecoverableQqReadFailure(error)) throw error
                    AppLog.write("AUTH", "playback credential probe unavailable ${error.javaClass.simpleName}; continue quality fallback")
                    false
                }
                if (refreshed) {
                    AppLog.write("STREAM", "credential refreshed; retry track=${track.id}")
                    return@withContext stream(
                        track,
                        quality,
                        allowCredentialRecovery = false,
                        allowCached = allowCached,
                    )
                }
            }
        }
        bestFallback?.let {
            requireCurrentStreamGeneration(generation, streamGenerations[scopeKey])
            cacheStream(cacheKey, scopeKey, generation, it)
            return@withContext it
        }
        if (!receivedResponse) firstFailure?.let { throw it }
        AppLog.write("STREAM", "no-url track=${track.id} vip=${complete.requiresVip}")
        error(if (complete.requiresVip) "这首歌需要 VIP 或购买" else "QQ 音乐未提供播放地址，可能存在版权、地区或账号权益限制")
    }

    private fun cacheStream(
        cacheKey: String,
        scopeKey: String,
        generation: Long,
        stream: StreamData,
    ) {
        if (streamGenerations[scopeKey] == generation) {
            streamCache[cacheKey] = CachedStream(stream, generation)
        }
    }

    internal suspend fun createdPlaylists(): List<MusicCollection> = withContext(Dispatchers.IO) {
        requireLogin()
        val data = api("music.musicasset.PlaylistBaseRead", "GetPlaylistByUin", obj("uin" to accountId()))
        requireQqDataSuccess(data, "自建歌单")
        val rows = data["v_playlist"] as? JsonArray ?: throw QqResponseException("QQ 音乐未返回自建歌单列表")
        val rowsWithDirectory = rows.filterIsInstance<JsonObject>().filter { item ->
            (item.string("dirId").ifBlank { item.string("dirid") }.toLongOrNull() ?: 0) > 0
        }
        if (rowsWithDirectory.size != rows.size || data["bFinish"]?.let {
                (it as? JsonPrimitive)?.let { value -> value.booleanOrNull ?: value.intOrNull?.let { number -> number != 0 } }
            } == false) throw QqResponseException("QQ 音乐未完整返回自建歌单")
        parseAccountPlaylists(data).filter { it.owned == true }
    }

    internal suspend fun likedTracks(): List<Track> = withContext(Dispatchers.IO) {
        requireLogin()
        val session = cookie().orEmpty()
        collectQqTrackPages(fetchPage = { offset, size ->
            requireCurrentCredentialAccount(session)
            val data = api(
                "music.srfDissInfo.DissInfo", "CgiGetDiss",
                obj(
                    "disstid" to 0, "dirid" to 201, "tag" to true,
                    "song_begin" to offset, "song_num" to size,
                    "userinfo" to true, "orderlist" to true,
                    "enc_host_uin" to cookieValue("euin").orEmpty(),
                ),
            )
            requireCurrentCredentialAccount(session)
            requireQqDataSuccess(data, "我喜欢")
            data
        }, parseTracks = ::findTracks)
    }

    internal suspend fun favoritePlaylists(): List<MusicCollection> = withContext(Dispatchers.IO) {
        requireLogin()
        val session = cookie().orEmpty()
        val encryptedUin = cookieValue("euin").orEmpty()
        suspend fun legacyFavorites(): List<MusicCollection> {
            requireCurrentCredentialAccount(session)
            val data = api(
                "music.musicasset.PlaylistFavRead", "GetPlaylistFavInfo",
                obj("uin" to accountId()),
            )
            val page = parseQqPlaylistPage(data)
            if (page.hasMore == true || (page.total ?: 0) > page.items.size) {
                throw QqResponseException("QQ 音乐未完整返回收藏歌单")
            }
            return parseFavoritePlaylists(page.items)
        }
        if (encryptedUin.isBlank()) return@withContext legacyFavorites()

        var requestedOffset = 0
        try {
            collectQqPlaylistPages { offset, size ->
                requireCurrentCredentialAccount(session)
                requestedOffset = offset
                api(
                    "music.musicasset.PlaylistFavRead", "CgiGetPlaylistFavInfo",
                    obj("uin" to encryptedUin, "offset" to offset, "size" to size),
                )
            }
        } catch (error: QqBusinessException) {
            if (requestedOffset != 0 || error.businessCode != 80050) throw error
            AppLog.write("LIBRARY", "favorite playlists compatibility=unpaged")
            legacyFavorites()
        }
    }

    suspend fun profile(): UserProfile = withContext(Dispatchers.IO) {
        requireLogin()
        val id = accountId()
        val roots = coroutineScope {
            val profileTasks = listOf("GetLoginUserInfo", "GetUserInfo").map { method ->
                async {
                    runCatching {
                        api(
                            "music.UserInfo.userInfoServer",
                            method,
                            obj("user_uin" to id, "login_uin" to id, "uin" to id),
                        )
                    }.getOrNull()?.also { data ->
                        AppLog.write("PROFILE", "$method keys=${data.keys.joinToString(",").take(300)}")
                    }
                }
            }
            val vipTask = async {
                runCatching {
                    api("VipLogin.VipLoginInter", "vip_login_base", obj())
                }.getOrNull()?.let { data ->
                    AppLog.write("PROFILE", "vip_login_base keys=${data.keys.joinToString(",").take(300)}")
                    buildJsonObject { put("vip_response", data) }
                }
            }
            val legacyTask = async { runCatching { legacyProfile() }.getOrNull() }
            (profileTasks + listOf(vipTask, legacyTask)).awaitAll().filterNotNull()
        }
        mergeUserProfiles(roots.mapNotNull(::parseUserProfile)) ?: error("QQ 音乐未返回账号资料")
    }

    suspend fun latestRelease(currentVersion: String): ReleaseInfo = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("https://api.github.com/repos/huanghao897/QMusicWatch/releases/latest")
            .header("Accept", "application/vnd.github+json").header("User-Agent", "QMusicWatch/$currentVersion").build()
        http.newCall(request).execute().use { response ->
            if (response.code == 404) return@withContext ReleaseInfo(
                tag = currentVersion, title = "暂无正式发布版本", notes = "当前仓库尚未创建 GitHub Release。",
                pageUrl = "https://github.com/huanghao897/QMusicWatch/releases", newer = false,
            )
            if (!response.isSuccessful) error("GitHub Release 检查失败 ${response.code}")
            parseGitHubRelease(json.parseToJsonElement(response.body?.string().orEmpty()).jsonObject, currentVersion)
        }
    }

    suspend fun recent(): List<Track> = withContext(Dispatchers.IO) {
        requireLogin()
        val data = post(playbackComm(android = true), "music.musicasset.PlayRecentlyRead", "GetPlayRecentlyInfo",
            obj("type" to 2, "updateTime" to 0), normalizeRequestCookie = true)
        parseCloudRecent(data)
    }

    suspend fun diagnose(): String = withContext(Dispatchers.IO) {
        requireLogin()
        val playlists = createdPlaylists()
        val track = home().daily.firstOrNull { !it.requiresVip && it.playable }
            ?: error("没有找到可用于播放诊断的免费歌曲")
        val stream = stream(track, QUALITY_STANDARD)
        val request = Request.Builder().url(stream.url)
            .withQqMusicMediaHeaders()
            .header("Range", "bytes=0-0").build()
        http.newCall(request).execute().use { response ->
            AppLog.write("DIAG", "cdn status=${response.code}")
            if (response.code !in listOf(200, 206)) error("播放 CDN 响应 ${response.code}")
            "登录有效 · ${playlists.size} 个自建歌单 · 播放 CDN ${response.code}"
        }
    }

    suspend fun like(track: Track, liked: Boolean): Ack {
        val sessionCookie = cookie()?.takeIf(String::isNotBlank) ?: error("请先扫码登录")
        return withContext(Dispatchers.IO) { writeLike(track, liked, sessionCookie) }
    }

    private suspend fun writeLike(track: Track, liked: Boolean, sessionCookie: String): Ack {
        requireCurrentCredentialAccount(sessionCookie)
        val complete = if (track.numericId > 0) track else trackDetail(track.id)
        if (complete.numericId <= 0) error("QQ 音乐未返回歌曲数字标识，无法修改喜欢状态")
        val primary = qqFavoriteTrackWrite(complete, liked)
        try {
            val current = cookie().orEmpty()
            requireSameQqAccount(sessionCookie, current)
            val data = post(qqFavoriteComm(MusicCookie.accountId(current).orEmpty()),
                primary.module, primary.method, primary.param,
                requestCookie = current, normalizeRequestCookie = true)
            val code = qqWriteBusinessCode(data)
            if (code != null && code != 0) throw QqBusinessException(code, "QQ 音乐没有保存喜欢状态 ($code)")
        } catch (error: QqBusinessException) {
            if (error.businessCode !in setOf(80105, 500003)) throw error
            AppLog.write("FAVORITE", "primary rejected code=${error.businessCode}; fallback=playlist201")
            val fallback = qqFavoritePlaylistFallback(complete, liked)
            val current = cookie().orEmpty()
            requireSameQqAccount(sessionCookie, current)
            requirePlaylistWriteAccepted(
                post(
                    playbackComm(android = true),
                    fallback.module,
                    fallback.method,
                    fallback.param,
                    requestCookie = current,
                    normalizeRequestCookie = true,
                ), directory = 201L,
            )
        }
        val current = cookie().orEmpty()
        requireSameQqAccount(sessionCookie, current)
        val status = post(
            playbackComm(android = true), "music.musicasset.SongFavRead", "IsSongFanByMid",
            obj("v_songMid" to listOf(primary.param.string("v_songMid"))),
            requestCookie = current, normalizeRequestCookie = true,
        )
        if (parseQqLikeStatus(status, primary.param.string("v_songMid")) != liked) {
            throw QqResponseException("QQ 音乐尚未确认这次修改，请刷新我喜欢查看")
        }
        return Ack(true)
    }

    suspend fun collection(type: String, collection: MusicCollection): CollectionDetail = withContext(Dispatchers.IO) {
        var title = collection.title.ifBlank { "详情" }
        var total: Int? = null
        val tracks = collectQqTrackPages(fetchPage = { begin, size ->
            val data = when (type) {
                "album" -> api("music.musichallAlbum.AlbumSongList", "GetAlbumSongList", obj("albumMid" to collection.id, "begin" to begin, "num" to size, "order" to 2))
                "artist" -> api("musichall.song_list_server", "GetSingerSongList", obj("singerMid" to collection.id, "begin" to begin, "num" to size, "order" to 1))
                else -> {
                    val identity = qqPlaylistDetailIdentity(collection)
                    if (identity.dissId <= 0 && identity.directoryId <= 0) error("歌单标识无效，请刷新歌单后重试")
                    api(
                        "music.srfDissInfo.DissInfo", "CgiGetDiss",
                        obj(
                            "disstid" to identity.dissId, "dirid" to identity.directoryId,
                            "tag" to true, "song_begin" to begin, "song_num" to size,
                            "userinfo" to true, "orderlist" to true,
                        ),
                    )
                }
            }
            if (begin == 0) {
                val directory = data["dirinfo"] as? JsonObject
                title = directory?.string("title")?.takeIf(String::isNotBlank)
                    ?: data.string("title").ifBlank { data.string("name") }.takeIf(String::isNotBlank) ?: title
                total = parseQqTrackPage(data).total
            }
            data
        }, parseTracks = ::findTracks)
        CollectionDetail(title, tracks, artworkUrl = collection.artworkUrl,
            trackCount = total ?: maxOf(collection.trackCount, tracks.size))
    }

    suspend fun createPlaylist(title: String): MusicCollection {
        val session = playlistWriteSession()
        return withContext(Dispatchers.IO) {
            val data = writeApi("music.musicasset.PlaylistBaseWrite", "AddPlaylist", obj("dirName" to title), session)
            requirePlaylistWriteAccepted(data)
            val item = (data["result"] as? JsonObject) ?: data
            val dirId = item.string("dirId").takeIf { (it.toLongOrNull() ?: 0) > 0 }
                ?: throw QqResponseException("QQ 音乐未返回新歌单标识，请刷新查看")
            MusicCollection(item.string("tid").ifBlank { dirId }, item.string("dirName").ifBlank { title },
                trackCount = 0, directoryId = dirId, owned = true)
        }
    }

    suspend fun renamePlaylist(id: String, title: String): Ack {
        val session = playlistWriteSession()
        return withContext(Dispatchers.IO) {
            val directory = playlistDirectoryNumber(id)
            requirePlaylistWriteAccepted(writeApi("music.musicasset.PlaylistBaseWrite", "ModifyPlaylist",
                obj("dirId" to directory, "dirName" to title), session), directory)
            Ack(true)
        }
    }

    suspend fun deletePlaylist(id: String): Ack {
        val session = playlistWriteSession()
        return withContext(Dispatchers.IO) {
            val directory = playlistDirectoryNumber(id)
            requirePlaylistWriteAccepted(writeApi("music.musicasset.PlaylistBaseWrite", "DelPlaylist",
                obj("dirId" to directory), session), directory)
            Ack(true)
        }
    }

    suspend fun changePlaylistTrack(id: String, track: Track, add: Boolean): Ack {
        val session = playlistWriteSession()
        return withContext(Dispatchers.IO) {
            val complete = if (track.numericId > 0) track else trackDetail(track.id)
            if (complete.numericId <= 0) error("QQ 音乐未返回歌曲数字标识，无法修改歌单")
            val directory = playlistDirectoryNumber(id)
            val write = qqPlaylistTrackWrite(directory, complete, add)
            requirePlaylistWriteAccepted(writeApi(write.module, write.method, write.param, session), directory)
            Ack(true)
        }
    }

    private suspend fun webSearch(query: String, page: Int, type: Int): JsonObject {
        val result = legacySearch(query, page, type)
        requireQqDataSuccess(result, "搜索")
        return result["data"] as? JsonObject ?: throw QqResponseException("QQ 音乐搜索响应无效")
    }

    internal suspend fun trackQualityFiles(mid: String): Map<String, Boolean> = withContext(Dispatchers.IO) {
        qqTrackQualityFiles(trackDetailItem(mid))
    }

    private suspend fun trackDetail(mid: String): Track =
        parseSearchTrackItem(trackDetailItem(mid)) ?: throw QqResponseException("QQ 音乐未返回有效歌曲详情")

    private suspend fun trackDetailItem(mid: String): JsonObject {
        require(isUsableQqSongMid(mid)) { "歌曲信息已失效，请重新搜索后播放" }
        val data = webApi("music.pf_song_detail_svr", "get_song_detail_yqq", obj("song_mid" to mid))
        return exactQqTrackDetail(data, mid)
    }

    private suspend fun api(module: String, method: String, param: JsonObject): JsonObject {
        return post(webComm(), module, method, param)
    }

    private fun playlistWriteSession() = cookie()?.takeIf(String::isNotBlank) ?: error("请先扫码登录")

    private suspend fun writeApi(module: String, method: String, param: JsonObject, session: String): JsonObject {
        val current = cookie().orEmpty()
        requireSameQqAccount(session, current)
        return post(playbackComm(android = true, session = current), module, method, param,
            requestCookie = current, normalizeRequestCookie = true)
    }

    private suspend fun webApi(
        module: String,
        method: String,
        param: JsonObject,
        callTimeoutMs: Long? = null,
    ): JsonObject = post(webComm(), module, method, param, callTimeoutMs = callTimeoutMs)

    private suspend fun post(
        comm: JsonObject, module: String, method: String, param: JsonObject,
        // Keep the raw session snapshot for refresh/CAS; normalize only its HTTP header.
        requestCookie: String? = cookie(), tolerateBusinessError: Boolean = false,
        normalizeRequestCookie: Boolean = false,
        allowCredentialRefresh: Boolean = true,
        callTimeoutMs: Long? = null,
        requestKey: String = "req_0",
        formEncodedJson: Boolean = false,
    ): JsonObject {
        requireCurrentCredentialAccount(requestCookie)
        val liteGuest = comm.string("tmeAppID") == "qqmusiclight" && requestCookie == null
        val httpCookie = when {
            liteGuest -> "tmeLoginType=-1"
            normalizeRequestCookie -> normalizedAuthCookie(requestCookie.orEmpty())
            else -> requestCookie
        }
        val payload = qqMusicuPayload(comm, module, method, param, requestKey)
        val readOnly = isIdempotentQqReadMethod(method)
        val userAgent = when {
            formEncodedJson -> PC_UA
            liteGuest -> "okhttp/3.14.9"
            comm.int("ct") == 11 -> "QQMusic 20030508(android ${android.os.Build.VERSION.RELEASE})"
            else -> WEB_UA
        }
        val started = System.currentTimeMillis()
        val result = try {
            musicuRequest(payload, httpCookie, userAgent, readOnly, callTimeoutMs, requestKey, formEncodedJson)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (readOnly && isRecoverableQqReadFailure(error)) {
                val delayMs = qqReadRetryDelayMs(error)
                AppLog.write("API", "$module/$method transient=${error.javaClass.simpleName} retry=1 delay_ms=$delayMs")
                delay(delayMs)
                requireCurrentCredentialAccount(requestCookie)
                try {
                    musicuRequest(payload, httpCookie, userAgent, readOnly, callTimeoutMs, requestKey, formEncodedJson)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (retryError: Throwable) {
                    AppLog.write("API", "$module/$method direct_error=${retryError.javaClass.simpleName} ms=${System.currentTimeMillis() - started}")
                    throw retryError
                }
            } else {
                AppLog.write("API", "$module/$method direct_error=${error.javaClass.simpleName} ms=${System.currentTimeMillis() - started}")
                throw error
            }
        }
        requireCurrentCredentialAccount(requestCookie)
        val code = (result["code"] as? JsonPrimitive)?.intOrNull
            ?: throw QqResponseException("QQ 音乐响应缺少有效结果码")
        AppLog.write("API", "$module/$method code=$code ms=${System.currentTimeMillis() - started}")
        if (shouldRefreshCredential(module, method, code)) {
            if (requestCookie.isNullOrBlank()) {
                if (module == "music.login.LoginServer" && method == "Login") {
                    throw QqCredentialExpiredException("登录状态已失效，请重新扫码登录一次")
                }
                throw QqBusinessException(code, "QQ 音乐未能验证登录状态 ($code)")
            }
            if (allowCredentialRefresh && refreshCredentialBlocking(requestCookie, MusicCookie.provider(requestCookie, "qq"))) {
                val refreshedCookie = cookie()
                requireSameQqAccount(requestCookie, refreshedCookie)
                return post(
                    comm = requestCommAfterCredentialRefresh(module, comm.int("ct") == 11),
                    module = module,
                    method = method,
                    param = param,
                    requestCookie = refreshedCookie,
                    tolerateBusinessError = tolerateBusinessError,
                    normalizeRequestCookie = normalizeRequestCookie,
                    allowCredentialRefresh = false,
                    callTimeoutMs = callTimeoutMs,
                    requestKey = requestKey,
                    formEncodedJson = formEncodedJson,
                )
            }
            // A recently refreshed credential may not be accepted by every endpoint yet.
            // Suppressing another rotation or exhausting a replay is not a login rejection.
            throw QqCredentialRetryException()
        }
        if (code == 0 && isLoginCredentialProbe(module, method)) {
            markCredentialVerified(requestCookie.orEmpty())
        }
        if (code != 0 && !tolerateBusinessError) throw QqBusinessException(
            code,
            result.string("msg").ifBlank { result.string("message") }
                .ifBlank { "QQ 音乐接口拒绝请求 ($code)" },
        )
        return result["data"] as? JsonObject ?: JsonObject(emptyMap())
    }

    private fun musicuRequest(
        payload: JsonObject,
        requestCookie: String?,
        userAgent: String,
        readOnly: Boolean,
        callTimeoutMs: Long?,
        requestKey: String,
        formEncodedJson: Boolean,
    ): JsonObject {
        val body = payload.toString().toRequestBody(if (formEncodedJson) FORM_JSON_MEDIA else JSON_MEDIA)
        // Prevent OkHttp from replaying a mutation after an ambiguous transport failure.
        val requestBody = if (readOnly) body else object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        }
        val builder = Request.Builder()
            .url(QQ_MUSICU_URL)
            .post(requestBody)
            .header("Accept", "application/json")
            .header("Origin", "https://y.qq.com")
            .header("Referer", "https://y.qq.com/")
            .header("User-Agent", userAgent)
        requestCookie?.takeIf(String::isNotBlank)?.let { builder.header("Cookie", it) }
        val call = http.newCall(builder.build())
        callTimeoutMs?.takeIf { it > 0 }?.let { call.timeout().timeout(it, TimeUnit.MILLISECONDS) }
        call.execute().use { response ->
            val body = response.body?.byteStream()?.use(::readBoundedBody).orEmpty()
            if (!response.isSuccessful) {
                throw QqHttpException(
                    response.code,
                    "QQ 音乐接口响应 ${response.code}",
                    response.header("Retry-After")?.toLongOrNull()?.times(1_000L) ?: 0L,
                )
            }
            val root = runCatching { json.parseToJsonElement(body).jsonObject }
                .getOrElse { throw QqResponseException("QQ 音乐响应格式无效", it) }
            return (root[requestKey] as? JsonObject)
                ?: (root["req_0"] as? JsonObject)
                ?: (root["req"] as? JsonObject)
                ?: throw QqResponseException("QQ 音乐响应缺少请求结果")
        }
    }

    private suspend fun legacySearch(query: String, page: Int, type: Int): JsonObject {
        val url = "https://$QQ_LEGACY_HOST/".toHttpUrl().newBuilder().apply {
            addPathSegments("soso/fcgi-bin/search_for_qq_cp")
            addQueryParameter("format", "json")
            addQueryParameter("p", page.toString())
            addQueryParameter("n", QQ_SEARCH_PAGE_SIZE.toString())
            addQueryParameter("t", type.toString())
            addQueryParameter("w", query)
        }.build()
        return legacyGet(url, "search")
    }

    private suspend fun legacyProfile(): JsonObject {
        val id = accountId()
        require(id.matches(Regex("\\d{1,24}"))) { "账号标识无效" }
        val gtk = hash33(cookieValue("qqmusic_key", "qm_keyst", "p_skey", "skey").orEmpty())
        val url = "https://$QQ_LEGACY_HOST/".toHttpUrl().newBuilder()
            .addPathSegments("rsc/fcgi-bin/fcg_get_profile_homepage.fcg")
            .addQueryParameter("format", "json")
            .addQueryParameter("loginUin", id)
            .addQueryParameter("hostUin", "0")
            .addQueryParameter("userid", id)
            .addQueryParameter("g_tk", gtk.toString())
            .addQueryParameter("cid", "205360838")
            .addQueryParameter("reqfrom", "1")
            .build()
        return legacyGet(url, "profile", cookie())
    }

    private suspend fun legacyGet(url: okhttp3.HttpUrl, operation: String, requestCookie: String? = null): JsonObject {
        fun execute(): JsonObject {
            val builder = Request.Builder().url(url)
                .header("Accept", "application/json")
                .header("Referer", "https://y.qq.com/")
                .header("User-Agent", WEB_UA)
            requestCookie?.takeIf(String::isNotBlank)?.let { builder.header("Cookie", it) }
            http.newCall(builder.build()).execute().use { response ->
                val body = response.body?.byteStream()?.use(::readBoundedBody).orEmpty()
                if (!response.isSuccessful) {
                    throw QqHttpException(
                        response.code,
                        "QQ 音乐${if (operation == "profile") "资料" else "搜索"}接口响应 ${response.code}",
                        response.header("Retry-After")?.toLongOrNull()?.times(1_000L) ?: 0L,
                    )
                }
                return runCatching { json.parseToJsonElement(body).jsonObject }
                    .getOrElse { throw QqResponseException("QQ 音乐响应格式无效", it) }
            }
        }
        return try {
            execute()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!isRecoverableQqReadFailure(error)) throw error
            val delayMs = qqReadRetryDelayMs(error)
            AppLog.write("API", "legacy/$operation transient=${error.javaClass.simpleName} retry=1 delay_ms=$delayMs")
            delay(delayMs)
            execute()
        }
    }

    private fun requestCommAfterCredentialRefresh(module: String, android: Boolean): JsonObject = when (module) {
        "vkey.GetVkeyServer" -> playbackComm(android = false)
        "music.vkey.GetVkey" -> playbackComm(android = true)
        "music.musicasset.SongFavWrite" -> qqFavoriteComm(accountId())
        "music.musicasset.PlaylistBaseWrite",
        "music.musicasset.PlaylistDetailWrite" -> playbackComm(android = true)
        else -> if (android) playbackComm(android = true) else webComm()
    }

    private suspend fun probePlaybackCredential(): Boolean {
        val staleCookie = cookie().orEmpty()
        if (staleCookie.isBlank()) error("请先登录")
        val now = System.currentTimeMillis()
        if (staleCookie == verifiedCredentialCookie && now < credentialVerifiedUntil) {
            AppLog.write("AUTH", "playback credential probe cache-hit")
            return false
        }
        post(
            comm = webComm(),
            module = LOGIN_USER_INFO_MODULE,
            method = LOGIN_CREDENTIAL_PROBE_METHOD,
            param = obj(),
            requestCookie = staleCookie,
        )
        val currentCookie = cookie().orEmpty()
        requireSameQqAccount(staleCookie, currentCookie)
        markCredentialVerified(currentCookie)
        return currentCookie.isNotBlank() && currentCookie != staleCookie
    }

    private fun markCredentialVerified(value: String) {
        if (value.isBlank()) return
        verifiedCredentialCookie = value
        credentialVerifiedUntil = System.currentTimeMillis() + 5 * 60_000L
    }

    private suspend fun refreshCredentialBlocking(staleCookie: String, provider: String, proactive: Boolean = false): Boolean =
        credentialRefreshLock.withLock {
            val currentCookie = cookie().orEmpty()
            requireSameQqAccount(staleCookie, currentCookie)
            // A parallel request may already have rotated this account's cookie.
            // A different account or logout must never replay the old request.
            if (currentCookie != staleCookie) return@withLock true
            val now = System.currentTimeMillis()
            if (staleCookie == recentlyRefreshedCookie && now - recentlyRefreshedAt < 60_000L) {
                AppLog.write("AUTH", "credential refresh suppressed after recent rotation")
                return@withLock false
            }
            val values = cookieValues(staleCookie)
            if (proactive) {
                val expiry = qqMusicKeyExpiryMillis(values["musickeyCreateTime"]?.toLongOrNull(),
                    values["keyExpiresIn"]?.toLongOrNull(), now) ?: return@withLock false
                if (expiry - now > 30 * 60_000L ||
                    (staleCookie == lastProactiveAttemptCookie && now - lastProactiveAttemptAt < 5 * 60_000L)
                ) return@withLock false
            }
            val musicId = MusicCookie.accountId(staleCookie).orEmpty()
            val musicKey = firstCookieValue(values, "qqmusic_key", "qm_keyst", "p_lskey")
            val refreshToken = values["refresh_token"].orEmpty()
            val refreshKey = values["refresh_key"].orEmpty()
            val openId = firstCookieValue(values, "wxopenid", "openid")
            val accessToken = values["access_token"].orEmpty()
            if (!musicId.matches(Regex("\\d{1,24}")) || musicKey.isBlank() || refreshToken.isBlank() || openId.isBlank() ||
                provider == "qq" && accessToken.isBlank()
            ) {
                if (proactive) return@withLock false
                throw QqCredentialExpiredException("登录状态已失效，请重新扫码登录一次")
            }
            if (proactive) {
                lastProactiveAttemptCookie = staleCookie
                lastProactiveAttemptAt = now
            }
            val qqRequest = if (provider == "qq") {
                qqCredentialRefreshRequest(
                    musicId = musicId,
                    musicKey = musicKey,
                    openId = openId,
                    accessToken = accessToken,
                    refreshToken = refreshToken,
                    refreshKey = refreshKey,
                    unionId = values["unionid"].orEmpty(),
                    expiredAt = values["expired_at"]?.toLongOrNull() ?: 0L,
                    guid = guid,
                    wid = refreshWid,
                    deviceName = refreshDeviceName,
                )
            } else {
                null
            }
            val param = qqRequest?.param ?: obj(
                    "openid" to openId,
                    "access_token" to accessToken,
                    "refresh_token" to refreshToken,
                    "expired_in" to (values["expired_at"]?.toLongOrNull() ?: 0L),
                    "musicid" to musicId.toLong(),
                    "musickey" to musicKey,
                    "refresh_key" to refreshKey,
                    "loginMode" to 2,
                )
            val refreshComm = qqRequest?.comm ?: obj(
                "g_tk" to 5381,
                "platform" to "yqq",
                "ct" to 24,
                "cv" to 0,
                "tmeAppID" to "qqmusic",
                "tmeLoginType" to if (provider == "qq") 2 else 1,
            )
            AppLog.write("AUTH", "credential refresh contract=${if (qqRequest != null) "desktop" else "mobile"} provider=$provider")
            val data = post(
                refreshComm,
                "music.login.LoginServer",
                "Login",
                param,
                requestCookie = null,
                allowCredentialRefresh = false,
                callTimeoutMs = 6_000L.takeIf { proactive },
                requestKey = "QQRefreshKey",
                formEncodedJson = true,
            )
            val refreshed = validateRefreshedCookie(
                staleCookie,
                buildMusicCookie(provider, values, data),
            )
            // Persistence must succeed before the rotation is considered done;
            // otherwise the next request still presents the stale cookie while the
            // refresh is suppressed for 60s, kicking the user out for no reason.
            requireCurrentCredentialAccount(staleCookie)
            currentCoroutineContext().ensureActive()
            if (!persistRefreshedCookie(staleCookie, refreshed)) {
                requireCurrentCredentialAccount(staleCookie)
                AppLog.write("AUTH", "credential persistence failed provider=$provider")
                error("登录状态保存失败，请稍后重试")
            }
            streamCache.clear()
            verifiedCredentialCookie = ""
            credentialVerifiedUntil = 0L
            recentlyRefreshedCookie = refreshed
            recentlyRefreshedAt = System.currentTimeMillis()
            AppLog.write("AUTH", "credential refreshed provider=$provider")
            true
        }

    private fun persistRefreshedCookie(staleCookie: String, refreshed: String): Boolean =
        try {
            updateCookie(staleCookie, refreshed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }

    private fun requireCurrentCredentialAccount(expectedCookie: String?) {
        if (!expectedCookie.isNullOrBlank()) requireSameQqAccount(expectedCookie, cookie())
    }

    private fun normalizedAuthCookie(source: String): String {
        val values = cookieValues(source)
        val id = MusicCookie.accountId(source).orEmpty()
        val key = firstCookieValue(values, "qqmusic_key", "qm_keyst", "p_lskey", "p_skey", "skey")
        require(id.matches(Regex("\\d{1,24}")) && safeCookieValue(key)) { "登录凭据不完整，请重新扫码登录" }
        val loginType = values["tmeLoginType"]?.toIntOrNull()?.takeIf { it in 0..20 }
            ?: if (key.startsWith("W_X")) 1 else 2
        val normalized = linkedMapOf(
            "uin" to "o$id",
            "loginUin" to id,
            "qqmusic_uin" to id,
            "tmeLoginType" to loginType.toString(),
            "qm_keyst" to key,
            "qqmusic_key" to key,
            "musickey" to key,
        )
        passthroughCookieNames.forEach { name ->
            values[name]?.takeIf(::safeCookieValue)?.let { normalized[name] = it }
        }
        return normalized.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun buildMusicCookie(
        provider: String,
        previous: Map<String, String>,
        data: JsonObject,
    ): String {
        fun response(vararg names: String): String = names.firstNotNullOfOrNull { name ->
            data[name]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
        }.orEmpty()
        val musicId = response("musicid", "str_musicid", "uin")
            .ifBlank { firstCookieValue(previous, "qqmusic_uin", "uin", "wxuin").trimStart('o') }
        val musicKey = response("musickey", "musicKey", "music_key")
        if (!musicId.matches(Regex("\\d{1,24}")) || !safeCookieValue(musicKey)) {
            throw QqResponseException("QQ 音乐未返回有效的刷新凭据，请稍后重试")
        }
        val pairs = linkedMapOf(
            "login_type" to "2",
            "tmeLoginMethod" to "3",
            "uin" to "o$musicId",
            "qqmusic_uin" to musicId,
            "tmeLoginType" to if (provider == "qq") "2" else "1",
            "wxuin" to "o$musicId",
            "qm_keyst" to musicKey,
            "p_lskey" to musicKey,
            "qqmusic_key" to musicKey,
        )
        val optional = linkedMapOf(
            "euin" to response("encryptUin", "encrypt_uin").ifBlank { previous["euin"].orEmpty() },
            "wxopenid" to response("openid").ifBlank { firstCookieValue(previous, "wxopenid", "openid") },
            "unionid" to response("unionid").ifBlank { previous["unionid"].orEmpty() },
            "refresh_key" to response("refresh_key").ifBlank { previous["refresh_key"].orEmpty() },
            "refresh_token" to response("refresh_token").ifBlank { previous["refresh_token"].orEmpty() },
            "access_token" to response("access_token").ifBlank { previous["access_token"].orEmpty() },
            "expired_at" to response("expired_at", "expiredAt").ifBlank { previous["expired_at"].orEmpty() },
            "musickeyCreateTime" to response("musickeyCreateTime", "musickey_create_time"),
            "keyExpiresIn" to response("keyExpiresIn", "key_expires_in"),
        )
        optional.forEach { (name, value) -> value.takeIf(::safeCookieValue)?.let { pairs[name] = it } }
        return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun readBoundedBody(input: java.io.InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= MAX_QQ_RESPONSE_BYTES) { "QQ 音乐响应过大" }
            output.write(buffer, 0, read)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun webComm() = buildJsonObject {
        val gtk = hash33(cookieValue("qqmusic_key", "qm_keyst", "p_skey", "skey").orEmpty())
        put("ct", 24); put("cv", 4_747_474); put("platform", "yqq.json"); put("uin", accountId().ifBlank { "0" })
        put("g_tk", gtk); put("g_tk_new_20200303", gtk); put("format", "json"); put("inCharset", "utf-8"); put("outCharset", "utf-8"); put("notice", 0); put("need_new_code", 1)
    }

    private fun playbackComm(android: Boolean, session: String = cookie().orEmpty()) = buildJsonObject {
        val values = cookieValues(session)
        val id = MusicCookie.accountId(session).orEmpty()
        val key = firstCookieValue(values, "qqmusic_key", "qm_keyst")
        if (android) {
            put("ct", 11); put("cv", 20_030_508); put("v", 20_030_508)
            put("tmeAppID", "qqmusic"); put("chid", "10003505")
        } else {
            webComm().forEach { (name, value) -> put(name, value) }
            put("g_tk", hash33(key)); put("g_tk_new_20200303", hash33(key))
        }
        put("uin", id); put("qq", id); put("authst", key)
        put("tmeLoginType", values["tmeLoginType"] ?: "1")
    }

    private fun findTracks(root: JsonElement): List<Track> = walkObjects(root).mapNotNull { value ->
        val mid = firstUsableQqSongMid(value.string("mid"), value.string("songmid"), value.string("song_mid"))
        val singers = value["singer"] as? JsonArray
        val album = value["album"] as? JsonObject
        if (!isUsableQqSongMid(mid) || singers == null || album == null) return@mapNotNull null
        val file = value["file"] as? JsonObject ?: JsonObject(emptyMap())
        val pay = value["pay"] as? JsonObject ?: JsonObject(emptyMap())
        val numericId = value.long("id")
        Track(
            id = mid, title = value.string("title").ifBlank { value.string("name") },
            artists = singers.mapNotNull { (it as? JsonObject)?.string("name")?.takeIf(String::isNotBlank) },
            album = album.string("title").ifBlank { album.string("name") },
            artworkUrl = qmusicAlbumArtworkUrl(album.string("mid")).ifBlank { qmusicSongArtworkUrl(mid) },
            playable = value.int("isonly") == 0 && pay.int("pay_play") == 0,
            qualities = parseQqQualityIds(value),
            numericId = numericId, mediaMid = file.string("media_mid"), songType = value.int("type"),
            requiresVip = value.int("isonly") != 0 || pay.int("pay_play") != 0
        )
    }.distinctBy { it.id }.toList()

    private fun findCollections(root: JsonElement, kind: String = "playlist"): List<MusicCollection> = walkObjects(root).mapNotNull { value ->
        val title = value.string("title").ifBlank { value.string("name") }.ifBlank { value.string("dirName") }
        val directoryId = value.string("dirId").ifBlank { value.string("dirid") }
        val id = when (kind) {
            "artist", "album" -> value.string("mid")
            else -> value.string("tid").ifBlank { value.string("id") }.ifBlank { directoryId }
        }
        val looksRight = when (kind) {
            "artist" -> value["singer"] == null && (value["uin"] != null || value["singerMid"] != null || value["mid"] != null)
            "album" -> value["time_public"] != null || value["albumMid"] != null
            else -> value["songNum"] != null || value["songnum"] != null || value["dirId"] != null || value["dirid"] != null
        }
        if (!looksRight || id.isBlank() || title.isBlank()) null else MusicCollection(
            id, title,
            normalizeHttpsUrl(value.string("picUrl").ifBlank { value.string("picurl") }.ifBlank { value.string("pic") }),
            listOf("songNum", "songnum", "song_count").firstNotNullOfOrNull {
                (value[it] as? JsonPrimitive)?.intOrNull?.takeIf { count -> count >= 0 }
            } ?: -1,
            directoryId.ifBlank { id },
        )
    }.distinctBy { it.id }.toList()

    private fun walkObjects(element: JsonElement): Sequence<JsonObject> = sequence {
        when (element) {
            is JsonObject -> { yield(element); element.values.forEach { yieldAll(walkObjects(it)) } }
            is JsonArray -> element.forEach { yieldAll(walkObjects(it)) }
            else -> Unit
        }
    }

    private fun streamPath(data: JsonElement): QqStreamPath? = walkObjects(data).firstNotNullOfOrNull { item ->
        listOf("purl", "wifiurl", "flowurl", "opi128kurl", "opi96kurl")
            .firstNotNullOfOrNull { key -> item.string(key).takeIf(String::isNotBlank)?.let { QqStreamPath(it, key) } }
    }

    private fun obj(vararg entries: Pair<String, Any?>): JsonObject = buildJsonObject { entries.forEach { (k, v) -> put(k, any(v)) } }
    private fun any(value: Any?): JsonElement = when (value) {
        null -> JsonNull; is JsonElement -> value; is String -> JsonPrimitive(value); is Number -> JsonPrimitive(value); is Boolean -> JsonPrimitive(value)
        is Map<*, *> -> buildJsonObject { value.forEach { (k, v) -> put(k.toString(), any(v)) } }
        is Iterable<*> -> buildJsonArray { value.forEach { add(any(it)) } }
        else -> JsonPrimitive(value.toString())
    }
    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.intOrNull ?: 0
    private fun JsonObject.long(key: String, default: Long = 0) = (this[key] as? JsonPrimitive)?.longOrNull ?: default
    private fun decodeText(value: String): String = decodeQqLyricText(value)
    private fun saved(key: String, factory: () -> String): String = prefs.getString(key, null) ?: factory().also { prefs.edit().putString(key, it).apply() }
    private fun hash33(value: String): Int = value.fold(5381) { hash, char -> hash + (hash shl 5) + char.code } and 0x7fffffff
    private fun cookieValues(value: String): Map<String, String> = buildMap {
        value.split(';').forEach { part ->
            val (name, content) = part.trim().split('=', limit = 2).takeIf { it.size == 2 } ?: return@forEach
            if (name.isNotBlank() && name !in this) put(name, content)
        }
    }
    private fun firstCookieValue(values: Map<String, String>, vararg names: String): String =
        names.firstNotNullOfOrNull { values[it]?.takeIf(String::isNotBlank) }.orEmpty()
    private fun safeCookieValue(value: String): Boolean =
        value.isNotBlank() && value.length <= 8192 && value.none { it.code < 0x21 || it in setOf(';', ',', '\u007f') }
    private fun cookieValue(vararg names: String): String? =
        firstCookieValue(cookieValues(cookie().orEmpty()), *names).takeIf(String::isNotBlank)
    private fun accountId() = cookieValue("qqmusic_uin", "uin", "wxuin").orEmpty().trimStart('o')
    private fun requireLogin() { if (cookie().isNullOrBlank()) error("请先扫码登录") }
    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val FORM_JSON_MEDIA = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
        private const val WEB_UA = "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
        private const val PC_UA = "Mozilla/5.0 (compatible; MSIE 9.0; Windows NT 6.1; WOW64; Trident/5.0)"
    }
}
