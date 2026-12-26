package com.sahl.files

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service for background file transfers (copy, move, extract, compress)
 * with live speed (MB/s), remaining ETA, Pause/Resume, and Cancel controls.
 */
class TransferService : Service() {
    enum class Kind { COPY, MOVE, EXTRACT, COMPRESS }

    class Job(
        val id: String,
        val kind: Kind,
        val title: String,
        val src: List<File>,
        val dst: File,
        @Volatile var totalBytes: Long,
        val only: Set<String>? = null,
        val password: String? = null,
        val conflictMap: Map<String, ConflictAction> = emptyMap(),
        val defaultConflict: ConflictAction = ConflictAction.KEEP_BOTH
    )

    class Status(
        val active: Boolean,
        val title: String,
        val fileName: String,
        val done: Long,
        val total: Long,
        val speedBps: Long,
        val etaSec: Long,
        val paused: Boolean,
        val queueSize: Int,
        val kind: Kind? = null
    )

    companion object {
        private const val CH = "transfers"
        private const val CH_DONE = "transfers_done"
        private const val NOTIF_ID = 101
        private const val ACTION_PAUSE = "com.sahl.files.TRANSFER_PAUSE"
        private const val ACTION_CANCEL = "com.sahl.files.TRANSFER_CANCEL"

        @Volatile var currentStatus: Status? = null
        @Volatile var listener: ((Status?) -> Unit)? = null
        @Volatile var onFinished: ((Kind, File, Boolean, String) -> Unit)? = null

        private val queueLock = Any()
        private val queue = ConcurrentLinkedQueue<Job>()
        private val pending = AtomicInteger(0)
        @Volatile private var inst: TransferService? = null

        fun enqueueCopyMove(
            c: Context,
            src: List<File>,
            dstDir: File,
            move: Boolean,
            conflictMap: Map<String, ConflictAction> = emptyMap(),
            defaultConflict: ConflictAction = ConflictAction.KEEP_BOTH
        ) {
            val title = if (move) t("Moving ${src.size} items", "نقل ${src.size} عنصر")
                        else t("Copying ${src.size} items", "نسخ ${src.size} عنصر")
            enqueue(c, Job(UUID.randomUUID().toString(), if (move) Kind.MOVE else Kind.COPY, title, src, dstDir, 0L, conflictMap = conflictMap, defaultConflict = defaultConflict))
        }

        fun enqueueExtract(c: Context, archive: File, dest: File, only: Set<String>? = null, password: String? = null, totalBytes: Long = 0L) {
            val total = if (totalBytes > 0L) totalBytes else archive.length().coerceAtLeast(1L)
            enqueue(c, Job(UUID.randomUUID().toString(), Kind.EXTRACT, t("Extracting ${archive.name}", "فك ${archive.name}"), listOf(archive), dest, total, only = only, password = password))
        }

        fun enqueueCompress(c: Context, src: List<File>, target: File, password: String? = null) {
            enqueue(c, Job(UUID.randomUUID().toString(), Kind.COMPRESS, t("Compressing ${target.name}", "ضغط ${target.name}"), src, target, 0L, password = password))
        }

        private fun enqueue(c: Context, job: Job) {
            synchronized(queueLock) {
                queue.add(job)
                pending.incrementAndGet()
            }
            c.startForegroundService(Intent(c, TransferService::class.java))
        }

        fun togglePause(c: Context) {
            c.startService(Intent(c, TransferService::class.java).setAction(ACTION_PAUSE))
        }

        fun cancelCurrent(c: Context) {
            c.startService(Intent(c, TransferService::class.java).setAction(ACTION_CANCEL))
        }

        fun formatEta(sec: Long): String {
            if (sec < 0) return "…"
            val m = sec / 60; val s = sec % 60
            return if (m > 0) t("${m}m ${s}s", "${m} د ${s} ث") else t("${s}s", "${s} ث")
        }

        fun formatSpeedEta(speedBps: Long, etaSec: Long): String =
            t("${speedBps.human()}/s · ETA ${formatEta(etaSec)}", "${speedBps.human()}/ث · المتبقي ${formatEta(etaSec)}")
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val pauseLock = Object()
    @Volatile private var paused = false
    @Volatile private var cancelled = false
    private var running = false
    private var latestStartId = -1
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        inst = this
        wakeLock = try {
            getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "SahlFiles:Transfer")
                .apply { setReferenceCounted(false); acquire(30 * 60_000L) }
        } catch (_: Exception) { null }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, t("File transfers", "نقل الملفات"), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, t("Transfer complete", "اكتمال النقل"), NotificationManager.IMPORTANCE_DEFAULT))
        startForeground(NOTIF_ID, buildNote(t("Preparing transfer…", "جارٍ تجهيز النقل…"), "", 0, false),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(queueLock) {
            latestStartId = startId
        }
        when (intent?.action) {
            ACTION_PAUSE -> {
                synchronized(pauseLock) {
                    paused = !paused
                    if (!paused) pauseLock.notifyAll()
                }
                currentStatus?.let { s ->
                    val upd = Status(s.active, s.title, s.fileName, s.done, s.total, if (paused) 0L else s.speedBps, s.etaSec, paused, s.queueSize, s.kind)
                    publish(upd, forceNote = true)
                }
            }
            ACTION_CANCEL -> {
                cancelled = true
                synchronized(pauseLock) {
                    paused = false
                    pauseLock.notifyAll()
                }
            }
            else -> drainQueue()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelled = true
        synchronized(pauseLock) {
            paused = false
            pauseLock.notifyAll()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        inst = null
        cancelled = true
        synchronized(pauseLock) { paused = false; pauseLock.notifyAll() }
        synchronized(queueLock) { queue.clear() }
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        worker.shutdownNow()
        currentStatus = null
        main.post { listener?.invoke(null) }
        super.onDestroy()
    }

    private fun waitIfPaused() {
        synchronized(pauseLock) {
            while (paused && !cancelled) {
                try { pauseLock.wait(250) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun drainQueue() {
        synchronized(queueLock) {
            if (running) return
            running = true
        }
        worker.execute {
            while (true) {
                val job = synchronized(queueLock) {
                    val next = queue.poll()
                    if (next == null) {
                        running = false
                        val sid = latestStartId
                        currentStatus = null
                        main.post {
                            listener?.invoke(null)
                            synchronized(queueLock) {
                                if (!running && queue.isEmpty()) {
                                    stopForeground(STOP_FOREGROUND_REMOVE)
                                    stopSelf(sid)
                                }
                            }
                        }
                        return@execute
                    }
                    next
                }
                runJob(job)
                pending.decrementAndGet()
            }
        }
    }

    private fun runJob(job: Job) {
        cancelled = false
        synchronized(pauseLock) { paused = false }

        var lastNoteTime = 0L
        var lastSampleTime = System.currentTimeMillis()
        var lastSampleBytes = 0L
        var speedBps = 0L

        fun updateProgress(fileName: String, doneBytes: Long, force: Boolean = false) {
            val now = System.currentTimeMillis()
            val dt = now - lastSampleTime
            if (dt >= 500) {
                val db = (doneBytes - lastSampleBytes).coerceAtLeast(0L)
                val instSpeed = db * 1000L / dt
                speedBps = if (speedBps == 0L) instSpeed else (speedBps * 6 + instSpeed * 4) / 10
                lastSampleTime = now
                lastSampleBytes = doneBytes
            }
            val total = job.totalBytes
            val eta = if (speedBps > 0 && total > doneBytes) (total - doneBytes) / speedBps else -1L
            val st = Status(true, job.title, fileName, doneBytes, total, if (paused) 0L else speedBps, eta, paused, pending.get(), job.kind)
            if (force || now - lastNoteTime >= 450) {
                lastNoteTime = now
                publish(st, forceNote = true)
            } else {
                currentStatus = st
            }
        }

        updateProgress("", 0L, force = true)
        if (job.totalBytes <= 0L && (job.kind == Kind.COPY || job.kind == Kind.MOVE || job.kind == Kind.COMPRESS)) {
            job.totalBytes = job.src.sumOf { Fs.sizeOf(it) }.coerceAtLeast(1L)
            updateProgress("", 0L, force = true)
        }

        val ok: Boolean
        var msg = ""
        when (job.kind) {
            Kind.COPY, Kind.MOVE -> {
                ok = Fs.transfer(
                    src = job.src,
                    dstDir = job.dst,
                    move = job.kind == Kind.MOVE,
                    isCancelled = { cancelled },
                    waitIfPaused = { waitIfPaused() },
                    conflictResolver = { srcFile, _ -> job.conflictMap[srcFile.name] ?: job.defaultConflict }
                ) { name, done -> updateProgress(name, done) }
                val scanned = ArrayList<File>()
                job.src.forEach { s ->
                    if (job.kind == Kind.MOVE) scanned.add(s)
                    scanned.add(File(job.dst, s.name))
                }
                Fs.notifyMediaChanged(this, scanned)
                msg = when {
                    cancelled -> t("Transfer cancelled", "تم إلغاء النقل")
                    !ok -> t("Some items could not be transferred", "تعذّر نقل بعض العناصر")
                    job.kind == Kind.MOVE -> t("Moved", "تم النقل")
                    else -> t("Copied", "تم النسخ")
                }
            }
            Kind.EXTRACT -> {
                val archive = job.src.first()
                var count = -1
                try {
                    count = Zip.extract(
                        f = archive,
                        dest = job.dst,
                        only = job.only,
                        password = job.password,
                        isCancelled = { cancelled },
                        waitIfPaused = { waitIfPaused() }
                    ) { name, done -> updateProgress(name, done) }
                } catch (_: Exception) { count = -1 }
                ok = count >= 0 && !cancelled
                if (count > 0) Fs.notifyMediaChanged(this, listOf(job.dst))
                msg = when {
                    cancelled -> t("Extraction cancelled", "تم إلغاء الفك")
                    ok -> t("Extracted $count files", "تم فك $count ملف")
                    else -> t("Could not extract archive", "تعذّر فك الأرشيف")
                }
            }
            Kind.COMPRESS -> {
                ok = try {
                    Zip.create(
                        src = job.src,
                        target = job.dst,
                        password = job.password,
                        isCancelled = { cancelled },
                        waitIfPaused = { waitIfPaused() }
                    ) { name, done -> updateProgress(name, done) }
                    !cancelled
                } catch (_: Exception) {
                    job.dst.delete()
                    false
                }
                if (cancelled) job.dst.delete()
                if (ok) Fs.notifyMediaChanged(this, listOf(job.dst))
                msg = when {
                    cancelled -> t("Compression cancelled", "تم إلغاء الضغط")
                    ok -> t("Created ${job.dst.name} · ${job.dst.length().human()}", "تم إنشاء ${job.dst.name} · ${job.dst.length().human()}")
                    else -> t("Could not create archive", "تعذّر إنشاء الأرشيف")
                }
            }
        }

        val destForNav = if (job.kind == Kind.COMPRESS) job.dst.parentFile ?: Fs.root else job.dst
        main.post {
            onFinished?.invoke(job.kind, destForNav, ok, msg)
        }
        val nm = getSystemService(NotificationManager::class.java)
        val openPi = PendingIntent.getActivity(
            this, 202,
            Intent(this, MainActivity::class.java).putExtra("path", destForNav.absolutePath)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val doneBadge = when {
            ok -> t("DONE", "مكتمل")
            cancelled -> t("CANCELLED", "ملغى")
            else -> t("FAILED", "فشل")
        }
        val doneTone = if (ok) SahlNotifCard.Tone.MINT else SahlNotifCard.Tone.CORAL
        val doneSpec = SahlNotifCard.Spec(
            badge = doneBadge,
            tone = doneTone,
            title = job.title,
            subtitle = msg,
            panelPrimary = msg,
            panelPrimaryColor = if (ok) SahlNotifCard.COLOR_MINT else SahlNotifCard.COLOR_CORAL,
            panelSecondary = destForNav.name.ifEmpty { destForNav.absolutePath }
        )
        nm.notify(
            102,
            SahlNotifCard.apply(this, Notification.Builder(this, CH_DONE), doneSpec)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .build()
        )
    }

    private fun publish(st: Status, forceNote: Boolean) {
        currentStatus = st
        main.post { listener?.invoke(st) }
        if (forceNote) {
            val pct = if (st.total > 0) (st.done * 100 / st.total).toInt().coerceIn(0, 100) else 0
            val speedStr = if (st.paused) t("Paused", "متوقف مؤقتًا")
                           else if (st.speedBps > 0) formatSpeedEta(st.speedBps, st.etaSec)
                           else "${st.done.human()} / ${st.total.human()}"
            val text = if (st.fileName.isNotEmpty()) "${st.fileName} · $speedStr" else speedStr
            getSystemService(NotificationManager::class.java).notify(
                NOTIF_ID,
                buildNote(st.title, text, pct, st.paused, st.kind, st.fileName, speedStr)
            )
        }
    }

    private fun buildNote(
        title: String,
        text: String,
        pct: Int,
        isPaused: Boolean,
        kind: Kind? = null,
        fileName: String = "",
        detail: String = ""
    ): Notification {
        val openPi = PendingIntent.getActivity(
            this, 100,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pausePi = PendingIntent.getService(
            this, 101,
            Intent(this, TransferService::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelPi = PendingIntent.getService(
            this, 102,
            Intent(this, TransferService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val indeterminate = pct == 0 && text.isEmpty()
        val badge = when {
            isPaused -> t("PAUSED", "متوقف مؤقتًا")
            kind == Kind.COPY -> t("COPYING", "نسخ")
            kind == Kind.MOVE -> t("MOVING", "نقل")
            kind == Kind.EXTRACT -> t("EXTRACTING", "فك ضغط")
            kind == Kind.COMPRESS -> t("COMPRESSING", "ضغط")
            else -> t("TRANSFER", "نقل")
        }
        val subtitle = text.ifEmpty { t("Preparing…", "جارٍ التجهيز…") }
        val panelPrimary = when {
            fileName.isNotEmpty() -> fileName
            detail.isNotEmpty() -> detail
            else -> subtitle
        }
        val panelSecondary = if (fileName.isNotEmpty() && detail.isNotEmpty()) detail else null
        val spec = SahlNotifCard.Spec(
            badge = badge,
            tone = SahlNotifCard.Tone.GOLD,
            title = title,
            subtitle = subtitle,
            trailingValue = if (indeterminate) null else "$pct%",
            panelPrimary = panelPrimary,
            panelSecondary = panelSecondary,
            progress = pct,
            indeterminate = indeterminate
        )
        return SahlNotifCard.apply(this, Notification.Builder(this, CH), spec)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, if (isPaused) t("Resume", "استئناف") else t("Pause", "إيقاف مؤقت"), pausePi).build())
            .addAction(Notification.Action.Builder(null, t("Cancel", "إلغاء"), cancelPi).build())
            .build()
    }
}
