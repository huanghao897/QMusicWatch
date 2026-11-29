package com.ronan.qmusicwatch.network

import com.ronan.qmusicwatch.data.recentTimestampMillis
import com.ronan.qmusicwatch.model.Track
import kotlinx.serialization.json.*

internal fun requireQqDataSuccess(data: JsonObject, operation: String) {
    for (key in listOf("code", "subcode")) {
        if (key !in data) continue
        val code = (data[key] as? JsonPrimitive)?.intOrNull
            ?: throw QqResponseException("QQ 音乐$operation 响应格式无效")
        if (code != 0) throw QqBusinessException(code, "QQ 音乐$operation 失败 ($code)")
    }
}

internal fun parseDailySongs(data: JsonObject): List<Track> {
    requireQqDataSuccess(data, "每日推荐")
    val rows = data["songlist"] as? JsonArray
        ?: throw QqResponseException("QQ 音乐未返回每日推荐列表")
    return rows.mapNotNull { (it as? JsonObject)?.let(::parseSearchTrack) }.distinctBy(Track::id)
        .ifEmpty { throw QqResponseException("QQ 音乐暂未提供每日推荐歌曲") }
}

internal fun parseCloudRecent(data: JsonObject, nowMillis: Long = System.currentTimeMillis()): List<Track> {
    requireQqDataSuccess(data, "最近播放")
    val rows = (data["data"] as? JsonObject)?.get("songList") as? JsonArray
        ?: throw QqResponseException("QQ 音乐未返回最近播放列表")
    val tracks = rows.mapNotNull { entry ->
        val row = entry as? JsonObject ?: return@mapNotNull null
        val track = (row["track"] as? JsonObject)?.let(::parseSearchTrack) ?: return@mapNotNull null
        val lastTime = (row["lastTime"] as? JsonPrimitive)?.longOrNull
        track.copy(playedAt = recentTimestampMillis(lastTime, nowMillis))
    }
    if (rows.isNotEmpty() && tracks.isEmpty()) throw QqResponseException("QQ 音乐最近播放格式已变化")
    return tracks
}

internal fun parseQqLikeStatus(data: JsonObject, mid: String): Boolean {
    requireQqDataSuccess(data, "喜欢状态")
    val flag = (data["m_fan"] as? JsonObject)?.get(mid) as? JsonPrimitive
    return flag?.takeUnless(JsonPrimitive::isString)?.booleanOrNull
        ?: throw QqResponseException("QQ 音乐未确认这首歌的喜欢状态，可刷新我喜欢查看")
}
