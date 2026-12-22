// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import java.io.File

/**
 * Bounds for stored files this app reads back: saved exits,
 * subscriptions, the cleanness cache, the learned network
 * store, geo stamps and journals, the log salt.
 *
 * A length check before readText is not a cap: the file can
 * grow between the check and the read, and readText itself
 * holds the whole file however large it stands. These reads
 * stream at most cap plus one byte and refuse past it, so a
 * torn, foreign or hostile stored file costs bounded memory
 * however it arrived.
 *
 * Corrupt backups are bounded the same way. The backup copy
 * truncates at the store's own load cap (the head of the
 * file is the evidence; the tail of an oversized file is
 * not worth unbounded disk), and only the newest few corrupt
 * backups per store survive, so repeated corruption cannot
 * accumulate copies without limit. A truncated backup still
 * counts as backed up: the persist discipline that waits on
 * the copy must not wedge forever on a file too large to
 * copy whole.
 */
internal object StoredFileGuard {

    /** Corrupt backups kept per store, newest first. */
    const val MAX_CORRUPT_BACKUPS = 3

    /**
     * The file's text, or null when it is missing, unreadable,
     * or larger than [maxBytes]. Reads at most maxBytes + 1
     * bytes, so the cap holds even if the file grows mid-read.
     */
    fun readTextCapped(file: File, maxBytes: Long): String? {
        if (!file.isFile || maxBytes < 0) return null
        return runCatching {
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                val out = java.io.ByteArrayOutputStream()
                var total = 0L
                while (true) {
                    val want = minOf(
                        buffer.size.toLong(),
                        maxBytes + 1 - total,
                    ).toInt()
                    if (want <= 0) return@use null
                    val n = input.read(buffer, 0, want)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) return@use null
                    out.write(buffer, 0, n)
                }
                out.toByteArray().toString(Charsets.UTF_8)
            }
        }.getOrNull()
    }

    /**
     * Copies at most [maxBytes] of [file] to [backup], which
     * must not exist. True when the copy landed, truncated or
     * whole; a partial copy from a failed write is removed
     * and reads as failure, so callers keep their
     * persist-waits-for-backup discipline.
     */
    fun copyCapped(file: File, backup: File, maxBytes: Long): Boolean {
        if (!file.isFile || backup.exists()) return false
        val copied = runCatching {
            file.inputStream().use { input ->
                backup.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var remaining = maxBytes
                    while (remaining > 0) {
                        val n = input.read(
                            buffer, 0,
                            minOf(buffer.size.toLong(), remaining).toInt(),
                        )
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        remaining -= n
                    }
                }
            }
            true
        }.getOrDefault(false)
        if (!copied) runCatching { backup.delete() }
        return copied
    }

    /**
     * Deletes all but the newest [keep] corrupt backups of one
     * store: files named "<baseName>.corrupt" or
     * "<baseName>.corrupt-<suffix>" beside the store. Called
     * after a fresh backup lands, so the bound holds however
     * often corruption repeats across restarts.
     */
    fun pruneCorruptBackups(
        dir: File?,
        baseName: String,
        keep: Int = MAX_CORRUPT_BACKUPS,
    ) {
        if (dir == null) return
        runCatching {
            val prefix = "$baseName.corrupt"
            dir.listFiles()
                ?.filter {
                    it.isFile && (it.name == prefix ||
                        it.name.startsWith("$prefix-"))
                }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(keep.coerceAtLeast(0))
                ?.forEach { it.delete() }
        }
    }
}
