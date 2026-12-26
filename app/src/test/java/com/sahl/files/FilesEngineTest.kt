package com.sahl.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator

class FilesEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // ---------------------------------------------------------------- Fs.transfer & symlinks

    @Test
    fun transferOverwritePreservesExistingWhenCancelled() {
        val srcDir = tmp.newFolder("src")
        val dstDir = tmp.newFolder("dst")
        val srcFile = File(srcDir, "doc.txt").apply { writeText("NEW_CONTENT_123456") }
        val dstFile = File(dstDir, "doc.txt").apply { writeText("ORIGINAL_SAFE_CONTENT") }

        var cancel = false
        val ok = Fs.transfer(
            src = listOf(srcFile),
            dstDir = dstDir,
            move = false,
            isCancelled = { cancel },
            conflictResolver = { _, _ -> ConflictAction.OVERWRITE }
        ) { _, _ ->
            // Cancel mid-copy after first chunk is written to temp
            cancel = true
        }

        assertFalse("Cancelled transfer must return false", ok)
        assertTrue("Existing target must still exist", dstFile.exists())
        assertEquals("Existing target must be untouched", "ORIGINAL_SAFE_CONTENT", dstFile.readText())
        val leftovers = dstDir.listFiles()?.filter { it.name.startsWith(".sahl_") }.orEmpty()
        assertTrue("No temp/backup files may remain: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun transferOverwriteReplacesCleanlyOnSuccess() {
        val srcDir = tmp.newFolder("src_ok")
        val dstDir = tmp.newFolder("dst_ok")
        val srcFile = File(srcDir, "doc.txt").apply { writeText("UPDATED_DATA") }
        val dstFile = File(dstDir, "doc.txt").apply { writeText("OLD_DATA") }

        val ok = Fs.transfer(
            src = listOf(srcFile),
            dstDir = dstDir,
            move = false,
            conflictResolver = { _, _ -> ConflictAction.OVERWRITE }
        ) { _, _ -> }

        assertTrue(ok)
        assertEquals("UPDATED_DATA", dstFile.readText())
        val leftovers = dstDir.listFiles()?.filter { it.name.startsWith(".sahl_") }.orEmpty()
        assertTrue("No temp/backup files may remain", leftovers.isEmpty())
    }

    @Test
    fun transferRejectsCanonicalSelfSubfolder() {
        val parent = tmp.newFolder("parent")
        val child = File(parent, "child").apply { mkdirs() }
        File(parent, "a.txt").writeText("hello")

        // Direct subfolder
        val okDirect = Fs.transfer(listOf(parent), child, move = false) { _, _ -> }
        assertFalse("Direct self-subfolder transfer must be rejected", okDirect)

        // Non-canonical path with '..' resolving into child
        val dotDotDst = File(child, "../child")
        val okDotDot = Fs.transfer(listOf(parent), dotDotDst, move = false) { _, _ -> }
        assertFalse("Canonical self-subfolder transfer via '..' must be rejected", okDotDot)

        // Symlink pointing inside parent (may require Developer Mode on Windows)
        val linkDir = File(tmp.root, "link_to_child")
        val linkCreated = try {
            Files.createSymbolicLink(linkDir.toPath(), child.toPath())
            true
        } catch (_: java.nio.file.FileSystemException) {
            false
        }
        if (linkCreated) {
            val okSymlink = Fs.transfer(listOf(parent), linkDir, move = false) { _, _ -> }
            assertFalse("Canonical self-subfolder transfer via symlink must be rejected", okSymlink)
        }
    }

    @Test
    fun sizeOfAndCountInDoNotLoopOnSymlinks() {
        val dir = tmp.newFolder("loop_dir")
        File(dir, "file.bin").writeBytes(ByteArray(42))
        val loopLink = File(dir, "self_loop")
        try {
            Files.createSymbolicLink(loopLink.toPath(), dir.toPath())
        } catch (e: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeNoException("Symlink creation requires privilege on Windows", e)
        }

        assertEquals(42L, Fs.sizeOf(dir))
        assertEquals(1, Fs.countIn(dir))
    }

    // ---------------------------------------------------------------- Fs.cleanName / freeName / Long.human()

    @Test
    fun cleanNameSanitizesDangerousCharacters() {
        assertEquals("report.pdf", Fs.cleanName("folder/sub/report.pdf"))
        assertEquals("report.pdf", Fs.cleanName("C:\\Windows\\report.pdf"))
        assertEquals("secret.txt", Fs.cleanName("...secret.txt"))
        assertEquals("ab.txt", Fs.cleanName("a<>:\"|?*b.txt"))
        assertEquals("file", Fs.cleanName("..."))
        assertEquals("file", Fs.cleanName(""))
    }

    @Test
    fun freeNameIncrementsSuffixOnConflict() {
        val dir = tmp.newFolder("free_name")
        val f1 = Fs.freeName(dir, "Book.pdf")
        assertEquals("Book.pdf", f1.name)
        f1.writeText("1")

        val f2 = Fs.freeName(dir, "Book.pdf")
        assertEquals("Book (2).pdf", f2.name)
        f2.writeText("2")

        val f3 = Fs.freeName(dir, "Book.pdf")
        assertEquals("Book (3).pdf", f3.name)
    }

    @Test
    fun longHumanFormatsSizesProperly() {
        assertEquals("0 B", 0L.human())
        assertEquals("512 B", 512L.human())
        assertEquals("1.0 KB", 1024L.human())
        assertEquals("1.5 KB", 1536L.human())
        assertEquals("10 KB", (10L * 1024).human())
        assertEquals("1.0 MB", (1024L * 1024).human())
        assertEquals("2.5 GB", (2_500_000_000L * 1024 / 1000 * 1024 / 1000 * 1024 / 1000).let { (2.5 * 1024 * 1024 * 1024).toLong().human() })
    }

    // ---------------------------------------------------------------- Zip Slip & Zip Bomb

    @Test
    fun zipRejectsZipSlipPaths() {
        val dest = tmp.newFolder("zip_dest")
        assertNull(Zip.safeEntryFile(dest, "../evil.txt"))
        assertNull(Zip.safeEntryFile(dest, "sub/../../evil.txt"))
        assertNull(Zip.safeEntryFile(dest, "/etc/passwd"))
        assertNull(Zip.safeEntryFile(dest, "\\etc\\passwd"))
        assertNull(Zip.safeEntryFile(dest, "..\\evil.txt"))
        assertNull(Zip.safeEntryFile(dest, "C:\\Windows\\evil.txt"))
        assertNotNull(Zip.safeEntryFile(dest, "safe/nested/file.txt"))

        // End-to-end extraction with malicious entries mixed with a legitimate entry
        val zipFile = File(tmp.root, "slip.zip")
        ZipOutputStream(zipFile.outputStream()).use { z ->
            for (name in listOf("../escape.txt", "/abs.txt", "..\\win_escape.txt", "C:\\drive.txt", "ok/good.txt")) {
                z.putNextEntry(ZipEntry(name))
                z.write("payload".toByteArray())
                z.closeEntry()
            }
        }

        val extracted = Zip.extract(zipFile, dest) { _, _ -> }
        assertEquals(1, extracted)
        assertTrue(File(dest, "ok/good.txt").exists())
        assertFalse(File(tmp.root, "escape.txt").exists())
        assertFalse(File(dest, "escape.txt").exists())
        assertFalse(File(dest, "abs.txt").exists())
        assertFalse(File(dest, "win_escape.txt").exists())
        assertFalse(File(dest, "drive.txt").exists())
    }

    @Test
    fun zipEnforcesMaxEntryCountAndCleansPartialOutput() {
        val zipFile = File(tmp.root, "many.zip")
        ZipOutputStream(zipFile.outputStream()).use { z ->
            for (i in 1..6) {
                z.putNextEntry(ZipEntry("f$i.txt"))
                z.write("hi".toByteArray())
                z.closeEntry()
            }
        }
        val dest = tmp.newFolder("many_dest")
        try {
            Zip.extract(zipFile, dest, maxEntries = 3) { _, _ -> }
            fail("Expected ArchiveLimitException for exceeding maxEntries")
        } catch (_: Zip.ArchiveLimitException) {
            // Expected
        }
        assertTrue("Partial extracted files must be cleaned up", dest.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun zipEnforcesMaxUncompressedBytesAndCleansPartialOutput() {
        val zipFile = File(tmp.root, "bomb.zip")
        ZipOutputStream(zipFile.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("a.bin"))
            z.write(ByteArray(1024) { 1 })
            z.closeEntry()
            z.putNextEntry(ZipEntry("b.bin"))
            z.write(ByteArray(4096) { 2 })
            z.closeEntry()
        }
        val dest = tmp.newFolder("bomb_dest")
        try {
            Zip.extract(zipFile, dest, maxBytes = 2048L) { _, _ -> }
            fail("Expected ArchiveLimitException for exceeding maxBytes")
        } catch (_: Zip.ArchiveLimitException) {
            // Expected
        }
        assertTrue("Partial extracted files must be cleaned up", dest.listFiles().orEmpty().isEmpty())
    }

    // ---------------------------------------------------------------- BatchRename

    @Test
    fun batchRenameDetectsConflicts() {
        val dir = tmp.newFolder("br_conflict")
        val a = File(dir, "a.txt").apply { writeText("a") }
        val b = File(dir, "b.txt").apply { writeText("b") }
        val existing = File(dir, "taken.txt").apply { writeText("x") }

        // Duplicate target names
        val dupClashes = BatchRename.findConflicts(listOf(a to "same.txt", b to "SAME.txt"), listOf(a, b))
        assertEquals(setOf(a, b), dupClashes)

        // Clash with existing non-source file
        val extClashes = BatchRename.findConflicts(listOf(a to existing.name, b to "b2.txt"), listOf(a, b))
        assertEquals(setOf(a), extClashes)

        // Swap between two selected sources is NOT a conflict
        val swapClashes = BatchRename.findConflicts(listOf(a to "b.txt", b to "a.txt"), listOf(a, b))
        assertTrue(swapClashes.isEmpty())
    }

    @Test
    fun batchRenameRollsBackOnPass1Failure() {
        val dir = tmp.newFolder("br_rb1")
        val a = File(dir, "a.txt").apply { writeText("A") }
        val b = File(dir, "b.txt").apply { writeText("B") }
        val c = File(dir, "c.txt").apply { writeText("C") }

        var calls = 0
        val ok = BatchRename.executeTwoPass(listOf(a to "x.txt", b to "y.txt", c to "z.txt")) { src, dst ->
            calls++
            if (calls == 2) false else src.renameTo(dst)
        }

        assertFalse(ok)
        assertEquals("A", a.readText())
        assertEquals("B", b.readText())
        assertEquals("C", c.readText())
        val temps = dir.listFiles()?.filter { it.name.startsWith(".sahl_ren_") }.orEmpty()
        assertTrue("No temp files may remain after pass-1 rollback: $temps", temps.isEmpty())
    }

    @Test
    fun batchRenameRollsBackOnPass2Failure() {
        val dir = tmp.newFolder("br_rb2")
        val a = File(dir, "a.txt").apply { writeText("A") }
        val b = File(dir, "b.txt").apply { writeText("B") }

        var calls = 0
        val ok = BatchRename.executeTwoPass(listOf(a to "b.txt", b to "a.txt")) { src, dst ->
            calls++
            // Pass 1 has 2 renames (calls 1, 2); fail on second rename of Pass 2 (call 4)
            if (calls == 4) false else src.renameTo(dst)
        }

        assertFalse(ok)
        assertEquals("A", a.readText())
        assertEquals("B", b.readText())
        val temps = dir.listFiles()?.filter { it.name.startsWith(".sahl_ren_") }.orEmpty()
        assertTrue("No temp files may remain after pass-2 rollback: $temps", temps.isEmpty())
    }

    // ---------------------------------------------------------------- Vault chunk validation

    @Test
    fun vaultValidatesChunkLengthBoundsAndRejectsOversizedHeader() {
        assertFalse(Vault.isValidChunkLength(-1))
        assertFalse(Vault.isValidChunkLength(0))
        assertFalse(Vault.isValidChunkLength(Vault.MIN_CHUNK_BLOB_BYTES - 1))
        assertTrue(Vault.isValidChunkLength(Vault.MIN_CHUNK_BLOB_BYTES))
        assertTrue(Vault.isValidChunkLength(1024 * 1024 + 28))
        assertTrue(Vault.isValidChunkLength(Vault.MAX_CHUNK_BLOB_BYTES))
        assertFalse(Vault.isValidChunkLength(Vault.MAX_CHUNK_BLOB_BYTES + 1))
        assertFalse(Vault.isValidChunkLength(Int.MAX_VALUE))

        // Corrupt stream claiming a 2 GB chunk must be rejected immediately without allocating memory
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val corrupt = ByteArrayOutputStream().apply {
            DataOutputStream(this).use { dos ->
                dos.writeInt(0x7F000000) // ~2.1 GB corrupt length
            }
        }.toByteArray()
        val out = ByteArrayOutputStream()
        val ok = Vault.decryptStream(key, "test-id", ByteArrayInputStream(corrupt), out)
        assertFalse("Corrupt oversized chunk header must be rejected", ok)
        assertEquals(0, out.size())
    }
}
