package com.ronan.qmusicwatch

import com.ronan.qmusicwatch.model.ShuffleRounds
import com.ronan.qmusicwatch.model.Track
import kotlin.random.Random

internal data class QueueStep(val order: QueueOrder, val index: Int)

/** The displayed queue is always the actual play order, including in the service. */
internal data class QueueOrder(val tracks: List<Track>, val shuffle: ShuffleRounds? = null) {
    private fun arranged(ids: List<String>): List<Track> {
        // Filter deletions and append newly added songs without resurrecting old entries.
        val remaining = tracks.associateByTo(linkedMapOf(), Track::id)
        return ids.mapNotNull { remaining.remove(it) } + remaining.values
    }

    fun inMode(mode: String, currentId: String?, random: Random = Random.Default): QueueOrder {
        if (mode != "shuffle") return if (shuffle == null) this else QueueOrder(arranged(shuffle.original))
        if (shuffle != null || tracks.isEmpty()) return this
        val current = tracks.firstOrNull { it.id == currentId }
        val rest = tracks.filterNot { it.id == currentId }.shuffled(random)
        return QueueOrder(listOfNotNull(current) + rest, ShuffleRounds(tracks.map(Track::id)))
    }

    fun step(currentId: String?, delta: Int, mode: String, ended: Boolean, random: Random = Random.Default): QueueStep? {
        if (tracks.isEmpty()) return null
        val order = inMode(mode, currentId, random)
        val current = order.tracks.indexOfFirst { it.id == currentId }
        val index = nextQueueIndex(tracks.size, current, delta, mode, ended)
        if (index < 0) return null
        val rounds = order.shuffle ?: return QueueStep(order, index)
        if (tracks.size <= 1 || current < 0 || current + delta in tracks.indices) return QueueStep(order, index)
        val ids = order.tracks.map(Track::id)
        if (delta < 0) {
            if (rounds.previous.isEmpty()) return QueueStep(order, index)
            val prior = order.arranged(rounds.previous)
            return QueueStep(QueueOrder(prior, ShuffleRounds(rounds.original, next = ids)), prior.lastIndex)
        }
        val next = if (rounds.next.isEmpty()) order.tracks.shuffled(random).toMutableList()
            else order.arranged(rounds.next).toMutableList()
        if (next.first().id == currentId) java.util.Collections.swap(next, 0, random.nextInt(1, next.size))
        if (next.size > 2 && next == order.tracks) java.util.Collections.swap(next, 0, 1)
        return QueueStep(QueueOrder(next, ShuffleRounds(rounds.original, previous = ids)), 0)
    }
}
