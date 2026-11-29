package com.ronan.qmusicwatch.network

import com.ronan.qmusicwatch.model.MusicCollection
import kotlinx.serialization.json.*

internal const val QQ_SEARCH_PAGE_SIZE = 20

internal enum class QqSearchKind(val modernKey: String, val legacyKey: String, val code: Int) {
    Track("item_song", "song", 0),
    Artist("singer", "singer", 1),
    Album("item_album", "album", 2),
    Playlist("item_songlist", "songlist", 3),
}

internal enum class QqSearchSource { Lite, Desktop, Web }

internal data class QqSearchCursor(val source: QqSearchSource, val page: Int) {
    fun encode(): String = "${source.name}:$page"

    companion object {
        fun decode(value: String): QqSearchCursor {
            val source = QqSearchSource.entries.firstOrNull { it.name == value.substringBefore(':') }
            val page = value.substringAfter(':', "").toIntOrNull()?.takeIf { it > 1 }
            return QqSearchCursor(source ?: error("无效的搜索分页"), page ?: error("无效的搜索分页"))
        }
    }
}

internal data class QqSearchPage(val items: JsonArray, val nextCursor: String?)

internal fun parseQqSearchPage(
    data: JsonObject,
    kind: QqSearchKind,
    cursor: QqSearchCursor,
): QqSearchPage {
    val invalid = "QQ 音乐搜索结果格式已变化，请重试"
    requireQqDataSuccess(data, "搜索")
    val body = if (cursor.source == QqSearchSource.Web) data else data["body"] as? JsonObject
        ?: throw QqResponseException(invalid)
    val bucket = body[kind.modernKey] ?: body[kind.legacyKey]
    val legacy = bucket as? JsonObject
    val items = (bucket as? JsonArray) ?: legacy?.get("list") as? JsonArray
        ?: throw QqResponseException(invalid)
    val meta = data["meta"] as? JsonObject
    val nextPage = if (meta?.containsKey("nextpage") == true) {
        val next = (meta["nextpage"] as? JsonPrimitive)?.intOrNull ?: throw QqResponseException(invalid)
        when {
            next == -1 || next == 0 -> null
            next > cursor.page -> next
            else -> throw QqResponseException("QQ 音乐返回了无效的搜索分页")
        }
    } else {
        fun JsonObject?.nonNegative(vararg keys: String): Int? = keys.firstNotNullOfOrNull { key ->
            (this?.get(key) as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
        }
        val total = meta.nonNegative("sum", "total", "total_num") ?: legacy.nonNegative("totalnum", "total")
        val pageSize = meta.nonNegative("perpage")?.takeIf { it > 0 } ?: QQ_SEARCH_PAGE_SIZE
        val more = when {
            total != null -> (cursor.page - 1L) * pageSize + items.size < total
            cursor.source != QqSearchSource.Lite -> items.size >= pageSize
            else -> throw QqResponseException(invalid)
        }
        (cursor.page + 1).takeIf { more && cursor.page < Int.MAX_VALUE }
    }
    if (items.isEmpty() && nextPage != null) throw QqResponseException("QQ 音乐未完整返回搜索结果")
    return QqSearchPage(items, nextPage?.takeUnless { cursor.source == QqSearchSource.Web && it > 100 }
        ?.let { cursor.copy(page = it).encode() })
}

internal fun parseQqSearchCollection(kind: QqSearchKind, item: JsonObject): MusicCollection? {
    fun text(vararg keys: String) = keys.firstNotNullOfOrNull {
        (item[it] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
    }.orEmpty()
    val (id, title, image) = when (kind) {
        QqSearchKind.Artist -> Triple(text("singerMID", "singerMid", "singer_mid", "mid"),
            text("singerName", "singer_name", "name", "title"), text("singerPic", "pic", "imgurl"))
        QqSearchKind.Album -> Triple(text("albumMID", "albumMid", "album_mid", "mid"),
            text("albumName", "album_name", "name", "title"), text("albumPic", "pic", "imgurl"))
        QqSearchKind.Playlist -> Triple(text("dissid", "tid", "id", "mid"),
            text("dissname", "dissName", "title", "name"), text("logo", "picurl", "pic", "imgurl"))
        QqSearchKind.Track -> error("歌曲搜索需要歌曲模型")
    }
    if (id.isBlank() || id == "0" || title.isBlank()) return null
    val count = listOf("songNum", "song_count", "songnum", "total").firstNotNullOfOrNull {
        (item[it] as? JsonPrimitive)?.intOrNull?.takeIf { value -> value >= 0 }
    } ?: -1
    val artwork = normalizeHttpsUrl(image).ifBlank {
        if (kind == QqSearchKind.Album) qmusicAlbumArtworkUrl(id) else ""
    }
    return MusicCollection(id, title, artwork, count, owned = false.takeIf { kind == QqSearchKind.Playlist })
}
