package com.sahl.files

import android.content.Context
import com.github.junrar.Archive
import com.github.junrar.exception.UnsupportedRarV5Exception
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Archive Pro: browse, extract, and create ZIP (including AES/ZipCrypto password-protected),
 * plus browse & extract 7z, RAR, TAR, TAR.GZ, TGZ, GZ, and TAR.XZ.
 */
object Zip {
    class Entry(val name: String, val size: Long, val dir: Boolean, val encrypted: Boolean = false)
    class PasswordRequiredException : Exception("Password required or incorrect")
    class UnsupportedArchiveException(msg: String) : Exception(msg)

    private val zipExts = setOf("zip", "jar", "epub", "apks", "xapk")
    private val archiveExts = zipExts + setOf("7z", "rar", "tar", "gz", "tgz", "xz", "txz")

    fun isArchive(f: File): Boolean = f.isFile && f.extension.lowercase() in archiveExts
    fun isZip(f: File): Boolean = isArchive(f)

    private fun isTarLike(f: File): Boolean {
        val n = f.name.lowercase()
        return n.endsWith(".tar") || n.endsWith(".tar.gz") || n.endsWith(".tgz") || n.endsWith(".tar.xz") || n.endsWith(".txz")
    }

    private fun cleanEntryPath(raw: String): String =
        raw.replace('\\', '/').split('/').filter { it.isNotBlank() && it != "." && it != ".." }.joinToString("/")

    private fun openZip4j(f: File, password: String?): ZipFile {
        val charsets = listOf(Charsets.UTF_8, runCatching { Charset.forName("windows-1256") }.getOrNull()).filterNotNull()
        var last: Exception? = null
        for (cs in charsets) {
            try {
                val zf = ZipFile(f)
                zf.charset = cs
                if (!password.isNullOrEmpty()) zf.setPassword(password.toCharArray())
                zf.fileHeaders
                return zf
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("bad zip")
    }

    fun list(f: File, password: String? = null): List<Entry> {
        val ext = f.extension.lowercase()
        return when {
            ext in zipExts -> {
                val zf = openZip4j(f, password)
                val headers = zf.fileHeaders
                if (headers.any { it.isEncrypted } && password.isNullOrEmpty()) throw PasswordRequiredException()
                if (!password.isNullOrEmpty() && headers.any { it.isEncrypted && !it.isDirectory }) {
                    // Verify password on first encrypted file entry
                    val first = headers.first { it.isEncrypted && !it.isDirectory }
                    try {
                        zf.getInputStream(first).use { it.read(ByteArray(64)) }
                    } catch (e: ZipException) {
                        if (e.type == ZipException.Type.WRONG_PASSWORD) throw PasswordRequiredException()
                    }
                }
                headers.map { Entry(it.fileName, it.uncompressedSize.coerceAtLeast(0L), it.isDirectory, it.isEncrypted) }
            }
            ext == "7z" -> {
                val b = SevenZFile.Builder().setFile(f)
                if (!password.isNullOrEmpty()) b.setPassword(password.toCharArray())
                try {
                    b.get().use { sz ->
                        val out = ArrayList<Entry>()
                        while (true) {
                            val e = sz.nextEntry ?: break
                            out.add(Entry(e.name, e.size.coerceAtLeast(0L), e.isDirectory))
                        }
                        out
                    }
                } catch (e: org.apache.commons.compress.PasswordRequiredException) {
                    throw PasswordRequiredException()
                }
            }
            ext == "rar" -> {
                try {
                    Archive(f).use { arc ->
                        if (arc.isEncrypted && password.isNullOrEmpty()) throw PasswordRequiredException()
                        arc.fileHeaders.map { fh ->
                            Entry(fh.fileName.replace('\\', '/'), fh.fullUnpackSize.coerceAtLeast(0L), fh.isDirectory, fh.isEncrypted)
                        }
                    }
                } catch (_: UnsupportedRarV5Exception) {
                    throw UnsupportedArchiveException(t("RAR5 format is not supported", "صيغة RAR5 غير مدعومة"))
                }
            }
            isTarLike(f) -> {
                openTarStream(f).use { tar ->
                    val out = ArrayList<Entry>()
                    while (true) {
                        val e = tar.nextEntry ?: break
                        out.add(Entry(e.name, e.size.coerceAtLeast(0L), e.isDirectory))
                    }
                    out
                }
            }
            ext == "gz" || ext == "xz" -> {
                listOf(Entry(f.nameWithoutExtension.ifEmpty { "file" }, f.length(), false))
            }
            else -> throw UnsupportedArchiveException(t("Unsupported archive format", "صيغة أرشيف غير مدعومة"))
        }
    }

    private fun openTarStream(f: File): TarArchiveInputStream {
        val n = f.name.lowercase()
        val raw: InputStream = BufferedInputStream(f.inputStream(), 256 * 1024)
        val decompressed: InputStream = when {
            n.endsWith(".tar.gz") || n.endsWith(".tgz") -> GzipCompressorInputStream(raw)
            n.endsWith(".tar.xz") || n.endsWith(".txz") -> XZCompressorInputStream(raw)
            else -> raw
        }
        return TarArchiveInputStream(decompressed)
    }

    /** Extracts all entries (or only [only]) into [dest]. Never writes outside [dest]. Returns files written. */
    fun extract(
        f: File,
        dest: File,
        only: Set<String>? = null,
        password: String? = null,
        isCancelled: () -> Boolean = { false },
        waitIfPaused: () -> Unit = {},
        tick: (String, Long) -> Unit
    ): Int {
        dest.mkdirs()
        val root = dest.canonicalPath + File.separator
        var done = 0L
        var count = 0
        val buf = ByteArray(256 * 1024)
        val ext = f.extension.lowercase()

        fun copyStream(inp: InputStream, out: File, mtime: Long): Boolean {
            out.parentFile?.mkdirs()
            val target = if (out.exists()) Fs.freeName(out.parentFile!!, out.name) else out
            try {
                target.outputStream().use { o ->
                    while (true) {
                        waitIfPaused()
                        if (isCancelled()) {
                            try { o.close() } catch (_: Exception) {}
                            target.delete()
                            return false
                        }
                        val n = inp.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        done += n
                        tick(target.name, done)
                    }
                }
                if (mtime > 0) target.setLastModified(mtime)
                return true
            } catch (e: Exception) {
                target.delete()
                throw e
            }
        }

        when {
            ext in zipExts -> {
                val zf = openZip4j(f, password)
                for (fh in zf.fileHeaders) {
                    if (isCancelled()) break
                    if (only != null && fh.fileName !in only) continue
                    val clean = cleanEntryPath(fh.fileName)
                    if (clean.isEmpty()) continue
                    val out = File(dest, clean)
                    if (!out.canonicalPath.startsWith(root)) continue
                    if (fh.isDirectory) { out.mkdirs(); continue }
                    if (fh.isEncrypted && password.isNullOrEmpty()) throw PasswordRequiredException()
                    try {
                        zf.getInputStream(fh).use { inp ->
                            if (copyStream(inp, out, fh.lastModifiedTimeEpoch)) count++
                        }
                    } catch (e: ZipException) {
                        if (e.type == ZipException.Type.WRONG_PASSWORD) throw PasswordRequiredException()
                        throw e
                    }
                }
            }
            ext == "7z" -> {
                val b = SevenZFile.Builder().setFile(f)
                if (!password.isNullOrEmpty()) b.setPassword(password.toCharArray())
                try {
                    b.get().use { sz ->
                        while (!isCancelled()) {
                            val e = sz.nextEntry ?: break
                            if (only != null && e.name !in only) continue
                            val clean = cleanEntryPath(e.name)
                            if (clean.isEmpty()) continue
                            val out = File(dest, clean)
                            if (!out.canonicalPath.startsWith(root)) continue
                            if (e.isDirectory) { out.mkdirs(); continue }
                            val inp = sz.getInputStream(e)
                            if (copyStream(inp, out, if (e.hasLastModifiedDate) e.lastModifiedDate.time else 0L)) count++
                        }
                    }
                } catch (e: org.apache.commons.compress.PasswordRequiredException) {
                    throw PasswordRequiredException()
                }
            }
            ext == "rar" -> {
                try {
                    Archive(f).use { arc ->
                        if (arc.isEncrypted && password.isNullOrEmpty()) throw PasswordRequiredException()
                        while (!isCancelled()) {
                            val fh = arc.nextFileHeader() ?: break
                            val name = fh.fileName.replace('\\', '/')
                            if (only != null && name !in only && fh.fileName !in only) continue
                            val clean = cleanEntryPath(name)
                            if (clean.isEmpty()) continue
                            val out = File(dest, clean)
                            if (!out.canonicalPath.startsWith(root)) continue
                            if (fh.isDirectory) { out.mkdirs(); continue }
                            arc.getInputStream(fh).use { inp ->
                                if (copyStream(inp, out, fh.mTime?.time ?: 0L)) count++
                            }
                        }
                    }
                } catch (_: UnsupportedRarV5Exception) {
                    throw UnsupportedArchiveException(t("RAR5 format is not supported", "صيغة RAR5 غير مدعومة"))
                }
            }
            isTarLike(f) -> {
                openTarStream(f).use { tar ->
                    while (!isCancelled()) {
                        val e = tar.nextEntry ?: break
                        if (only != null && e.name !in only) continue
                        val clean = cleanEntryPath(e.name)
                        if (clean.isEmpty()) continue
                        val out = File(dest, clean)
                        if (!out.canonicalPath.startsWith(root)) continue
                        if (e.isDirectory) { out.mkdirs(); continue }
                        if (copyStream(tar, out, e.lastModifiedDate.time)) count++
                    }
                }
            }
            ext == "gz" || ext == "xz" -> {
                val outName = f.nameWithoutExtension.ifEmpty { "file" }
                val out = File(dest, Fs.cleanName(outName))
                if (out.canonicalPath.startsWith(root)) {
                    val raw = BufferedInputStream(f.inputStream(), 256 * 1024)
                    val inp = if (ext == "gz") GzipCompressorInputStream(raw) else XZCompressorInputStream(raw)
                    inp.use { if (copyStream(it, out, f.lastModified())) count++ }
                }
            }
        }
        return count
    }

    /** Extracts a single entry to app cache for quick preview. */
    fun extractSingleToCache(c: Context, f: File, entryName: String, password: String? = null): File? {
        val dir = File(c.cacheDir, "archive_preview/${f.name.hashCode()}").apply { mkdirs() }
        val clean = cleanEntryPath(entryName)
        val expected = File(dir, clean)
        if (expected.exists() && expected.isFile) expected.delete()
        val n = extract(f, dir, only = setOf(entryName), password = password) { _, _ -> }
        return if (n > 0 && expected.exists()) expected else null
    }

    /** Puts [src] (files and folders) into one new zip [target], optionally AES-256 encrypted. */
    fun create(
        src: List<File>,
        target: File,
        password: String? = null,
        isCancelled: () -> Boolean = { false },
        waitIfPaused: () -> Unit = {},
        tick: (String, Long) -> Unit
    ) {
        var done = 0L
        val buf = ByteArray(256 * 1024)
        if (!password.isNullOrEmpty()) {
            val zf = ZipFile(target, password.toCharArray())
            val params = ZipParameters().apply {
                isEncryptFiles = true
                encryptionMethod = EncryptionMethod.AES
                aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
            }
            for (s in src) {
                if (isCancelled()) return
                val base = s.parentFile?.absolutePath?.length?.plus(1) ?: 0
                val files = if (s.isDirectory) s.walkTopDown().filter { it.isFile && it.absolutePath != target.absolutePath }.toList() else listOf(s)
                for (f in files) {
                    if (isCancelled()) return
                    val rel = if (s.isDirectory) f.absolutePath.substring(base) else f.name
                    params.fileNameInZip = rel
                    params.lastModifiedFileTime = f.lastModified()
                    val tracked = object : FilterInputStream(f.inputStream().buffered(256 * 1024)) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            waitIfPaused()
                            if (isCancelled()) throw java.io.InterruptedIOException("cancelled")
                            val n = super.read(b, off, len)
                            if (n > 0) { done += n; tick(f.name, done) }
                            return n
                        }
                    }
                    tracked.use { zf.addStream(it, params) }
                }
            }
            return
        }

        ZipOutputStream(target.outputStream().buffered(256 * 1024), Charsets.UTF_8).use { z ->
            for (s in src) {
                if (isCancelled()) return
                if (s.isDirectory) {
                    val base = s.parentFile?.absolutePath?.length?.plus(1) ?: 0
                    for (f in s.walkTopDown()) {
                        if (isCancelled()) return
                        if (f.absolutePath == target.absolutePath) continue
                        val rel = f.absolutePath.substring(base) + if (f.isDirectory) "/" else ""
                        z.putNextEntry(ZipEntry(rel).apply { time = f.lastModified() })
                        if (f.isFile) f.inputStream().use { i ->
                            while (true) {
                                waitIfPaused()
                                if (isCancelled()) return
                                val n = i.read(buf); if (n < 0) break
                                z.write(buf, 0, n); done += n; tick(f.name, done)
                            }
                        }
                        z.closeEntry()
                    }
                } else {
                    z.putNextEntry(ZipEntry(s.name).apply { time = s.lastModified() })
                    s.inputStream().use { i ->
                        while (true) {
                            waitIfPaused()
                            if (isCancelled()) return
                            val n = i.read(buf); if (n < 0) break
                            z.write(buf, 0, n); done += n; tick(s.name, done)
                        }
                    }
                    z.closeEntry()
                }
            }
        }
    }
}
