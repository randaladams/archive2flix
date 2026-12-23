package com.randaladams.archive2flix

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** What a shared or pasted link points to. */
sealed class LinkTarget {
    /** An item page, e.g. https://archive.org/details/night_of_the_living_dead */
    data class Item(val id: String) : LinkTarget()

    /**
     * A search on the website, turned into the same query for archive.org's search API.
     * [label] is what the website's search box showed; [url] is the original link.
     */
    data class Search(val query: String, val apiSort: String?, val label: String, val url: String) : LinkTarget()

    /** A link, but not to archive.org. */
    data class NotArchive(val url: String) : LinkTarget()
}

object ArchiveLinks {
    private val URL_RE = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

    /** True when the text is, or contains, a web link. */
    fun containsUrl(text: String) = URL_RE.containsMatchIn(text) ||
        text.trim().startsWith("archive.org/", ignoreCase = true) ||
        text.trim().startsWith("www.archive.org/", ignoreCase = true)

    /**
     * Finds the first link in shared text (Chrome often sends "Page title https://…")
     * and works out what it points to. Returns null if there's no link at all.
     */
    fun parse(text: String): LinkTarget? {
        var raw = URL_RE.find(text)?.value
        if (raw == null) {
            val t = text.trim()
            if (t.startsWith("archive.org/", true) || t.startsWith("www.archive.org/", true)) raw = "https://$t"
        }
        raw ?: return null
        raw = raw.trimEnd('.', ',', ')', ']', '!', '?', ';')
        val url = raw.toHttpUrlOrNull() ?: return LinkTarget.NotArchive(raw)
        val host = url.host.lowercase()
        if (host != "archive.org" && !host.endsWith(".archive.org")) return LinkTarget.NotArchive(raw)

        val segs = url.pathSegments.filter { it.isNotBlank() }
        return when (segs.firstOrNull()?.lowercase()) {
            "details" -> {
                val id = segs.getOrNull(1) ?: return websiteSearch(url, collection = null)
                // A collection page with search terms or filters is a search inside that collection.
                val searching = url.queryParameter("query") != null ||
                    url.queryParameterValues("and[]").isNotEmpty() ||
                    url.queryParameter("sort") != null
                if (searching) websiteSearch(url, collection = id) else LinkTarget.Item(id)
            }
            "embed", "download", "stream" -> segs.getOrNull(1)?.let { LinkTarget.Item(it) }
            "search", "search.php" -> websiteSearch(url, collection = null)
            else -> LinkTarget.NotArchive(raw)
        }
    }

    /** Rebuilds what the website searched for: its words, its filters, and its sort order. */
    private fun websiteSearch(url: HttpUrl, collection: String?): LinkTarget.Search {
        val words = url.queryParameter("query")?.trim().orEmpty()
        val ands = url.queryParameterValues("and[]").filterNotNull().map { it.trim() }.filter { it.isNotEmpty() }
        val nots = url.queryParameterValues("not[]").filterNotNull().map { it.trim() }.filter { it.isNotEmpty() }

        val parts = mutableListOf<String>()
        if (words.isNotEmpty()) parts += "($words)"
        collection?.let { parts += "collection:\"$it\"" }
        parts += ands
        // This app only handles videos, so keep results to videos unless the link already chose a media type.
        if (ands.none { it.startsWith("mediatype", ignoreCase = true) }) parts += "mediatype:movies"
        nots.forEach { parts += "NOT $it" }

        // Website sorts look like "-downloads", "titleSorter", "-publicdate".
        val apiSort = url.queryParameter("sort")?.takeIf { it.isNotBlank() }?.let { s ->
            val field = s.removePrefix("-")
            "$field ${if (s.startsWith("-")) "desc" else "asc"}"
        }

        val label = when {
            words.isNotEmpty() && collection != null -> "$words (in $collection)"
            words.isNotEmpty() -> words
            collection != null -> collection
            else -> "archive.org search"
        }
        return LinkTarget.Search(parts.joinToString(" AND "), apiSort, label, url.toString())
    }
}
