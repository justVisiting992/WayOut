// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Provenance contract (user order 2026-12-20, after the
 * ZedSecure rename theft): ancestry must be impossible to
 * erase quietly. LICENSE, NOTICE, TRADEMARKS.md, FORKING.md
 * and AGENTS.md exist at the root, every source file the
 * project owns carries its SPDX header, and the About fork
 * passport strings stay in the app. A renamed clone must
 * delete this test by name to strip them, which is exactly
 * the evidence trail. Honest forks update the passport
 * fields and pass; nothing here gates function.
 */
class ProvenanceTest {

    private fun root(): File {
        // Unit tests run from the app module in CI and from
        // the repo root in local harnesses; walk up to LICENSE.
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            if (File(dir, "LICENSE").exists() &&
                File(dir, "app/src/main").exists()
            ) {
                return dir
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${File(".").absolutePath}")
    }

    @Test
    fun rootProvenanceFilesExist() {
        val root = root()
        for (name in listOf(
            "LICENSE", "NOTICE", "TRADEMARKS.md", "FORKING.md",
            "AGENTS.md",
        )) {
            assertTrue(name, File(root, name).exists())
        }
        val notice = File(root, "NOTICE").readText()
        assertTrue(notice.contains("AGPL-3.0-only"))
        assertTrue(
            notice.contains("github.com/justVisiting992/WayOut"),
        )
    }

    @Test
    fun everyOwnedSourceCarriesSpdxHeader() {
        val root = root()
        val owned = mutableListOf<File>()
        for (base in listOf(
            "app/src/main/java", "app/src/test/java", "scripts",
        )) {
            File(root, base).walkTopDown()
                .filter { it.isFile }
                .filter {
                    it.extension in listOf("kt", "sh") &&
                        it.name != "pins.env"
                }
                .forEach { owned += it }
        }
        for (name in listOf(
            "build.gradle.kts", "settings.gradle.kts",
            "app/build.gradle.kts",
        )) {
            owned += File(root, name)
        }
        assertTrue("owned sources found", owned.size > 40)
        // Every file carries an SPDX line; WayOut's own
        // package carries AGPL, the vendored Zeptun and hev
        // shims keep their upstream MIT line, never ours.
        val missing = owned.filter { file ->
            val text = file.readText()
            !text.contains("SPDX-License-Identifier:") ||
                (file.path.contains("app/wayout") &&
                    !text.contains(
                        "SPDX-License-Identifier: AGPL-3.0-only",
                    ))
        }
        assertEquals(
            "missing SPDX header: " +
                missing.joinToString { it.name },
            0, missing.size,
        )
    }

    @Test
    fun aboutPassportStaysInApp() {
        val main = File(
            root(),
            "app/src/main/java/app/wayout/MainActivity.kt",
        ).readText()
        assertTrue(main.contains("PROVENANCE"))
        assertTrue(main.contains("Provenance.SOURCE_URL"))
        assertTrue(main.contains("Different signing identity"))
        assertEquals(
            "https://github.com/justVisiting992/WayOut",
            Provenance.SOURCE_URL,
        )
        assertEquals("AGPL-3.0-only", Provenance.LICENSE_ID)
    }

    @Test
    fun officialCertCompareIsNeutralAndExact() {
        assertTrue(
            Provenance.isOfficialCert(Provenance.OFFICIAL_CERT_SHA256),
        )
        assertTrue(
            Provenance.isOfficialCert(
                Provenance.OFFICIAL_CERT_SHA256.uppercase()
                    .chunked(2).joinToString(":"),
            ),
        )
        assertFalse(Provenance.isOfficialCert(null))
        assertFalse(Provenance.isOfficialCert(""))
        assertFalse(
            Provenance.isOfficialCert(
                "0000000000000000000000000000000000000000000000000000000000000000",
            ),
        )
    }
}
