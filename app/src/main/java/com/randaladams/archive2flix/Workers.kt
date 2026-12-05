package com.randaladams.archive2flix

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Download → copy pipeline, run by WorkManager so it continues when the app is closed. */
object Transfers {
    const val TAG = "movie"
    const val STAGE_DOWNLOAD = "stage:download"
    const val STAGE_COPY = "stage:copy"
    const val KEY_JOB = "job"
    const val KEY_ERROR = "error"
    const val KEY_DONE = "done"
    const val KEY_TOTAL = "total"

    fun jobTag(id: String) = "job:$id"
    private fun uniqueName(id: String) = "job-$id"

    private fun downloadRequest(job: MovieJob, s: Settings): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf(KEY_JOB to job.jobId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (s.wifiOnlyDownloads) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .addTag(TAG).addTag(jobTag(job.jobId)).addTag(STAGE_DOWNLOAD)
            .build()

    /** Waits for Wi-Fi, then retries every so often until the Pi answers (i.e. you're home). */
    private fun copyRequest(jobId: String, waitForWifi: Boolean): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<CopyWorker>()
            .setInputData(workDataOf(KEY_JOB to jobId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (waitForWifi) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
            .addTag(TAG).addTag(jobTag(jobId)).addTag(STAGE_COPY)
            .build()

    fun start(ctx: Context, job: MovieJob, s: Settings) {
        WorkManager.getInstance(ctx)
            .beginUniqueWork(uniqueName(job.jobId), ExistingWorkPolicy.REPLACE, downloadRequest(job, s))
            .then(copyRequest(job.jobId, waitForWifi = true))
            .enqueue()
    }

    fun copyNow(ctx: Context, jobId: String) {
        JobStore.setNote(ctx, jobId, null)
        WorkManager.getInstance(ctx)
            .enqueueUniqueWork(uniqueName(jobId), ExistingWorkPolicy.REPLACE, copyRequest(jobId, waitForWifi = false))
    }

    fun retry(ctx: Context, job: MovieJob, s: Settings) {
        if (JobStore.videoReady(ctx, job)) copyNow(ctx, job.jobId) else start(ctx, job, s)
    }

    fun cancel(ctx: Context, jobId: String) {
        WorkManager.getInstance(ctx).cancelUniqueWork(uniqueName(jobId))
    }
}

object Notify {
    private const val CHANNEL = "transfers"
    private const val CHANNEL_DONE = "finished"

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads in progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Finished movies", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun openApp(ctx: Context) = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun progress(ctx: Context, jobId: String, title: String, done: Long, total: Long): ForegroundInfo {
        ensureChannels(ctx)
        val pct = if (total > 0) ((done * 100) / total).toInt() else 0
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(if (total > 0) "${formatBytes(done)} of ${formatBytes(total)}" else "Starting…")
            .setProgress(100, pct, total <= 0)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openApp(ctx))
            .build()
        val id = jobId.hashCode()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(id, n)
    }

    fun finished(ctx: Context, jobId: String, title: String, text: String) {
        ensureChannels(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx))
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(jobId.hashCode() + 1, n)
        } catch (_: SecurityException) {
            // Notifications not allowed; the Downloads tab still shows the result.
        }
    }
}

/** Downloads the movie (resumable), its poster and fan art, and writes the .nfo on the phone. */
class DownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val id = inputData.getString(Transfers.KEY_JOB) ?: return@withContext Result.failure()
        val job = JobStore.load(ctx, id)
            ?: return@withContext Result.failure(workDataOf(Transfers.KEY_ERROR to "Job details missing"))
        val dir = JobStore.localDir(ctx, job).apply { mkdirs() }
        val video = File(dir, job.videoName)
        val part = File(dir, job.videoName + ".part")
        JobStore.setNote(ctx, id, null)

        try {
            if (!video.exists()) {
                val needed = job.videoSize - (if (part.exists()) part.length() else 0L)
                val free = dir.usableSpace
                if (job.videoSize > 0 && free < needed + 200L * 1024 * 1024) {
                    return@withContext Result.failure(workDataOf(Transfers.KEY_ERROR to
                        "Not enough space on the phone: need ${formatBytes(needed)}, have ${formatBytes(free)}"))
                }
            }
            runCatching { setForeground(Notify.progress(ctx, id, "Downloading ${job.baseName}", 0, job.videoSize)) }

            File(dir, job.nfoName).writeText(job.nfoXml)
            job.posterUrl?.let { url -> runCatching { Http.downloadSmall(url, File(dir, job.posterName)) } }
            job.fanartUrl?.let { url -> runCatching { Http.downloadSmall(url, File(dir, job.fanartName)) } }

            if (!video.exists()) {
                downloadResumable(ArchiveApi.downloadUrl(job.archiveId, job.videoFile), part, job)
                if (job.videoSize > 0 && part.length() != job.videoSize) {
                    part.delete()
                    throw IOException("Download was incomplete; starting over")
                }
                if (!part.renameTo(video)) throw IOException("Couldn't finish saving the movie file")
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpError) {
            if (e.code in 400..499) Result.failure(workDataOf(Transfers.KEY_ERROR to "archive.org: ${e.message}"))
            else retryOrFail(ctx, id, e)
        } catch (e: IOException) {
            retryOrFail(ctx, id, e)
        }
    }

    private fun retryOrFail(ctx: Context, id: String, e: Exception): Result =
        if (runAttemptCount < 8) {
            JobStore.setNote(ctx, id, "Download interrupted (${e.message}). Will resume automatically.")
            Result.retry()
        } else {
            Result.failure(workDataOf(Transfers.KEY_ERROR to (e.message ?: "Download failed")))
        }

    private suspend fun downloadResumable(url: String, part: File, job: MovieJob) {
        val existing = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(url).apply { if (existing > 0) header("Range", "bytes=$existing-") }.build()
        Http.client.newCall(req).execute().use { resp ->
            if (resp.code == 416 && job.videoSize > 0 && existing >= job.videoSize) return
            if (!resp.isSuccessful) throw HttpError(resp.code, "HTTP ${resp.code} downloading movie")
            val append = resp.code == 206
            val body = resp.body
            val total = when {
                job.videoSize > 0 -> job.videoSize
                body.contentLength() > 0 -> (if (append) existing else 0L) + body.contentLength()
                else -> 0L
            }
            var done = if (append) existing else 0L
            var last = 0L
            FileOutputStream(part, append).use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - last > 1000) {
                            currentCoroutineContext().ensureActive()
                            setProgress(workDataOf(Transfers.KEY_DONE to done, Transfers.KEY_TOTAL to total))
                            runCatching { setForeground(Notify.progress(applicationContext, job.jobId, "Downloading ${job.baseName}", done, total)) }
                            last = now
                        }
                    }
                }
            }
        }
    }
}

/** Copies the finished movie folder to the NAS, retrying until the Pi is reachable. */
class CopyWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val s = Settings(ctx)
        val id = inputData.getString(Transfers.KEY_JOB) ?: return@withContext Result.failure()
        val job = JobStore.load(ctx, id)
            ?: return@withContext Result.failure(workDataOf(Transfers.KEY_ERROR to "Job details missing"))

        if (!s.nasConfigured) {
            return@withContext Result.failure(workDataOf(Transfers.KEY_ERROR to
                "NAS not set up. Fill in Settings, then tap Retry."))
        }
        val dir = JobStore.localDir(ctx, job)
        // Small files first, movie last.
        val files = listOf(job.nfoName, job.posterName, job.fanartName, job.videoName)
            .map { File(dir, it) }.filter { it.exists() }
        if (files.none { it.name == job.videoName }) {
            return@withContext Result.failure(workDataOf(Transfers.KEY_ERROR to
                "Movie file is missing on the phone. Tap Retry to download it again."))
        }

        if (!Nas.reachable(s.smbHost)) {
            JobStore.setNote(ctx, id, "Downloaded. Waiting to be home — the NAS isn't reachable right now.")
            return@withContext Result.retry()
        }
        JobStore.setNote(ctx, id, null)

        val total = files.sumOf { it.length() }
        runCatching { setForeground(Notify.progress(ctx, id, "Copying ${job.baseName} to NAS", 0, total)) }

        try {
            Nas.open(s).use { nas ->
                val folder = nas.join(s.smbPath, job.baseName)
                nas.mkdirs(folder)
                var before = 0L
                var last = 0L
                for (f in files) {
                    nas.upload(f, nas.join(folder, f.name)) { sent ->
                        val done = before + sent
                        setProgress(workDataOf(Transfers.KEY_DONE to done, Transfers.KEY_TOTAL to total))
                        val now = System.currentTimeMillis()
                        if (now - last > 1000) {
                            runCatching { setForeground(Notify.progress(ctx, id, "Copying ${job.baseName} to NAS", done, total)) }
                            last = now
                        }
                    }
                    before += f.length()
                }
            }
            JobStore.markCopied(ctx, id)
            if (s.deleteLocalAfterCopy) dir.deleteRecursively()
            Notify.finished(ctx, id, job.baseName, "Saved to your NAS")
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = Nas.friendlyError(e, s)
            if (Nas.isPermanent(e)) {
                Notify.finished(ctx, id, job.baseName, "Couldn't copy: $msg")
                Result.failure(workDataOf(Transfers.KEY_ERROR to msg))
            } else {
                JobStore.setNote(ctx, id, "Copy interrupted ($msg). Will try again.")
                Result.retry()
            }
        }
    }
}
