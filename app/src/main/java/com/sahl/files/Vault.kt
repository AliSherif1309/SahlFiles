package com.sahl.files

import android.content.Context
import android.util.AtomicFile
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Private vault. Files are encrypted with AES-256-GCM in 1 MB chunks and kept inside the app's private storage.
 *
 * One random master key encrypts everything. That master key is stored twice, wrapped:
 *  - by a key derived from your PIN (PBKDF2, 150 000 rounds) — always works, even after a phone reset of fingerprints;
 *  - optionally by an Android Keystore key that only unlocks after fingerprint / screen-lock confirmation.
 * Nothing is ever sent anywhere. If you forget the PIN and fingerprint stops working, the files cannot be recovered.
 */
object Vault {
    private const val CHUNK = 1024 * 1024
    private const val BIO_ALIAS = "sahl_vault_bio"
    private val rnd = SecureRandom()

    class Entry(val id: String, val name: String, val size: Long, val added: Long, val from: String)

    @Volatile var master: SecretKey? = null
    @Volatile var backgroundedAt: Long = 0L
    val unlocked get() = master != null

    fun autoLockMs(c: Context): Long = c.getSharedPreferences("vault_prefs", 0).getLong("auto_lock_ms", 0L)
    fun setAutoLockMs(c: Context, ms: Long) { c.getSharedPreferences("vault_prefs", 0).edit().putLong("auto_lock_ms", ms).apply() }

    private const val BIO_ALIAS_V2 = "sahl_vault_bio_v2"
    private const val MAX_COOLDOWN_MS = 5 * 60_000L

    fun wrongCount(c: Context): Int = c.getSharedPreferences("vault_prefs", 0).getInt("wrong_count", 0)
    fun lockoutUntil(c: Context): Long = c.getSharedPreferences("vault_prefs", 0).getLong("lockout_until_mono", 0L)

    fun remainingLockoutSec(c: Context): Long {
        val until = lockoutUntil(c)
        if (until <= 0L) return 0L
        val now = android.os.SystemClock.elapsedRealtime()
        // If device rebooted, elapsedRealtime restarted below stored value beyond max cooldown.
        if (until - now > MAX_COOLDOWN_MS + 5_000L) {
            c.getSharedPreferences("vault_prefs", 0).edit().putLong("lockout_until_mono", 0L).apply()
            return 0L
        }
        return if (until > now) ((until - now) / 1000L).coerceAtLeast(1L) else 0L
    }

    fun recordFailure(c: Context): Long {
        val p = c.getSharedPreferences("vault_prefs", 0)
        val count = p.getInt("wrong_count", 0) + 1
        val cooldownMs = when {
            count >= 10 -> MAX_COOLDOWN_MS
            count >= 8 -> 60_000L
            count >= 5 -> 30_000L
            else -> 0L
        }
        val until = if (cooldownMs > 0L) android.os.SystemClock.elapsedRealtime() + cooldownMs else 0L
        p.edit().putInt("wrong_count", count).putLong("lockout_until_mono", until).apply()
        return until
    }

    fun resetFailures(c: Context) {
        c.getSharedPreferences("vault_prefs", 0).edit().putInt("wrong_count", 0).putLong("lockout_until_mono", 0L).apply()
    }

    fun dir(c: Context) = File(c.filesDir, "vault").apply { mkdirs() }
    private fun pinFile(c: Context) = File(dir(c), "pin.key")
    private fun bioFile(c: Context) = File(dir(c), "bio.key")
    private fun indexFile(c: Context) = File(dir(c), "index.enc")
    fun dataFile(c: Context, id: String) = File(dir(c), "$id.bin")
    fun openDir(c: Context) = File(c.cacheDir, "vault_open")

    fun isSetUp(c: Context) = pinFile(c).exists()
    fun bioEnabled(c: Context) = bioFile(c).exists()

    fun purgeOpenCache(c: Context) { try { openDir(c).deleteRecursively() } catch (_: Exception) {} }
    fun lock(c: Context) { master = null; purgeOpenCache(c) }

    private fun writeAtomicBytes(file: File, bytes: ByteArray) {
        val af = androidx.core.util.AtomicFile(file)
        val out = af.startWrite()
        try {
            out.write(bytes)
            af.finishWrite(out)
        } catch (e: Exception) {
            af.failWrite(out)
            throw e
        }
    }

    // ---------------------------------------------------------------- small helpers

    internal fun seal(key: SecretKey, data: ByteArray, aad: ByteArray? = null): ByteArray =
        seal(key, data, 0, data.size, aad)

    private fun seal(key: SecretKey, data: ByteArray, offset: Int, len: Int, aad: ByteArray? = null): ByteArray {
        val ci = Cipher.getInstance("AES/GCM/NoPadding")
        ci.init(Cipher.ENCRYPT_MODE, key)                // the provider picks a fresh random IV
        if (aad != null) ci.updateAAD(aad)
        val ct = ci.doFinal(data, offset, len)
        return ci.iv + ct
    }

    internal fun open(key: SecretKey, blob: ByteArray, aad: ByteArray? = null): ByteArray {
        val ci = Cipher.getInstance("AES/GCM/NoPadding")
        ci.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12))
        if (aad != null) ci.updateAAD(aad)
        return ci.doFinal(blob, 12, blob.size - 12)
    }

    private fun pinKey(pin: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 150_000, 256)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(raw, "AES")
    }

    // ---------------------------------------------------------------- PIN

    fun setup(c: Context, pin: String) {
        val m = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        writePin(c, m, pin)
        master = m
        saveIndex(c, emptyList())
    }

    private fun writePin(c: Context, m: SecretKey, pin: String) {
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        writeAtomicBytes(pinFile(c), salt + seal(pinKey(pin, salt), m.encoded))
    }

    fun unlockPin(c: Context, pin: String): Boolean = try {
        val b = pinFile(c).readBytes()
        if (b.size < 16 + 12 + 16) false else {
            val raw = open(pinKey(pin, b.copyOfRange(0, 16)), b.copyOfRange(16, b.size))
            master = SecretKeySpec(raw, "AES")
            raw.fill(0)
            true
        }
    } catch (_: Exception) { false }

    fun changePin(c: Context, pin: String) { master?.let { writePin(c, it, pin) } }

    // ---------------------------------------------------------------- fingerprint (Android Keystore CryptoObject)

    /** Creates a per-operation Keystore key bound to BiometricPrompt.CryptoObject (timeout = 0). */
    fun prepareBioKey(): Boolean = try {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(BIO_ALIAS_V2)) {
            val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            g.init(KeyGenParameterSpec.Builder(BIO_ALIAS_V2, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                .setInvalidatedByBiometricEnrollment(true)
                .build())
            g.generateKey()
        }
        true
    } catch (_: Exception) { false }

    private fun bioKeyV2(): SecretKey? = try {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.getKey(BIO_ALIAS_V2, null) as? SecretKey
    } catch (_: Exception) { null }

    fun prepareBioEncryptCipher(): Cipher? = try {
        if (!prepareBioKey()) null else Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, bioKeyV2()!!)
        }
    } catch (_: Exception) { null }

    fun prepareBioDecryptCipher(c: Context): Cipher? = try {
        val blob = bioFile(c).readBytes()
        if (blob.size < 12 + 16) null else Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, bioKeyV2()!!, GCMParameterSpec(128, blob, 0, 12))
        }
    } catch (_: Exception) { null }

    /** Call with the authenticated CryptoObject cipher while unlocked. */
    fun enableBio(c: Context, authenticatedCipher: Cipher): Boolean = try {
        val m = master!!
        val ct = authenticatedCipher.doFinal(m.encoded)
        writeAtomicBytes(bioFile(c), authenticatedCipher.iv + ct)
        true
    } catch (_: Exception) { false }

    fun disableBio(c: Context) { bioFile(c).delete() }

    /** Call with the authenticated CryptoObject cipher. */
    fun unlockBio(c: Context, authenticatedCipher: Cipher): Boolean = try {
        val blob = bioFile(c).readBytes()
        val raw = authenticatedCipher.doFinal(blob, 12, blob.size - 12)
        master = SecretKeySpec(raw, "AES")
        raw.fill(0)
        true
    } catch (_: Exception) { false }

    /** Exports a vault entry directly into an in-memory ByteArray (for zero-leak in-app viewing). */
    fun readBytesInMemory(c: Context, id: String, maxBytes: Int = 32 * 1024 * 1024): ByteArray? {
        val k = master ?: return null
        val f = dataFile(c, id)
        if (!f.exists() || f.length() > maxBytes + 1024L * 1024L) return null
        val out = java.io.ByteArrayOutputStream()
        return if (f.inputStream().buffered(256 * 1024).use { decryptStream(k, id, it, out) {} }) out.toByteArray() else null
    }

    // ---------------------------------------------------------------- index (file list, also encrypted)

    fun entries(c: Context): List<Entry> = try {
        val a = JSONArray(String(open(master!!, indexFile(c).readBytes(), "index".toByteArray())))
        (0 until a.length()).map { i -> a.getJSONObject(i).let { Entry(it.getString("id"), it.getString("name"), it.getLong("size"), it.getLong("added"), it.optString("from")) } }
            .sortedByDescending { it.added }
    } catch (e: Exception) { emptyList() }

    @Synchronized private fun saveIndex(c: Context, list: List<Entry>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("size", it.size).put("added", it.added).put("from", it.from)) }
        val sealed = seal(master ?: throw IllegalStateException("Vault is locked"), a.toString().toByteArray(), "index".toByteArray())
        val atomic = AtomicFile(indexFile(c))
        val out = atomic.startWrite()
        try { out.write(sealed); atomic.finishWrite(out) }
        catch (e: Exception) { atomic.failWrite(out); throw e }
    }

    // ---------------------------------------------------------------- files

    private fun aad(id: String, i: Int, last: Boolean) = "$id:$i:${if (last) 1 else 0}".toByteArray()

    /** Encrypts [input] into the vault. [tick] gets bytes done. */
    fun add(c: Context, name: String, from: String, input: InputStream, tick: (Long) -> Unit): Boolean {
        val m = master ?: return false
        val id = UUID.randomUUID().toString()
        val out = dataFile(c, id)
        try {
            var done = 0L
            DataOutputStream(out.outputStream().buffered(256 * 1024)).use { o ->
                input.use { inp ->
                    var cur = ByteArray(CHUNK)
                    var nxt = ByteArray(CHUNK)
                    var i = 0
                    var n = readFully(inp, cur)
                    while (true) {
                        val nextN = if (n == CHUNK) readFully(inp, nxt) else -1
                        val last = nextN <= 0
                        val blob = seal(m, cur, 0, maxOf(n, 0), aad(id, i, last))
                        o.writeInt(blob.size); o.write(blob)
                        done += maxOf(n, 0); tick(done); i++
                        if (last) break
                        val tmp = cur; cur = nxt; nxt = tmp; n = nextN
                    }
                }
            }
            synchronized(this) { saveIndex(c, entries(c) + Entry(id, name, done, System.currentTimeMillis(), from)) }
            return true
        } catch (e: Exception) { out.delete(); return false }
    }

    private fun readFully(i: InputStream, b: ByteArray): Int {
        var off = 0
        while (off < b.size) { val n = i.read(b, off, b.size - off); if (n < 0) break; off += n }
        return off
    }

    const val MAX_CHUNK_BLOB_BYTES = 4 * 1024 * 1024
    const val MIN_CHUNK_BLOB_BYTES = 12 + 16 // 12-byte GCM IV + 16-byte GCM tag

    fun isValidChunkLength(len: Int): Boolean = len in MIN_CHUNK_BLOB_BYTES..MAX_CHUNK_BLOB_BYTES

    /** Decrypts a chunked vault stream into [out]. Fails if chunk headers are invalid or data is tampered/truncated. */
    fun decryptStream(m: SecretKey, id: String, rawIn: InputStream, out: OutputStream, tick: (Long) -> Unit = {}): Boolean = try {
        DataInputStream(rawIn.buffered(256 * 1024)).use { inp ->
            out.use { o ->
                var i = 0; var done = 0L; var sawLast = false
                var b0 = inp.read()
                while (b0 >= 0) {
                    val len = (b0 shl 24) or (inp.readUnsignedByte() shl 16) or (inp.readUnsignedByte() shl 8) or inp.readUnsignedByte()
                    if (!isValidChunkLength(len)) throw IllegalStateException("invalid chunk length: $len")
                    val blob = ByteArray(len); inp.readFully(blob)
                    val nextB0 = inp.read()
                    val isLast = nextB0 < 0
                    val plain = open(m, blob, aad(id, i, isLast))
                    o.write(plain); done += plain.size; tick(done); i++
                    if (isLast) { sawLast = true; break }
                    b0 = nextB0
                }
                if (!sawLast) throw IllegalStateException("truncated")
            }
        }
        true
    } catch (_: Exception) { false }

    /** Decrypts an entry into [out]. Fails if anything was changed or cut. */
    fun export(c: Context, e: Entry, out: OutputStream, tick: (Long) -> Unit): Boolean {
        val m = master ?: return false
        return try {
            decryptStream(m, e.id, dataFile(c, e.id).inputStream(), out, tick)
        } catch (_: Exception) { false }
    }

    fun remove(c: Context, e: Entry): Boolean = synchronized(this) {
        val current = entries(c)
        val updated = current.filter { it.id != e.id }
        if (updated.size == current.size) return@synchronized false
        try {
            saveIndex(c, updated)
            if (!dataFile(c, e.id).delete() && dataFile(c, e.id).exists()) {
                saveIndex(c, current)
                false
            } else true
        } catch (_: Exception) { false }
    }

    /** Exports the encrypted vault (pin.key, index.enc, and *.bin) as a single zip archive. */
    fun exportBackup(c: Context, out: OutputStream, tick: (String, Int) -> Unit): Boolean = try {
        val d = dir(c)
        val files = (d.listFiles() ?: emptyArray()).filter {
            it.isFile && (it.name == "pin.key" || it.name == "index.enc" || it.name.endsWith(".bin"))
        }
        val buf = ByteArray(256 * 1024)
        java.util.zip.ZipOutputStream(out.buffered(256 * 1024), Charsets.UTF_8).use { z ->
            files.forEachIndexed { idx, f ->
                tick(f.name, idx * 100 / files.size.coerceAtLeast(1))
                z.putNextEntry(java.util.zip.ZipEntry(f.name).apply { time = f.lastModified() })
                f.inputStream().use { inp ->
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        z.write(buf, 0, n)
                    }
                }
                z.closeEntry()
            }
        }
        true
    } catch (_: Exception) { false }

    /** Restores an encrypted vault backup zip into [dir] safely (staging + atomic swap with rollback) and locks the vault. */
    fun importBackup(c: Context, inp: InputStream, tick: (String, Int) -> Unit): Boolean {
        val ts = System.currentTimeMillis()
        val staging = File(c.filesDir, "vault_restore_$ts").apply { mkdirs() }
        val target = File(c.filesDir, "vault")
        val oldBackup = File(c.filesDir, "vault_old_$ts")
        var movedOldAside = false
        return try {
            val root = staging.canonicalPath + File.separator
            val usable = staging.usableSpace
            val maxBytes = if (usable > 0L) minOf(Zip.MAX_UNCOMPRESSED_BYTES, usable) else Zip.MAX_UNCOMPRESSED_BYTES
            val buf = ByteArray(256 * 1024)
            var count = 0
            var totalEntries = 0
            var totalBytes = 0L
            java.util.zip.ZipInputStream(inp.buffered(256 * 1024), Charsets.UTF_8).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (++totalEntries > Zip.MAX_ENTRIES) return false
                    if (e.isDirectory) continue
                    val rawName = e.name
                    if (rawName.startsWith("/") || rawName.startsWith("\\") ||
                        rawName.replace('\\', '/').split('/').any { it == ".." }) continue
                    val clean = rawName.substringAfterLast('/').substringAfterLast('\\')
                    if (clean != "pin.key" && clean != "index.enc" && !clean.endsWith(".bin")) continue
                    val out = File(staging, clean)
                    if (!out.canonicalPath.startsWith(root)) continue
                    tick(clean, -1)
                    out.outputStream().use { o ->
                        while (true) {
                            val n = z.read(buf); if (n < 0) break
                            totalBytes += n
                            if (totalBytes > maxBytes) return false
                            o.write(buf, 0, n)
                        }
                    }
                    count++
                }
            }
            val stagedPin = File(staging, "pin.key")
            val stagedIdx = File(staging, "index.enc")
            if (!stagedPin.exists() || !stagedIdx.exists() || stagedPin.length() < 44L || stagedIdx.length() < 28L || count < 2) {
                return false
            }
            lock(c)
            if (target.exists()) {
                if (!target.renameTo(oldBackup)) return false
                movedOldAside = true
            }
            if (!staging.renameTo(target)) {
                if (movedOldAside) oldBackup.renameTo(target)
                return false
            }
            if (movedOldAside) oldBackup.deleteRecursively()
            resetFailures(c)
            true
        } catch (_: Exception) {
            if (movedOldAside && !target.exists() && oldBackup.exists()) {
                oldBackup.renameTo(target)
            }
            false
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }
}
