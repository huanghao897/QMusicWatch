package com.ronan.qmusicwatch.network

import kotlinx.serialization.Serializable

@Serializable
internal data class SharedProfile(val name: String, val rgba: String)

@Serializable
internal data class PresenceMessage(
    val key: String,
    val revision: Long,
    val op: String,
    val share: Boolean,
    val profile: SharedProfile?,
    val version: String,
    val code: Int,
)

internal const val HEARTBEAT_INTERVAL = 120_000L
