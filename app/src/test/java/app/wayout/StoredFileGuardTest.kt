// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import app.wayout.engine.StoredFileGuard
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stored-file bounds: a capped read refuses past its cap
 * instead of holding the file whole, a corrupt backup copy
 * truncates at the cap, and corrupt backups prune to the
 * newest few so repeated corruption cannot accumulate.
 */
class StoredFileGuardTest {

    private fun tempDir(): File =
        java.nio.file.Files.createTempDirectory("stored-guard").toFile()

    @Test
    fun cappedReadRefusesPastCap() {
        val dir = tempDir()
        val file = File(dir, "store.json")
        file.writeText("x".repeat(100))
        assertEquals(100, StoredFileGuard.readTextCapped(file, 100)?.length)
        assertNull(StoredFileGuard.readTextCapped(file, 99))
        assertNull(StoredFileGuard.readTextCapped(File(dir, "missing"), 100))
    }

    @Test
    fun corruptCopyTruncatesAtCap() {
        val dir = tempDir()
        val file = File(dir, "store.json")
        file.writeText("y".repeat(1000))
        val backup = File(dir, "store.json.corrupt")
        assertTrue(StoredFileGuard.copyCapped(file, backup, 128))
        assertEquals(128L, backup.length())
        // An existing backup is never overwritten.
        assertFalse(StoredFileGuard.copyCapped(file, backup, 128))
        assertEquals(128L, backup.length())
    }

    @Test
    fun corruptBackupsPruneToNewestFew() {
        val dir = tempDir()
        val names = listOf(
            "store.json.corrupt", "store.json.corrupt-2",
            "store.json.corrupt-3", "store.json.corrupt-4",
            "store.json.corrupt-5",
        )
        names.forEachIndexed { index, name ->
            val f = File(dir, name)
            f.writeText("z")
            f.setLastModified(1_000L + index * 1_000L)
        }
        File(dir, "store.json").writeText("{}")
        File(dir, "other.json.corrupt").writeText("z")
        StoredFileGuard.pruneCorruptBackups(dir, "store.json", keep = 3)
        val left = dir.listFiles()!!.map { it.name }.toSet()
        assertEquals(
            setOf(
                "store.json", "other.json.corrupt",
                "store.json.corrupt-3", "store.json.corrupt-4",
                "store.json.corrupt-5",
            ),
            left,
        )
    }
}
