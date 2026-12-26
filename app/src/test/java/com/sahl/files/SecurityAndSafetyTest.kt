package com.sahl.files

import org.junit.Assert.assertArrayEquals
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
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator

class SecurityAndSafetyTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun shizukuPrefixGuardAllowsOnlyAndroidDataAndObbSubdirs() {
        assertTrue(Sh.isSafeAndroidDataOrObb("/storage/emulated/0/Android/data/com.example.app"))
        assertTrue(Sh.isSafeAndroidDataOrObb("/storage/emulated/0/Android/obb/com.example.game"))
        assertFalse(Sh.isSafeAndroidDataOrObb("/storage/emulated/0/Android/data"))
        assertFalse(Sh.isSafeAndroidDataOrObb("/storage/emulated/0/Android/data/"))
        assertFalse(Sh.isSafeAndroidDataOrObb("/storage/emulated/0/Android/data/.."))
        assertFalse(Sh.isSafeAndroidDataOrObb("/storage/emulated/0/Android/data/com.foo/../../DCIM"))
        assertFalse(Sh.isSafeAndroidDataOrObb("/storage/emulated/0/DCIM/Camera"))
        assertFalse(Sh.isSafeAndroidDataOrObb("/"))
    }

    @Test
    fun cleanNameEnforcesUtf8ByteLimitAndTrimsFat32TrailingChars() {
        val longArabic = "تقرير_فحص_المختبر_الشهري_".repeat(12) + ".pdf"
        val cleaned = Fs.cleanName(longArabic)
        assertTrue(
            "Expected <= 240 UTF-8 bytes, got ${cleaned.toByteArray(Charsets.UTF_8).size}",
            cleaned.toByteArray(Charsets.UTF_8).size <= 240
        )
        assertTrue("Extension must be preserved: $cleaned", cleaned.endsWith(".pdf"))

        assertEquals("notes", Fs.cleanName("notes...   "))
        assertEquals("file", Fs.cleanName("...   "))
    }

    @Test
    fun cleanEngineFalsePositiveGuardsProtectUserFiles() {
        val root = tmp.root.absolutePath
        val now = 1_700_000_000_000L

        val zero = File(tmp.root, "marker.txt").apply { createNewFile() }
        val zeroRes = CleanEngine.classifyJunk(zero, 0L, now, root)
        assertNotNull(zeroRes)
        assertFalse("0-byte user files must not be auto-checked", zeroRes!!.second)

        assertNull(CleanEngine.classifyJunk(File(tmp.root, ".gitkeep"), 0L, now, root))
        assertNull(CleanEngine.classifyJunk(File(tmp.root, ".nomedia"), 0L, now, root))

        val activeDl = File(tmp.root, "video.mp4.crdownload").apply {
            writeBytes(ByteArray(128))
            setLastModified(now - 3600_000L)
        }
        assertNull("Active .crdownload must be ignored", CleanEngine.classifyJunk(activeDl, 128L, now, root))

        val staleDl = File(tmp.root, "old.part").apply {
            writeBytes(ByteArray(128))
            setLastModified(now - 48L * 3600_000L)
        }
        val staleRes = CleanEngine.classifyJunk(staleDl, 128L, now, root)
        assertNotNull(staleRes)
        assertFalse(staleRes!!.second)

        val logFile = File(tmp.root, "debug.log").apply { writeText("hi") }
        val logRes = CleanEngine.classifyJunk(logFile, 2L, now, root)
        assertNotNull(logRes)
        assertFalse(logRes!!.second)

        val thumbs = File(tmp.root, "Thumbs.db").apply { writeBytes(ByteArray(16)) }
        val thumbsRes = CleanEngine.classifyJunk(thumbs, 16L, now, root)
        assertNotNull(thumbsRes)
        assertTrue(thumbsRes!!.second)
    }

    @Test
    fun duplicateKeepPriorityPrefersDcimOverDownloadAndWhatsAppSent() {
        val dcim = CleanEngine.duplicateKeepPriority("/storage/emulated/0/DCIM/Camera/IMG_1.jpg")
        val dl = CleanEngine.duplicateKeepPriority("/storage/emulated/0/Download/IMG_1.jpg")
        val waSent = CleanEngine.duplicateKeepPriority("/storage/emulated/0/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/Sent/IMG_1.jpg")
        assertTrue(dcim < dl)
        assertTrue(dl < waSent)
    }

    @Test
    fun batchRenameRefusesToOverwriteExternalFileInPass2() {
        val dir = tmp.newFolder("br_ext_clash")
        val a = File(dir, "a.txt").apply { writeText("ORIG_A") }
        val existing = File(dir, "target.txt").apply { writeText("EXTERNAL_SAFE") }

        val ok = BatchRename.executeTwoPass(listOf(a to existing.name))
        assertFalse("Must refuse to overwrite pre-existing target.txt", ok)
        assertEquals("ORIG_A", a.readText())
        assertEquals("EXTERNAL_SAFE", existing.readText())
    }

    @Test
    fun zipListEnforcesMaxEntryLimit() {
        val zipFile = File(tmp.root, "list_limit.zip")
        ZipOutputStream(zipFile.outputStream()).use { z ->
            for (i in 1..5) {
                z.putNextEntry(ZipEntry("f$i.txt"))
                z.write("x".toByteArray())
                z.closeEntry()
            }
        }
        try {
            Zip.list(zipFile, maxEntries = 3)
            fail("Expected ArchiveLimitException")
        } catch (_: Zip.ArchiveLimitException) {
            // Expected
        }
    }

    @Test
    fun lanChunkedParserDecodesValidAndRejectsMaliciousHeaders() {
        val valid = "5\r\nHello\r\n6\r\n World\r\n0\r\n\r\n".toByteArray()
        val decoded = Lan.Chunked(ByteArrayInputStream(valid)).readBytes().toString(Charsets.UTF_8)
        assertEquals("Hello World", decoded)

        val negative = "-5\r\nabcde\r\n0\r\n\r\n".toByteArray()
        try {
            Lan.Chunked(ByteArrayInputStream(negative)).readBytes()
            fail("Expected IOException for negative chunk size")
        } catch (_: IOException) {
            // Expected
        }

        val hugeHeader = ("A".repeat(2048) + "\r\n").toByteArray()
        try {
            Lan.Chunked(ByteArrayInputStream(hugeHeader)).readBytes()
            fail("Expected IOException for oversized chunk header")
        } catch (_: IOException) {
            // Expected
        }
    }

    @Test
    fun lanPrivateHostFilterAllowsOnlyPrivateAndLoopback() {
        assertTrue(Lan.isPrivateLanHost("192.168.1.42"))
        assertTrue(Lan.isPrivateLanHost("10.0.0.5"))
        assertTrue(Lan.isPrivateLanHost("127.0.0.1"))
        assertFalse(Lan.isPrivateLanHost("8.8.8.8"))
        assertFalse(Lan.isPrivateLanHost("1.1.1.1"))
    }

    @Test
    fun updaterSemverComparisonHandlesMajorBumpsProperly() {
        assertEquals(listOf(2, 0), Updater.parseVersionTuple("v2.0"))
        assertTrue(Updater.isNewerVersion("v2.0", "1.40", 40))
        assertTrue(Updater.isNewerVersion("v1.41", "1.40", 40))
        assertFalse(Updater.isNewerVersion("v1.40", "1.40", 40))
        assertFalse(Updater.isNewerVersion("v1.39", "1.40", 40))
        assertFalse(Updater.isTrustedApkUrl("not-a-url"))
    }

    @Test
    fun vaultEncryptDecryptRoundTripAndTamperRejection() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val plain = "Sahl Files encrypted payload — سري للغاية 12345".toByteArray(Charsets.UTF_8)
        val aad1 = "item-1".toByteArray(Charsets.UTF_8)
        val aad2 = "item-2".toByteArray(Charsets.UTF_8)

        val cipherBytes = Vault.seal(key, plain, aad1)
        assertArrayEquals(plain, Vault.open(key, cipherBytes, aad1))

        assertTrue(runCatching { Vault.open(key, cipherBytes, aad2) }.isFailure)

        val tampered = cipherBytes.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertTrue(runCatching { Vault.open(key, tampered, aad1) }.isFailure)
    }
}
