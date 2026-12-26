package com.sahl.files

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.os.UserHandle
import android.os.storage.StorageManager
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Shizuku = "shell" power without root. With it Sahl Files can clear every app's cache
 * and reach Android/data + Android/obb (needed for leftovers of uninstalled apps).
 */
object Sh {
    const val PKG = "moe.shizuku.privileged.api"

    fun installed(c: Context) = try { c.packageManager.getPackageInfo(PKG, 0); true } catch (_: Exception) { false }
    fun running() = try { Shizuku.pingBinder() } catch (_: Throwable) { false }
    fun granted() = try { running() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED } catch (_: Throwable) { false }
    fun request() = try { Shizuku.requestPermission(42) } catch (_: Throwable) {}

    /** Runs a shell command as the "shell" user with bounded execution and output capture. */
    fun run(cmd: String): Pair<Int, String> {
        return try {
            val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
            m.isAccessible = true
            val p = m.invoke(null, arrayOf("sh", "-c", cmd), null, null) as java.lang.Process
            fun drain(stream: java.io.InputStream, target: AtomicReference<String>) = Thread {
                try {
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(4096)
                    val maxBytes = 64 * 1024
                    stream.use { input ->
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            val rem = maxBytes - out.size()
                            if (rem > 0) out.write(buf, 0, minOf(n, rem))
                        }
                    }
                    target.set(out.toString(Charsets.UTF_8.name()))
                } catch (_: Throwable) {}
            }.apply { isDaemon = true; start() }
            val stdout = AtomicReference("")
            val stderr = AtomicReference("")
            val outThread = drain(p.inputStream, stdout)
            val errThread = drain(p.errorStream, stderr)
            val completed = try {
                p.waitFor(30, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                p.destroyForcibly()
                Thread.currentThread().interrupt()
                return -1 to "Command interrupted"
            }
            if (!completed) {
                p.destroyForcibly()
                p.waitFor(2, TimeUnit.SECONDS)
            }
            outThread.join(1000); errThread.join(1000)
            if (completed) p.exitValue() to (stdout.get() + if (p.exitValue() == 0) "" else stderr.get())
            else -1 to (stdout.get() + "\nCommand timed out")
        } catch (_: Throwable) {
            -1 to ""
        }
    }

    fun q(path: String) = "'" + path.replace("'", "'\\''") + "'"

    /** Ensures a shell-targeted path is strictly a subfolder inside Android/data or Android/obb (never root or traversal). */
    fun isSafeAndroidDataOrObb(path: String): Boolean {
        val norm = path.replace('\\', '/').trimEnd('/')
        if (norm.contains("/../") || norm.endsWith("/..") || norm.contains('\u0000')) return false
        val idx = norm.indexOf("/Android/")
        if (idx <= 0) return false
        val rest = norm.substring(idx + "/Android/".length)
        val sub = when {
            rest.startsWith("data/") -> rest.removePrefix("data/")
            rest.startsWith("obb/") -> rest.removePrefix("obb/")
            else -> return false
        }
        val firstSeg = sub.substringBefore('/')
        return firstSeg.isNotBlank() && firstSeg != "." && firstSeg != ".."
    }

    // ---------------------------------------------------------------- app caches

    fun usageAccess(c: Context): Boolean {
        val ops = c.getSystemService(AppOpsManager::class.java)
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName) == AppOpsManager.MODE_ALLOWED
    }

    class AppCache(val pkg: String, val label: String, val cache: Long)

    /** Cache size of every installed app (needs Usage access). Blocking. */
    fun appCaches(c: Context): List<AppCache> {
        val ssm = c.getSystemService(StorageStatsManager::class.java)
        val pm = c.packageManager
        val me = UserHandle.getUserHandleForUid(Process.myUid())
        return pm.getInstalledApplications(0).mapNotNull { ai ->
            try {
                val s = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, ai.packageName, me)
                if (s.cacheBytes < 64 * 1024) null else AppCache(ai.packageName, pm.getApplicationLabel(ai).toString(), s.cacheBytes)
            } catch (_: Exception) { null }
        }.sortedByDescending { it.cache }
    }

    /** Clears the cache of every app at once (Android's own "free up space" call). */
    fun clearAllCaches(): Boolean = run("pm trim-caches 999999999999").first == 0

    // ---------------------------------------------------------------- installed apps

    fun installedPackages(c: Context): Set<String> =
        c.packageManager.getInstalledPackages(PackageManager.MATCH_UNINSTALLED_PACKAGES).map { it.packageName }.toSet()
}
