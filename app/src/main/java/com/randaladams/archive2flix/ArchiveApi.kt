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

data class ArchiveFile(
    val name: String,
    val format: String,
    val size: Long,
    val width: Int = 0,
    val height: Int = 0,
    val lengthSec: Double? = null,
    val isOriginal: Boolean = false,
    /** The uploaded video this file was made from (itself, if it's the upload). */
    val sourceName: String = name,
) {
    val sizeLabel get() = formatBytes(size)
    val extension get() = name.substringAfterLast('.', "mp4").lowercase()

    val resolutionLabel: String?
        get() = if (height <= 0) null else {
            val tag = when {
                height >= 2000 -> "4K"
                height >= 1000 -> "1080p"
                height >= 700 -> "720p"
                height >= 560 -> "576p"
                height >= 460 -> "480p"
                else -> "${height}p"
            }
            if (width > 0) "$width×$height ($tag)" else tag
        }

    val durationLabel: String? get() = lengthSec?.takeIf { it > 0 }?.let { formatDuration(it) }

    val bitrateLabel: String?
        get() = lengthSec?.takeIf { it > 0 && size > 0 }?.let {
            val mbps = size * 8 / it / 1_000_000
            if (mbps >= 1) String.format(java.util.Locale.US, "%.1f Mbps", mbps)
            else String.format(java.util.Locale.US, "%.0f kbps", mbps * 1000)
        }
}

/** One distinct video in an item, with every playable version of it. */
data class VideoGroup(val label: String, val lengthSec: Double?, val files: List<ArchiveFile>)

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
    /** The same files grouped by the video they came from (an item can hold several parts/episodes). */
    val groups: List<VideoGroup>,
    /** "movies", "collection", "texts"… */
    val mediatype: String = "",
) {
    val detailsUrl get() = "https://archive.org/details/$id"
}

/** Which part of archive.org to search. */
enum class SearchScope(val label: String) {
    All("All videos"),
    Open("Public domain / CC"),
    FeatureFilms("Feature Films"),
}

/** How archive.org orders results. Sorting happens on archive.org, so it covers every page. */
enum class SearchSort(val label: String, val apiSort: String?, val siteSort: String?) {
    Views("Most viewed", "downloads desc", "-downloads"),
    Relevance("Best match", null, null),
    Newest("Newest uploads", "publicdate desc", "-publicdate"),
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

    fun search(query: String, scope: SearchScope, sort: SearchSort, page: Int): List<ArchiveResult> {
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
        // "Best match" has nothing to rank by without search words, so fall back to views.
        return runQuery(q, sort.apiSort ?: if (words.isEmpty()) "downloads desc" else null, page)
    }

    /**
     * Runs a query exactly as given — used for links from the archive.org website, so results
     * match what Chrome showed. [apiSort] is e.g. "downloads desc", or null for best match.
     */
    fun searchRaw(query: String, apiSort: String?, page: Int): List<ArchiveResult> = runQuery(query, apiSort, page)

    private fun runQuery(q: String, order: String?, page: Int): List<ArchiveResult> {
        val url = "https://archive.org/advancedsearch.php".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .apply {
                listOf("identifier", "title", "year", "date", "description", "downloads")
                    .forEach { addQueryParameter("fl[]", it) }
                if (order != null) addQueryParameter("sort[]", order)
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

        val all = (0 until files.length()).map { files.getJSONObject(it) }
        val byName = all.associateBy { it.optString("name") }
        val playable = all.mapNotNull { f ->
            val name = f.optString("name")
            val fmt = f.optString("format")
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in PLAYABLE_EXT || fmt !in FORMAT_RANK) null
            else {
                val isOriginal = f.optString("source") != "derivative"
                val source = if (isOriginal) name else f.optString("original").ifBlank { name }
                ArchiveFile(
                    name = name,
                    format = fmt,
                    size = f.optString("size").toLongOrNull() ?: 0L,
                    width = f.optString("width").toIntOrNull() ?: 0,
                    height = f.optString("height").toIntOrNull() ?: 0,
                    lengthSec = parseLengthSeconds(f.optString("length"))
                        ?: parseLengthSeconds(byName[source]?.optString("length").orEmpty()),
                    isOriginal = isOriginal,
                    sourceName = source,
                )
            }
        }.sortedWith(compareBy<ArchiveFile> { FORMAT_RANK.indexOf(it.format) }.thenByDescending { it.size })

        // Keep groups in archive.org's own file order (usually part 1, part 2…).
        val order = all.map { it.optString("name") }
        val groups = playable.groupBy { it.sourceName }
            .map { (source, versions) ->
                val src = byName[source]
                val label = src?.optString("title")?.takeIf { it.isNotBlank() }
                    ?: versions.firstNotNullOfOrNull { v -> byName[v.name]?.optString("title")?.takeIf { it.isNotBlank() } }
                    ?: source.substringAfterLast('/').substringBeforeLast('.')
                VideoGroup(label, versions.firstNotNullOfOrNull { it.lengthSec }, versions)
            }
            .sortedBy { g -> order.indexOf(g.files.first().sourceName).let { if (it < 0) Int.MAX_VALUE else it } }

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
            groups = groups,
            mediatype = m.firstString("mediatype").lowercase(),
        )
    }

    /** The same search on the archive.org website. */
    fun searchPageUrl(query: String, scope: SearchScope, sort: SearchSort): String {
        val b = "https://archive.org/search".toHttpUrl().newBuilder()
            .addQueryParameter("query", query.trim())
            .addQueryParameter("and[]", "mediatype:\"movies\"")
        if (scope == SearchScope.FeatureFilms) b.addQueryParameter("and[]", "collection:\"feature_films\"")
        sort.siteSort?.let { b.addQueryParameter("sort", it) }
        return b.build().toString()
    }

    fun downloadUrl(id: String, fileName: String): String =
        "https://archive.org/download".toHttpUrl().newBuilder()
            .addPathSegment(id)
            .addPathSegments(fileName)
            .build()
            .toString()
}
