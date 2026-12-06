package com.randaladams.archive2flix

import android.content.Context
import android.os.Environment
import org.json.JSONObject
import java.io.File
import java.util.UUID

class Settings(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun s(key: String, def: String = "") = p.getString(key, def) ?: def
    private fun put(key: String, v: String) = p.edit().putString(key, v.trim()).apply()
    private fun b(key: String, def: Boolean) = p.getBoolean(key, def)
    private fun putB(key: String, v: Boolean) = p.edit().putBoolean(key, v).apply()

    var smbHost: String get() = s("smbHost"); set(v) = put("smbHost", v)
    var smbShare: String get() = s("smbShare"); set(v) = put("smbShare", v)
    var smbPath: String get() = s("smbPath", "Movies"); set(v) = put("smbPath", v)
    var smbUser: String get() = s("smbUser"); set(v) = put("smbUser", v)
    var smbPass: String get() = p.getString("smbPass", "") ?: ""; set(v) = p.edit().putString("smbPass", v).apply()
    var smbDomain: String get() = s("smbDomain"); set(v) = put("smbDomain", v)
    var tmdbKey: String get() = s("tmdbKey"); set(v) = put("tmdbKey", v)
    var searchScope: SearchScope
        get() = runCatching { SearchScope.valueOf(s("searchScope", SearchScope.All.name)) }.getOrDefault(SearchScope.All)
        set(v) = put("searchScope", v.name)
    var wifiOnlyDownloads: Boolean get() = b("wifiOnlyDownloads", true); set(v) = putB("wifiOnlyDownloads", v)
    var deleteLocalAfterCopy: Boolean get() = b("deleteLocalAfterCopy", true); set(v) = putB("deleteLocalAfterCopy", v)

    var lastNasFree: Long get() = p.getLong("lastNasFree", -1); set(v) = p.edit().putLong("lastNasFree", v).apply()
    var lastNasTotal: Long get() = p.getLong("lastNasTotal", -1); set(v) = p.edit().putLong("lastNasTotal", v).apply()
    var lastNasCheckedAt: Long get() = p.getLong("lastNasCheckedAt", 0); set(v) = p.edit().putLong("lastNasCheckedAt", v).apply()

    var searchSort: SearchSort
        get() = runCatching { SearchSort.valueOf(s("searchSort", SearchSort.Views.name)) }.getOrDefault(SearchSort.Views)
        set(v) = put("searchSort", v.name)

    val nasConfigured get() = smbHost.isNotBlank() && smbShare.isNotBlank()
}

/** Everything a download needs, saved to disk so it survives app restarts. */
data class MovieJob(
    val jobId: String,
    val archiveId: String,
    val videoFile: String,
    val videoSize: Long,
    val baseName: String,
    val ext: String,
    val nfoXml: String,
    val posterUrl: String?,
    val fanartUrl: String?,
    val createdAt: Long,
) {
    val videoName get() = "$baseName.$ext"
    val nfoName get() = "$baseName.nfo"
    val posterName get() = "$baseName-poster.jpg"
    val fanartName get() = "$baseName-fanart.jpg"

    fun toJson(): JSONObject = JSONObject()
        .put("jobId", jobId).put("archiveId", archiveId).put("videoFile", videoFile)
        .put("videoSize", videoSize).put("baseName", baseName).put("ext", ext)
        .put("nfoXml", nfoXml).put("posterUrl", posterUrl ?: "").put("fanartUrl", fanartUrl ?: "")
        .put("createdAt", createdAt)

    companion object {
        fun fromJson(o: JSONObject) = MovieJob(
            jobId = o.getString("jobId"),
            archiveId = o.getString("archiveId"),
            videoFile = o.getString("videoFile"),
            videoSize = o.optLong("videoSize"),
            baseName = o.getString("baseName"),
            ext = o.optString("ext", "mp4"),
            nfoXml = o.getString("nfoXml"),
            posterUrl = o.optString("posterUrl").ifBlank { null },
            fanartUrl = o.optString("fanartUrl").ifBlank { null },
            createdAt = o.optLong("createdAt"),
        )
    }
}

object JobStore {
    private fun dir(ctx: Context) = File(ctx.filesDir, "jobs").apply { mkdirs() }
    private fun notes(ctx: Context) = ctx.getSharedPreferences("job_notes", Context.MODE_PRIVATE)

    fun save(ctx: Context, job: MovieJob) = File(dir(ctx), "${job.jobId}.json").writeText(job.toJson().toString())

    fun load(ctx: Context, id: String): MovieJob? =
        File(dir(ctx), "$id.json").takeIf { it.exists() }
            ?.let { runCatching { MovieJob.fromJson(JSONObject(it.readText())) }.getOrNull() }

    fun all(ctx: Context): List<MovieJob> =
        dir(ctx).listFiles().orEmpty().filter { it.extension == "json" }
            .mapNotNull { runCatching { MovieJob.fromJson(JSONObject(it.readText())) }.getOrNull() }
            .sortedByDescending { it.createdAt }

    /** App-private folder on the phone; needs no storage permission. */
    fun localDir(ctx: Context, job: MovieJob): File =
        File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: ctx.filesDir, job.jobId)

    fun videoReady(ctx: Context, job: MovieJob) = File(localDir(ctx, job), job.videoName).exists()

    fun setNote(ctx: Context, id: String, note: String?) =
        notes(ctx).edit().apply { if (note == null) remove("note_$id") else putString("note_$id", note) }.apply()

    fun note(ctx: Context, id: String): String? = notes(ctx).getString("note_$id", null)

    fun markCopied(ctx: Context, id: String) = notes(ctx).edit().putBoolean("copied_$id", true).remove("note_$id").apply()
    fun isCopied(ctx: Context, id: String) = notes(ctx).getBoolean("copied_$id", false)

    fun remove(ctx: Context, job: MovieJob) {
        localDir(ctx, job).deleteRecursively()
        File(dir(ctx), "${job.jobId}.json").delete()
        notes(ctx).edit().remove("note_${job.jobId}").remove("copied_${job.jobId}").apply()
    }

    fun clearCopied(ctx: Context) = all(ctx).filter { isCopied(ctx, it.jobId) }.forEach { remove(ctx, it) }

    /** Gathers TMDB details (if a match was picked), writes the .nfo text, and saves the job. */
    fun create(
        ctx: Context,
        item: ArchiveItem,
        file: ArchiveFile,
        title: String,
        year: Int?,
        match: TmdbMatch?,
        tmdbKey: String,
    ): MovieJob {
        val details = match?.let { TmdbApi(tmdbKey).details(it.id) }
        val finalTitle = details?.title?.takeIf { it.isNotBlank() } ?: title.trim()
        val finalYear = details?.year ?: year
        val poster = details?.posterUrl ?: "https://archive.org/services/img/${item.id}"
        val fanart = details?.fanartUrl
        val job = MovieJob(
            jobId = UUID.randomUUID().toString().replace("-", "").take(12),
            archiveId = item.id,
            videoFile = file.name,
            videoSize = file.size,
            baseName = kodiBaseName(finalTitle, finalYear),
            ext = file.extension,
            nfoXml = Nfo.build(item, finalTitle, finalYear, details, poster, fanart),
            posterUrl = poster,
            fanartUrl = fanart,
            createdAt = System.currentTimeMillis(),
        )
        save(ctx, job)
        return job
    }
}
