package com.ronan.qmusicwatch.network

import com.ronan.qmusicwatch.model.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

private val qualitySizeFields = mapOf(
    QUALITY_STANDARD to listOf("size_128mp3", "size128"),
    QUALITY_HQ to listOf("size_320mp3", "size320"),
    QUALITY_SQ to listOf("size_flac", "sizeflac"),
    QUALITY_HI_RES to listOf("size_hires", "sizehires"),
)

/** Missing or invalid size fields are unknown. Only explicit zeros prove absence. */
internal fun qqTrackQualityFiles(item: JsonObject): Map<String, Boolean> {
    val file = item["file"] as? JsonObject
    return buildMap {
        for ((quality, keys) in qualitySizeFields) {
            val sizes = keys.flatMap { listOf(file?.get(it), item[it]) }
                .mapNotNull { (it as? JsonPrimitive)?.longOrNull?.takeIf { size -> size >= 0 } }
            if (sizes.isNotEmpty()) put(quality, sizes.any { it > 0 })
        }
    }
}

internal fun exactQqTrackDetail(data: JsonObject, mid: String): JsonObject {
    requireQqDataSuccess(data, "歌曲详情")
    val item = (data["track_info"] ?: data["track"] ?: data) as? JsonObject
    if (item == null || parseSearchTrack(item)?.id != mid) {
        throw QqResponseException("QQ 音乐未返回这首歌的详情")
    }
    return item
}
