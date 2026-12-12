package com.ronan.qmusicwatch.network

import com.ronan.qmusicwatch.model.MusicCollection
import kotlinx.serialization.json.*

internal const val QQ_SEARCH_PAGE_SIZE = 20

internal enum class QqSearchKind(val modernKey: String, val legacyKey: String, val guestType: Int) {
    Track("item_song", "song", 7),
    Artist("singer", "singer", 1),
    Album("item_album", "album", 2),
    Playlist("item_songlist", "songlist", 3),
}

internal data class QqSearchPage(val items: JsonArray, val nextCursor: String?)

internal fun parseQqSearchPage(
    data: JsonObject,
    kind: QqSearchKind,
    page: Int,
): QqSearchPage {
    val invalid = "QQ 音乐搜索结果格式已变化，请重试"
    requireQqDataSuccess(data, "搜索")
    val body = data["body"] as? JsonObject ?: throw QqResponseException(invalid)
    val (items, legacy) = listOf(kind.modernKey, kind.legacyKey).firstNotNullOfOrNull { key ->
        when (val bucket = body[key]) {
            is JsonArray -> bucket to null
            is JsonObject -> (bucket["list"] as? JsonArray)?.let { it to bucket }
            else -> null
        }
    } ?: throw QqResponseException(invalid)
    val meta = data["meta"] as? JsonObject
    fun JsonObject?.number(vararg keys: String): Int? = keys.firstNotNullOfOrNull { key ->
        (this?.get(key) as? JsonPrimitive)?.intOrNull
    }
    val next = meta.number("nextpage", "nextPage", "next_page")
    val total = (meta.number("sum", "total", "total_num") ?: legacy.number("totalnum", "total"))
        ?.takeIf { it >= 0 }
    val pageSize = meta.number("perpage", "per_page")?.takeIf { it > 0 } ?: QQ_SEARCH_PAGE_SIZE
    val nextPage = when {
        next == -1 || next == 0 || page == Int.MAX_VALUE -> null
        next != null && next > page -> next
        total != null -> if ((page - 1L) * pageSize + items.size < total) page + 1 else null
        items.size >= pageSize -> page + 1
        else -> null
    }
    if (items.isEmpty() && nextPage != null) throw QqResponseException("QQ 音乐未完整返回搜索结果")
    return QqSearchPage(items, nextPage?.toString())
}

internal fun parseQqSearchCollection(kind: QqSearchKind, item: JsonObject): MusicCollection? {
    fun text(vararg keys: String) = keys.firstNotNullOfOrNull {
        (item[it] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    }.orEmpty()
    val (id, title, image) = when (kind) {
        QqSearchKind.Artist -> Triple(text("singerMID", "singerMid", "singer_mid", "mid"),
            text("singerName", "singer_name", "name", "title"), text("singerPic", "pic", "imgurl"))
        QqSearchKind.Album -> Triple(text("albummid", "albumMID", "albumMid", "album_mid", "mid"),
            text("albumName", "album_name", "name", "title"), text("albumPic", "pic", "imgurl"))
        QqSearchKind.Playlist -> Triple(text("dissid", "tid", "id", "mid"),
            text("dissname", "dissName", "title", "name"), text("logo", "picurl", "pic", "imgurl"))
        QqSearchKind.Track -> error("歌曲搜索需要歌曲模型")
    }
    if (id.isBlank() || id == "0" || title.isBlank()) return null
    // Lite can return song_num=0 even for an album with playable tracks.
    val count = listOf("songNum", "song_count", "songnum", "total").firstNotNullOfOrNull {
        (item[it] as? JsonPrimitive)?.intOrNull?.takeIf { value -> value >= 0 }
    } ?: (item["song_num"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: -1
    val artwork = normalizeHttpsUrl(image).ifBlank {
        if (kind == QqSearchKind.Album) qmusicAlbumArtworkUrl(id) else ""
    }
    return MusicCollection(id, title, artwork, count, owned = false.takeIf { kind == QqSearchKind.Playlist })
}
