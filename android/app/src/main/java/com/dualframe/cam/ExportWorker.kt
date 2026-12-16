package com.dualframe.cam

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Avvia / mette in pausa l'elaborazione in sottofondo. */
object ExportScheduler {
    private const val NAME = "camera-dual-export"

    fun kick(context: Context) {
        if (RecordingGate.busy) return
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            NAME, ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<ExportWorker>().build()
        )
    }

    /** "Forza il taglio": riparte da capo anche se un taglio precedente si era piantato. */
    fun force(context: Context) {
        if (RecordingGate.isRecording) return
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            NAME, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ExportWorker>().build()
        )
    }

    /** La ripresa ha la priorità: l'elaborazione in corso si ferma e riprende dopo. */
    fun pause(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(NAME)
    }
}

/**
 * Taglia i master 4:3 nei due formati e li salva nella galleria.
 * Gira anche con l'app chiusa; se viene interrotto il lavoro resta in coda.
 */
class ExportWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    companion object {
        private const val CHANNEL = "export"
        private const val NOTIF_ID = 42

        /**
         * Metodi di taglio, dal migliore al più sicuro:
         * 0 normale · 1 decoder software · 2 software a risoluzione ridotta · 3 software, H.264, 720p.
         */
        const val LEVELS = 4
        val LEVEL_NAMES = listOf("normale", "decoder software", "risoluzione ridotta", "massima compatibilità")
    }

    private fun foregroundInfo(text: String): ForegroundInfo {
        val ctx = applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm?.getNotificationChannel(CHANNEL) == null) {
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL, "Taglio dei video", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Camera Dual")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(0, 0, true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, n)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo("Taglio i video nei due formati…")

    /** In primo piano (con notifica) il taglio non viene interrotto dopo 10 minuti né ad app chiusa. */
    private suspend fun goForeground(text: String) {
        try {
            setForeground(foregroundInfo(text))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Android non permette di partire in primo piano da sottofondo: prosegue come lavoro normale.
        }
    }

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        withContext(Dispatchers.IO) { PendingStore.recoverOrphans(ctx) }
        val exporter = VideoExporter(ctx)
        val tried = HashSet<String>()
        var failures = 0

        while (true) {
            if (RecordingGate.busy) return Result.success() // riprenderà dopo la ripresa
            val job = withContext(Dispatchers.IO) { PendingStore.list(ctx) }
                .filter { it.state == "ready" && it.id !in tried }
                .sortedByDescending { it.forced } // quelli forzati passano davanti
                .firstOrNull() ?: break
            tried += job.id
            val waiting = withContext(Dispatchers.IO) { PendingStore.list(ctx) }.count { it.state == "ready" }
            goForeground(if (waiting > 1) "Taglio $waiting video nei due formati…" else "Taglio il video nei due formati…")
            // Il file potrebbe essere ancora in chiusura: riprova tra poco senza contarlo come errore.
            if (System.currentTimeMillis() - File(job.masterPath).lastModified() < 5000) {
                failures++
                continue
            }
            if (job.forced) {
                if (!insist(ctx, exporter, job)) return Result.success()
                continue
            }
            try {
                process(ctx, exporter, job, if (job.attempts >= 2) 1 else 0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Se nel frattempo si è riaperta la fotocamera l'errore non conta: si riprova dopo.
                if (RecordingGate.busy) return Result.success()
                failures++
                withContext(Dispatchers.IO) { fail(ctx, job, shortReason(e)) }
            }
        }
        return if (failures > 0) Result.retry() else Result.success()
    }

    /**
     * Prova tutti i metodi uno dopo l'altro finché uno funziona. Se falliscono tutti
     * il video resta al sicuro (parcheggiato) e si può forzare di nuovo.
     * Ritorna false se si è dovuto fermare perché è stata riaperta la fotocamera.
     */
    private suspend fun insist(ctx: Context, exporter: VideoExporter, job0: PendingJob): Boolean {
        var last = ""
        for (level in 0 until LEVELS) {
            if (RecordingGate.busy) return false
            // Rilegge il lavoro: contiene i formati già salvati nei tentativi precedenti.
            val job = withContext(Dispatchers.IO) { PendingStore.list(ctx) }.firstOrNull { it.id == job0.id } ?: return true
            if (job.state != "ready") return true
            withContext(Dispatchers.IO) {
                TakeStore.update(ctx, job.id) {
                    it.copy(note = "Forzo il taglio: metodo ${level + 1} di $LEVELS (${LEVEL_NAMES[level]})" +
                        if (last.isNotEmpty()) " · il precedente non è riuscito: $last" else "")
                }
            }
            goForeground("Forzo il taglio · metodo ${level + 1} di $LEVELS")
            try {
                process(ctx, exporter, job, level)
                return true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (RecordingGate.busy) return false
                last = shortReason(e)
            }
        }
        withContext(Dispatchers.IO) {
            val job = PendingStore.list(ctx).firstOrNull { it.id == job0.id } ?: return@withContext
            fail(ctx, job.copy(attempts = 2, forced = false), "provati tutti i $LEVELS metodi, ultimo errore: $last")
        }
        return true
    }

    /** Messaggio breve e leggibile (le eccezioni dei codec sono lunghissime). */
    private fun shortReason(e: Throwable): String {
        val m = (e.message ?: e.javaClass.simpleName)
        return when {
            m.contains("codec", ignoreCase = true) || e.cause?.javaClass?.simpleName?.contains("Codec") == true ->
                "decoder video occupato o non disponibile"
            else -> m.take(80)
        }
    }

    private fun stamp(job: PendingJob): String =
        if (!job.recovered) job.id
        else SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(job.createdAt))

    private fun durationMs(f: File): Long = runCatching {
        val r = MediaMetadataRetriever()
        r.setDataSource(f.absolutePath)
        val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        r.release()
        d
    }.getOrDefault(0L)

    private suspend fun process(ctx: Context, exporter: VideoExporter, job0: PendingJob, level: Int) {
        var job = job0
        val master = File(job.masterPath)
        if (!master.exists() || master.length() == 0L) {
            withContext(Dispatchers.IO) {
                PendingStore.remove(ctx, job)
                TakeStore.update(ctx, job.id) { it.copy(status = "failed", note = "File della ripresa non trovato") }
            }
            return
        }
        val info = runCatching { exporter.probe(master) }.getOrNull()
        if (info == null || info.width <= 0 || info.height <= 0) {
            throw IllegalStateException("Il file della ripresa è danneggiato (registrazione interrotta)")
        }
        val duration = durationMs(master)
        val ts = stamp(job)

        for (track in listOf(job.primaryTrack, job.secondaryTrack)) {
            val tag = FrameMath.fileTag(track.rectAt(0), job.angle, info.displayW, info.displayH)
            if (job.done.containsKey(tag)) continue
            val out = File(ctx.cacheDir, "out_${job.id}_$tag.mp4")
            try {
                val maxLong = when {
                    level >= 3 -> 1280
                    level >= 2 -> minOf(job.maxLongSide ?: 1920, 1920)
                    else -> job.maxLongSide
                }
                val codec = if (level >= 3) Codec.H264 else job.codec
                // Se un taglio si pianta non si aspetta all'infinito.
                val limitMs = maxOf(180_000L, duration * 10)
                val ok = withTimeoutOrNull(limitMs) {
                    withContext(Dispatchers.Main) {
                        exporter.export(master, track, job.angle, codec, maxLong, out,
                            preferSoftwareDecoder = level >= 1)
                    }
                    true
                }
                if (ok == null) throw IllegalStateException("il taglio si era bloccato")
                val oi = exporter.probe(out)
                val saved = withContext(Dispatchers.IO) {
                    MediaSaver.saveVideo(ctx, out, "${MediaSaver.PREFIX}_${ts}_$tag",
                        Folders.forTag(tag), oi.displayW, oi.displayH)
                } ?: throw IllegalStateException("Salvataggio nella galleria non riuscito")
                val ref = MediaRef.of(saved)!!
                job = job.copy(done = job.done + (tag to ref))
                withContext(Dispatchers.IO) { PendingStore.save(ctx, job) }
            } finally {
                out.delete()
            }
        }

        val done = job.done
        withContext(Dispatchers.IO) {
            TakeStore.update(ctx, job.id) {
                it.copy(status = "done", durationMs = duration, vertical = done["9x16"], horizontal = done["16x9"], note = null)
            }
            // La copia 4:3 di sicurezza non serve più.
            job.original?.let { o -> runCatching { ctx.contentResolver.delete(android.net.Uri.parse(o.uri), null, null) } }
            PendingStore.remove(ctx, job)
        }
    }

    /**
     * Dopo 3 tentativi falliti mette al sicuro una copia 4:3 nella galleria ma NON butta il master
     * né il percorso dei riquadri: il lavoro resta "parcheggiato" e si può ritagliare con "Riprova".
     */
    private fun fail(ctx: Context, job: PendingJob, message: String) {
        val attempts = job.attempts + 1
        if (attempts < 3) {
            PendingStore.save(ctx, job.copy(attempts = attempts))
            TakeStore.update(ctx, job.id) { it.copy(note = "Nuovo tentativo tra poco… ($message)") }
            return
        }
        val master = File(job.masterPath)
        val info = runCatching { VideoExporter(ctx).probe(master) }.getOrNull()
        val readable = info != null && info.width > 0 && master.length() > 0
        val saved = if (readable && job.original == null) {
            MediaSaver.saveVideo(ctx, master, "${MediaSaver.PREFIX}_${stamp(job)}_originale",
                Folders.ORIGINALS, info!!.displayW, info.displayH)
        } else null
        if (readable) {
            PendingStore.save(ctx, job.copy(state = "parked", attempts = attempts,
                original = job.original ?: MediaRef.of(saved)))
            TakeStore.update(ctx, job.id) {
                it.copy(
                    status = "failed",
                    vertical = job.done["9x16"] ?: it.vertical,
                    horizontal = job.done["16x9"] ?: it.horizontal,
                    note = "Taglio non riuscito ($message). Il video è al sicuro: l'originale 4:3 è in " +
                        "\"Camera Dual Originali\". Tocca Riprova per tagliarlo di nuovo."
                )
            }
            return
        }
        // Un file danneggiato non si butta: resta in Android/data/com.dualframe.cam/files/Danneggiati
        // (raggiungibile dal computer) per un eventuale recupero con programmi appositi.
        if (master.exists() && master.length() > 0) {
            runCatching {
                val dir = ctx.getExternalFilesDir("Danneggiati")
                if (dir != null) {
                    dir.mkdirs()
                    val dest = File(dir, "${MediaSaver.PREFIX}_${stamp(job)}_danneggiato.mp4")
                    if (!master.renameTo(dest)) { master.copyTo(dest, overwrite = true) }
                }
            }
        }
        TakeStore.update(ctx, job.id) {
            it.copy(
                status = "failed",
                vertical = job.done["9x16"] ?: it.vertical,
                horizontal = job.done["16x9"] ?: it.horizontal,
                note = "Video danneggiato: il file grezzo è in Android/data/com.dualframe.cam/files/Danneggiati"
            )
        }
        PendingStore.remove(ctx, job)
    }

}
