package com.randaladams.archive2flix

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import java.io.IOException

data class ArchiveResult(
    val id: String,
    val title: String,
    val year: Int?,
    val description: String,
    val downloads: Long,
) {
    val thumbUrl get() = "https://archive.org/services/img/$id"
}

data class ArchiveFile(val name: String, val format: String, val size: Long) {
    val sizeLabel get() = formatBytes(size)
    val extension get() = name.substringAfterLast('.', "mp4").lowercase()
}

data class ArchiveItem(
    val id: String,
    val title: String,
    val year: Int?,
    val description: String,
    val runtimeMinutes: Int?,
    val subjects: List<String>,
    val creators: List<String>,
    /** Files your Media3/ExoPlayer app can play, best first. */
    val playable: List<ArchiveFile>,
)

/** Which part of archive.org to search. */
enum class SearchScope(val label: String) {
    All("All videos"),
    Open("Public domain / CC"),
    FeatureFilms("Feature Films"),
}

object ArchiveApi {
    /**
     * archive.org formats that are MP4 with H.264 video — safe for Media3 ExoPlayer on a Fire TV.
     * Derived H.264 copies come first because archive.org encodes them consistently; the uploader's
     * own "MPEG4" original can be higher quality but its codec isn't guaranteed.
     */
    private val FORMAT_RANK = listOf("h.264 HD", "h.264", "h.264 IA", "MPEG4", "512Kb MPEG4")
    private val PLAYABLE_EXT = setOf("mp4", "m4v")
    const val PAGE_SIZE = 40

    fun search(query: String, scope: SearchScope, page: Int): List<ArchiveResult> {
        val words = query.replace(Regex("""[+\-!(){}\[\]^"~*?:\\/&|]"""), " ")
            .trim().split(Regex("""\s+""")).filter { it.isNotBlank() }
        val q = buildString {
            append("mediatype:movies")
            when (scope) {
                SearchScope.All -> Unit
                SearchScope.Open ->
                    append(" AND (collection:feature_films OR licenseurl:*publicdomain* OR licenseurl:*creativecommons*)")
                SearchScope.FeatureFilms -> append(" AND collection:feature_films")
            }
            append(" AND format:(\"h.264\" OR \"h.264 HD\" OR \"h.264 IA\" OR \"MPEG4\" OR \"512Kb MPEG4\")")
            if (words.isNotEmpty()) append(" AND title:(${words.joinToString(" AND ")})")
        }
        val url = "https://archive.org/advancedsearch.php".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .apply {
                listOf("identifier", "title", "year", "date", "description", "downloads")
                    .forEach { addQueryParameter("fl[]", it) }
                if (words.isEmpty()) addQueryParameter("sort[]", "downloads desc")
            }
            .addQueryParameter("rows", PAGE_SIZE.toString())
            .addQueryParameter("page", page.toString())
            .addQueryParameter("output", "json")
            .build()

        val docs = Http.getJson(url.toString()).getJSONObject("response").getJSONArray("docs")
        return (0 until docs.length()).map { docs.getJSONObject(it) }.map { d ->
            val id = d.getString("identifier")
            val title = d.firstString("title").ifBlank { id }
            ArchiveResult(
                id = id,
                title = title,
                year = parseYear(d.firstString("year"), d.firstString("date"), title),
                description = d.flatString("description").stripHtml(),
                downloads = d.optLong("downloads", 0),
            )
        }
    }

    fun item(id: String): ArchiveItem {
        val url = "https://archive.org/metadata".toHttpUrl().newBuilder().addPathSegment(id).build()
        val root = Http.getJson(url.toString())
        val m = root.optJSONObject("metadata") ?: throw IOException("archive.org has no details for $id")
        val files = root.optJSONArray("files") ?: JSONArray()

        val playable = (0 until files.length()).map { files.getJSONObject(it) }.mapNotNull { f ->
            val name = f.optString("name")
            val fmt = f.optString("format")
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in PLAYABLE_EXT || fmt !in FORMAT_RANK) null
            else ArchiveFile(name, fmt, f.optString("size").toLongOrNull() ?: 0L)
        }.sortedWith(compareBy<ArchiveFile> { FORMAT_RANK.indexOf(it.format) }.thenByDescending { it.size })

        val title = m.firstString("title").ifBlank { id }
        val junkSubjects = Regex("film|movie|public domain|video", RegexOption.IGNORE_CASE)
        return ArchiveItem(
            id = id,
            title = title,
            year = parseYear(m.firstString("year"), m.firstString("date"), title),
            description = m.flatString("description").stripHtml(),
            runtimeMinutes = parseRuntimeMinutes(m.firstString("runtime")),
            subjects = m.stringList("subject").filterNot { junkSubjects.containsMatchIn(it) }.take(4),
            creators = m.stringList("director").ifEmpty { m.stringList("creator") }.take(3),
            playable = playable,
        )
    }

    fun downloadUrl(id: String, fileName: String): String =
        "https://archive.org/download".toHttpUrl().newBuilder()
            .addPathSegment(id)
            .addPathSegments(fileName)
            .build()
            .toString()
}
