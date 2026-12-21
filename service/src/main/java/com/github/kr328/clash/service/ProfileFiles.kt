package com.github.kr328.clash.service

import java.io.File
import java.io.IOException
import java.util.UUID

/** Same-volume directory switch. Room's generation tells recovery which side committed. */
internal class ProfileFiles(private val root: File) {
    private val journal = File(root, "profile-transactions")
    private fun live(id: UUID) = File(root, "imported/$id")

    private fun move(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("Unable to switch profile directory")
    }

    private fun discard(file: File) {
        if (file.exists() && !file.deleteRecursively()) throw IOException("Profile cleanup failed")
    }

    fun recover(generation: (UUID) -> String?) {
        for (entry in journal.listFiles().orEmpty()) {
            if (entry.name.startsWith("done-")) {
                entry.deleteRecursively()
                continue
            }
            val id = UUID.fromString(entry.name.substringBefore('.'))
            val token = entry.name.substringAfter('.')
            val target = live(id)
            val backup = entry.resolve("old")
            if (generation(id) != token) {
                if (backup.exists()) {
                    discard(target)
                    move(backup, target)
                } else if (entry.resolve("first").exists()) {
                    discard(target)
                }
            }
            discard(entry)
        }
    }

    suspend fun install(id: UUID, staged: File, commit: suspend (String) -> Unit) {
        require(staged.resolve("config.yaml").isFile) { "Missing validated configuration" }
        val target = live(id)
        target.parentFile!!.mkdirs()
        check(journal.listFiles().orEmpty().none { it.name.startsWith("$id.") }) {
            "Profile recovery required"
        }
        val token = UUID.randomUUID().toString()
        val entry = journal.resolve("$id.$token")
        check(entry.mkdirs()) { "Cannot create profile journal" }
        val backup = entry.resolve("old")
        try {
            if (target.exists()) move(target, backup)
            else check(entry.resolve("first").createNewFile())
            move(staged, target)
            commit(token)
        } catch (failure: Throwable) {
            // Leave the journal intact if rollback itself cannot finish.
            if (backup.exists()) {
                discard(target)
                move(backup, target)
            } else if (entry.resolve("first").exists()) {
                discard(target)
            }
            discard(entry)
            throw failure
        }
        // A committed generation is authoritative even if cleanup needs a later retry.
        val done = journal.resolve("done-$token")
        if (entry.renameTo(done)) done.deleteRecursively()
    }
}
