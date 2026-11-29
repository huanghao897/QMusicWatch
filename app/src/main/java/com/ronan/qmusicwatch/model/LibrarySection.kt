package com.ronan.qmusicwatch.model

import kotlinx.serialization.Serializable

@Serializable
enum class LibrarySection(val routeValue: String) {
    Liked("liked"),
    Created("created"),
    Collected("collected");

    companion object {
        fun fromRoute(value: String?): LibrarySection = entries.firstOrNull { it.routeValue == value } ?: Liked
    }
}
