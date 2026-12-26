package com.sahl.files

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.util.AtomicFile
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID

enum class ConflictAction { OVERWRITE, SKIP, KEEP_BOTH, CANCEL }

object Fs {
    val root: File get() = Environment.getExternalStorageDirectory()
    val received: File get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Sahl Files")
    fun hasAccess() = Environment.isExternalStorageManager()

    private val img = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp")
    private val vid = setOf("mp4", "mkv", "webm", "mov", "3gp", "avi", "m4v")
    private val aud = setOf("mp3", "m4a", "ogg", "wav", "flac", "aac", "opus", "amr")
    fun isImage(f: File) = f.extension.lowercase() in img
    fun isVideo(f: File) = f.extension.lowercase() in vid

    fun isSymlink(f: File): Boolean = try {
        Files.isSymbolicLink(f.toPath())
    } catch (_: Exception) {
        false
    }

    /** Notifies Android MediaStore so Gallery and media apps reflect file changes immediately. */
    fun notifyMediaChanged(context: Context, files: Collection<File>) {
        val paths = files.map { it.absolutePath }.distinct().toTypedArray()
        if (paths.isEmpty()) return
        try {
            MediaScannerConnection.scanFile(context.applicationContext, paths, null, null)
        } catch (_: Exception) {}
    }

    fun icon(f: File): Int = iconRes(f)

    fun iconRes(f: File): Int = if (f.isDirectory) R.drawable.ic_sahl_folder else when (f.extension.lowercase()) {
        in img -> R.drawable.ic_sahl_image
        in vid -> R.drawable.ic_sahl_video
        in aud -> R.drawable.ic_sahl_audio
        "pdf" -> R.drawable.ic_sahl_pdf
        "apk", "apks", "xapk" -> R.drawable.ic_sahl_apk
        "zip", "rar", "7z", "tar", "gz" -> R.drawable.ic_sahl_zip
        "doc", "docx", "odt", "xls", "xlsx", "csv", "ppt", "pptx", "txt", "md" -> R.drawable.ic_sahl_doc
        else -> R.drawable.ic_sahl_file
    }

    fun mime(name: String) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"
    fun mime(f: File) = mime(f.name)

    fun uri(c: Context, f: File): Uri = FileProvider.getUriForFile(c, c.packageName + ".files", f)

    fun open(a: Activity, f: File) {
        try {
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri(a, f), mime(f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            a.startActivity(Intent.createChooser(i, f.name))
        } catch (e: Exception) { a.toast(t("No app can open this file", "لا يوجد تطبيق يفتح هذا الملف")) }
    }

    fun share(a: Activity, files: List<File>) {
        val uris = ArrayList(files.filter { it.isFile }.map { uri(a, it) })
        if (uris.isEmpty()) { a.toast(t("Pick files, not folders", "اختر ملفات وليس مجلدات")); return }
        val i = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = if (files.size == 1) mime(files[0]) else "*/*"
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = ClipData.newRawUri("", uris[0]).also { c -> uris.drop(1).forEach { c.addItem(ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        a.startActivity(Intent.createChooser(i, t("Share", "مشاركة")))
    }

    /** A safe file name: no folders, no hidden/control chars, FAT32-safe trailing chars, and <= 240 UTF-8 bytes. */
    fun cleanName(raw: String): String {
        var n = raw.substringAfterLast('/').substringAfterLast('\\')
            .filter { it >= ' ' && it !in "<>:\"|?*" }
            .trim()
            .trimStart('.')
            .trimEnd('.', ' ')
        if (n.isEmpty()) return "file"
        val ext = if ('.' in n) n.substringAfterLast('.', "") else ""
        val keepExt = if (ext.isNotEmpty() && ext.length < 10 && ext.toByteArray(Charsets.UTF_8).size <= 24) ".$ext" else ""
        val base = if (keepExt.isNotEmpty()) n.dropLast(keepExt.length) else n
        if (n.length > 120 || n.toByteArray(Charsets.UTF_8).size > 240) {
            val maxBytes = 240 - keepExt.toByteArray(Charsets.UTF_8).size
            val sb = StringBuilder()
            var bytes = 0
            for (ch in base) {
                if (sb.length >= 110) break
                val cb = ch.toString().toByteArray(Charsets.UTF_8).size
                if (bytes + cb > maxBytes) break
                sb.append(ch); bytes += cb
            }
            n = (sb.toString().trimEnd('.', ' ').ifEmpty { "file" }) + keepExt
        }
        return n.ifEmpty { "file" }
    }

    /** "Book.pdf" → "Book (2).pdf" when taken, so nothing is ever overwritten. */
    fun freeName(dir: File, name: String): File {
        var f = File(dir, name); var i = 2
        val base = name.substringBeforeLast('.', name); val ext = if (name.contains('.') && !name.startsWith('.')) "." + name.substringAfterLast('.') else ""
        while (f.exists()) { f = File(dir, "$base ($i)$ext"); i++ }
        return f
    }

    fun sizeOf(f: File): Long {
        val visited = HashSet<String>()
        fun walk(cur: File): Long {
            if (isSymlink(cur)) return 0L
            if (!cur.isDirectory) return cur.length()
            val canon = try { cur.canonicalPath } catch (_: Exception) { cur.absolutePath }
            if (!visited.add(canon)) return 0L
            return (cur.listFiles() ?: emptyArray()).sumOf { walk(it) }
        }
        return walk(f)
    }

    fun countIn(f: File): Int {
        val visited = HashSet<String>()
        fun walk(cur: File): Int {
            if (isSymlink(cur)) return 0
            if (!cur.isDirectory) return 1
            val canon = try { cur.canonicalPath } catch (_: Exception) { cur.absolutePath }
            if (!visited.add(canon)) return 0
            return (cur.listFiles() ?: emptyArray()).sumOf { walk(it) }
        }
        return walk(f)
    }

    /** Copies [src] to [dst] with size verification, pause/cancel support, and byte progress. */
    fun copyVerified(
        src: File,
        dst: File,
        isCancelled: () -> Boolean = { false },
        waitIfPaused: () -> Unit = {},
        onBytes: (Long) -> Unit = {}
    ): Boolean {
        val buf = ByteArray(512 * 1024)
        val visited = HashSet<String>()
        fun copyFile(a: File, b: File): Boolean {
            if (isCancelled() || isSymlink(a)) return !isCancelled()
            b.parentFile?.mkdirs()
            var copied = 0L
            try {
                a.inputStream().use { i ->
                    b.outputStream().use { o ->
                        while (true) {
                            waitIfPaused()
                            if (isCancelled()) {
                                try { o.close() } catch (_: Exception) {}
                                b.delete()
                                return false
                            }
                            val n = i.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            copied += n
                            onBytes(n.toLong())
                        }
                    }
                }
                if (isCancelled() || !b.exists() || b.length() != a.length()) {
                    b.delete()
                    return false
                }
                b.setLastModified(a.lastModified())
                return true
            } catch (_: Exception) {
                b.delete()
                return false
            }
        }
        fun copyDir(a: File, b: File): Boolean {
            if (isCancelled()) return false
            if (isSymlink(a)) return true
            val canon = try { a.canonicalPath } catch (_: Exception) { a.absolutePath }
            if (!visited.add(canon)) return true
            if (!b.exists() && !b.mkdirs()) return false
            var allOk = true
            for (c in a.listFiles() ?: emptyArray()) {
                if (isCancelled()) return false
                if (isSymlink(c)) continue
                val childOk = if (c.isDirectory) copyDir(c, File(b, c.name)) else copyFile(c, File(b, c.name))
                if (!childOk) allOk = false
            }
            return allOk && !isCancelled()
        }
        return if (src.isDirectory) copyDir(src, dst) else copyFile(src, dst)
    }

    /** Atomically replaces [existing] with [staged], backing up [existing] and restoring on failure. */
    private fun swapReplace(staged: File, existing: File): Boolean {
        val parent = existing.parentFile ?: return false
        val backup = File(parent, ".sahl_bak_${UUID.randomUUID().toString().take(8)}")
        if (!existing.renameTo(backup)) {
            staged.deleteRecursively()
            return false
        }
        if (staged.renameTo(existing)) {
            backup.deleteRecursively()
            return true
        }
        backup.renameTo(existing)
        staged.deleteRecursively()
        return false
    }

    /** Copies (or moves) [src] into [dstDir]. [tick] gets the file name and bytes done so far. */
    fun transfer(
        src: List<File>,
        dstDir: File,
        move: Boolean,
        isCancelled: () -> Boolean = { false },
        waitIfPaused: () -> Unit = {},
        conflictResolver: ((src: File, existingTarget: File) -> ConflictAction)? = null,
        tick: (String, Long) -> Unit
    ): Boolean {
        var ok = true
        var done = 0L
        val buf = ByteArray(512 * 1024)
        val visited = HashSet<String>()

        fun copyFileToDest(a: File, destFile: File): Boolean {
            if (isCancelled()) return false
            destFile.parentFile?.mkdirs()
            try {
                a.inputStream().use { i ->
                    destFile.outputStream().use { o ->
                        while (true) {
                            waitIfPaused()
                            if (isCancelled()) {
                                try { o.close() } catch (_: Exception) {}
                                destFile.delete()
                                return false
                            }
                            val n = i.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            done += n
                            tick(a.name, done)
                        }
                    }
                }
                if (isCancelled() || !destFile.exists() || destFile.length() != a.length()) {
                    destFile.delete()
                    return false
                }
                destFile.setLastModified(a.lastModified())
                return true
            } catch (_: Exception) {
                destFile.delete()
                return false
            }
        }

        fun copyFileVerified(a: File, b: File, deleteSrc: Boolean): Boolean {
            if (isCancelled()) return false
            if (isSymlink(a)) return true
            val parent = b.parentFile
            if (b.exists() && parent != null) {
                val tmp = File(parent, ".sahl_tmp_${UUID.randomUUID().toString().take(8)}")
                if (!copyFileToDest(a, tmp)) {
                    tmp.delete()
                    return false
                }
                if (!swapReplace(tmp, b)) return false
                if (deleteSrc && !a.delete()) return false
                return true
            }
            if (!copyFileToDest(a, b)) return false
            if (deleteSrc && !a.delete()) return false
            return true
        }

        fun copyAny(a: File, b: File, deleteSrc: Boolean): Boolean {
            if (isCancelled()) return false
            if (isSymlink(a)) return true
            if (a.isDirectory) {
                val canon = try { a.canonicalPath } catch (_: Exception) { a.absolutePath }
                if (!visited.add(canon)) return true
                if (!b.exists() && !b.mkdirs()) return false
                var allOk = true
                for (child in a.listFiles() ?: emptyArray()) {
                    if (isCancelled()) return false
                    if (isSymlink(child)) continue
                    if (!copyAny(child, File(b, child.name), deleteSrc)) allOk = false
                }
                if (deleteSrc && allOk && !isCancelled()) {
                    if (a.listFiles()?.isNotEmpty() == true || !a.delete()) allOk = false
                }
                return allOk && !isCancelled()
            }
            return copyFileVerified(a, b, deleteSrc)
        }

        val dstCanon = try { dstDir.canonicalPath } catch (_: Exception) { dstDir.absolutePath }

        for (s in src) {
            if (isCancelled()) return false
            try {
                val srcCanon = try { s.canonicalPath } catch (_: Exception) { s.absolutePath }
                if (dstCanon == srcCanon || dstCanon.startsWith(srcCanon + File.separator)) {
                    ok = false
                    continue
                }
                val existing = File(dstDir, s.name)
                var overwriteExisting = false
                val target: File = if (existing.exists()) {
                    if (conflictResolver != null) {
                        when (conflictResolver(s, existing)) {
                            ConflictAction.SKIP -> continue
                            ConflictAction.CANCEL -> return false
                            ConflictAction.KEEP_BOTH -> freeName(dstDir, s.name)
                            ConflictAction.OVERWRITE -> {
                                val existingCanon = try { existing.canonicalPath } catch (_: Exception) { existing.absolutePath }
                                if (srcCanon == existingCanon) continue
                                overwriteExisting = true
                                existing
                            }
                        }
                    } else {
                        freeName(dstDir, s.name)
                    }
                } else {
                    existing
                }

                if (overwriteExisting && (!s.isDirectory || existing.isDirectory != s.isDirectory)) {
                    // Safe OVERWRITE: stage to sibling temp first, verify completely, then swap
                    val tmp = File(dstDir, ".sahl_tmp_${UUID.randomUUID().toString().take(8)}")
                    val stagedOk = copyAny(s, tmp, deleteSrc = false)
                    if (!stagedOk || isCancelled()) {
                        tmp.deleteRecursively()
                        if (isCancelled()) return false
                        ok = false
                        continue
                    }
                    if (!swapReplace(tmp, existing)) {
                        ok = false
                        continue
                    }
                    if (move && !s.deleteRecursively()) ok = false
                    continue
                }

                if (move && !target.exists() && s.renameTo(target)) {
                    done += sizeOf(target)
                    tick(target.name, done)
                    continue
                }
                if (!copyAny(s, target, move)) ok = false
            } catch (_: Exception) {
                ok = false
            }
        }
        return ok && !isCancelled()
    }

    /** Every file under [f], with its path relative to f's parent ("Folder/sub/x.jpg"). */
    fun walkFiles(f: File): List<Pair<File, String>> {
        val base = f.parentFile?.absolutePath?.length?.plus(1) ?: 0
        val visited = HashSet<String>()
        return f.walkTopDown()
            .onEnter { dir ->
                if (isSymlink(dir)) false
                else visited.add(try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath })
            }
            .filter { it.isFile && !isSymlink(it) }
            .map { it to it.absolutePath.substring(base) }
            .toList()
    }
}

/** Recycle bin: deleted items wait in a hidden folder for 30 days and can be restored. */
object Trash {
    val dir: File get() = File(Fs.root, ".SahlFiles/Trash")
    private val index: File get() = File(dir, ".index")
    private val lock = Any()

    class Item(val file: File, val from: String, val at: Long)

    private fun metaFile(id: String) = File(dir, ".meta_$id")
    private fun idOf(file: File): String? = file.name.substringBefore('_').takeIf { it.matches(Regex("[0-9a-fA-F-]{36}")) }

    private fun ensure() { dir.mkdirs(); File(dir.parentFile, ".nomedia").let { if (!it.exists()) it.createNewFile() } }

    fun put(f: File): Boolean {
        ensure()
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        val target = File(dir, "${id}_${Fs.cleanName(f.name)}")
        val meta = metaFile(id)
        if (!writeAtomic(meta, JSONObject().put("name", target.name).put("from", f.absolutePath).put("at", now).toString())) return false
        val ok = f.renameTo(target) || run {
            val needed = Fs.sizeOf(f)
            val avail = dir.usableSpace
            if (avail > 0L && needed > avail - 16L * 1024 * 1024) return@run false
            val tmp = File(dir, ".tmp_${now}_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
            try {
                val copied = Fs.transfer(listOf(f), tmp, move = false) { _, _ -> }
                if (!copied) return@run false
                val staged = File(tmp, f.name)
                if (!staged.exists() || !staged.renameTo(target)) return@run false
                if (!f.deleteRecursively()) {
                    target.deleteRecursively()
                    return@run false
                }
                true
            } finally {
                tmp.deleteRecursively()
            }
        }
        if (ok) synchronized(lock) {
            val all = readIndexUnsafe().toMutableList()
            if (all.none { it.file == target }) all.add(0, Item(target, f.absolutePath, now))
            if (!rewriteUnsafe(all)) return false
        } else meta.delete()
        return ok
    }

    private fun writeAtomic(file: File, text: String): Boolean = try {
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try { out.write(text.toByteArray(Charsets.UTF_8)); atomic.finishWrite(out) }
        catch (e: Exception) { atomic.failWrite(out); throw e }
        true
    } catch (_: Exception) { false }

    private fun readIndexUnsafe(): List<Item> {
        val raw = try { if (index.exists()) index.readText() else "" } catch (_: Exception) { "" }
        val trimmed = raw.trim()
        val indexed = if (trimmed.isEmpty()) emptyList() else if (trimmed.startsWith("[")) {
            try {
                val arr = JSONArray(trimmed)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val name = o.optString("name")
                    val from = o.optString("from")
                    val at = o.optLong("at", 0L)
                    if (name.isEmpty()) return@mapNotNull null
                    val f = File(dir, name)
                    if (!f.exists()) null else Item(f, from, at)
                }.sortedByDescending { it.at }
            } catch (_: Exception) { emptyList() }
        } else {
            // Legacy tab-delimited format fallback
            raw.lines().mapNotNull { l ->
                val p = l.split('\t')
                if (p.size < 3) return@mapNotNull null
                val f = File(dir, p[0])
                if (!f.exists()) null else Item(f, p[1], p[2].toLongOrNull() ?: 0)
            }.sortedByDescending { it.at }
        }
        val known = indexed.map { it.file.absolutePath }.toHashSet()
        val recovered = dir.listFiles().orEmpty().filter { it.name.startsWith(".meta_") }.mapNotNull { meta ->
            try {
                val o = JSONObject(meta.readText())
                val f = File(dir, o.getString("name"))
                if (f.exists() && f.absolutePath !in known) Item(f, o.optString("from"), o.optLong("at")) else null
            } catch (_: Exception) { null }
        }
        return (indexed + recovered).distinctBy { it.file.absolutePath }.sortedByDescending { it.at }
    }

    fun items(): List<Item> = synchronized(lock) { readIndexUnsafe() }

    private fun rewriteUnsafe(keep: List<Item>): Boolean {
        ensure()
        val arr = JSONArray()
        keep.forEach {
            arr.put(JSONObject().put("name", it.file.name).put("from", it.from).put("at", it.at))
        }
        return writeAtomic(index, arr.toString())
    }

    fun restore(it: Item): Boolean = restoreWithResult(it) != null

    fun restoreWithResult(it: Item): File? {
        if (it.from.isBlank()) return null
        val orig = File(it.from)
        val parent = orig.parentFile ?: return null
        parent.mkdirs()
        val target = if (orig.exists()) Fs.freeName(parent, orig.name) else orig
        var ok = it.file.renameTo(target)
        if (!ok) {
            if (Fs.copyVerified(it.file, target)) {
                ok = it.file.deleteRecursively()
                if (!ok) target.deleteRecursively()
            } else {
                target.deleteRecursively()
                ok = false
            }
        }
        if (ok) synchronized(lock) {
            val updated = readIndexUnsafe().filter { x -> x.file != it.file }
            if (!rewriteUnsafe(updated)) {
                if (!target.renameTo(it.file)) Fs.copyVerified(target, it.file)
                return null
            }
            idOf(it.file)?.let { id -> metaFile(id).delete() }
        }
        return if (ok) target else null
    }

    fun purge(it: Item) {
        if (!it.file.deleteRecursively()) return
        synchronized(lock) {
            val updated = readIndexUnsafe().filter { x -> x.file != it.file }
            if (rewriteUnsafe(updated)) idOf(it.file)?.let { id -> metaFile(id).delete() }
        }
    }

    fun emptyAll() {
        val all = synchronized(lock) { readIndexUnsafe() }
        val kept = all.filterNot { item ->
            val removed = item.file.deleteRecursively()
            if (removed) idOf(item.file)?.let { metaFile(it).delete() }
            removed
        }
        synchronized(lock) { rewriteUnsafe(kept) }
    }

    fun size() = items().sumOf { Fs.sizeOf(it.file) }

    /** Removes items older than [days]. */
    fun autoClean(days: Int = 30) {
        val limit = System.currentTimeMillis() - days * 86_400_000L
        val all = items(); val old = all.filter { it.at < limit }
        if (old.isEmpty()) return
        val removed = old.filter { it.file.deleteRecursively() }
        removed.forEach { idOf(it.file)?.let { id -> metaFile(id).delete() } }
        val oldFiles = removed.map { it.file }.toSet()
        synchronized(lock) { rewriteUnsafe(readIndexUnsafe().filter { it.file !in oldFiles }) }
    }
}
