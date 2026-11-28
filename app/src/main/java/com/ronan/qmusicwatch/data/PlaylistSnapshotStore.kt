package com.ronan.qmusicwatch.data

import com.ronan.qmusicwatch.model.CollectionDetail
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path.Companion.toOkioPath

/** Per-playlist metadata, separate from audio downloads and existing account snapshots. */
internal class PlaylistSnapshotStore(private val directory: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    suspend fun read(account: String, key: String): CollectionDetail? = onFile(account, key, ::readSnapshot)

    suspend fun save(account: String, key: String, detail: CollectionDetail) =
        onFile(account, key) { writeSnapshot(it, detail) }

    suspend fun update(account: String, key: String, transform: (CollectionDetail) -> CollectionDetail) =
        onFile(account, key) { file -> readSnapshot(file)?.let { writeSnapshot(file, transform(it)) } }

    suspend fun delete(account: String, key: String) = onFile(account, key) { file ->
        FileSystem.SYSTEM.delete(file.toOkioPath())
        temporaryFile(file).delete()
    }

    private suspend fun <T> onFile(account: String, key: String, block: (File) -> T): T =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val name = MessageDigest.getInstance("SHA-256").digest("$account\u0000$key".encodeToByteArray())
                    .joinToString("") { "%02x".format(it) }
                block(File(directory, "$name.json"))
            }
        }

    private fun readSnapshot(file: File): CollectionDetail? = try {
        json.decodeFromString<CollectionDetail>(file.readText())
    } catch (_: FileNotFoundException) {
        null
    } catch (_: SerializationException) {
        null
    }

    private fun writeSnapshot(file: File, detail: CollectionDetail) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建歌单记录目录")
        val bytes = json.encodeToString(detail).encodeToByteArray()
        val temp = temporaryFile(file)
        try {
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            FileSystem.SYSTEM.atomicMove(temp.toOkioPath(), file.toOkioPath())
        } finally {
            temp.delete()
        }
    }

    private fun temporaryFile(file: File): File = File(directory, "${file.name}.tmp")
}
