package com.ronan.qmusicwatch.network

import com.ronan.qmusicwatch.model.normalizeEpochSeconds

internal fun qqMusicKeyExpiryMillis(created: Long?, lifetimeSeconds: Long?, nowMillis: Long): Long? {
    val start = normalizeEpochSeconds(created) ?: return null
    val lifetime = lifetimeSeconds?.takeIf { it in 1L..30L * 86_400L } ?: return null
    if (start !in 946_684_800L..(nowMillis / 1_000L + 300L)) return null
    return (start + lifetime) * 1_000L
}
