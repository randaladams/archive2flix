package com.randaladams.archive2flix

import java.util.Locale

/** Builds a Kodi-style movie .nfo. TMDB details are used when available, archive.org otherwise. */
object Nfo {
    fun build(
        item: ArchiveItem,
        title: String,
        year: Int?,
        t: TmdbDetails?,
        posterUrl: String?,
        fanartUrl: String?,
    ): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n<movie>\n")

        fun tag(name: String, value: Any?, attrs: String = "") {
            val s = value?.toString()?.trim()
            if (!s.isNullOrEmpty()) sb.append("  <$name$attrs>").append(esc(s)).append("</$name>\n")
        }

        val plot = t?.overview?.takeIf { it.isNotBlank() } ?: item.description
        tag("title", t?.title?.takeIf { it.isNotBlank() } ?: title)
        tag("originaltitle", t?.originalTitle?.takeIf { it.isNotBlank() } ?: title)
        tag("year", t?.year ?: year)
        tag("premiered", t?.releaseDate?.takeIf { it.isNotBlank() } ?: year?.let { "$it-01-01" })
        tag("plot", plot)
        tag("outline", plot.substringBefore("\n").take(300))
        tag("tagline", t?.tagline)
        tag("runtime", t?.runtime ?: item.runtimeMinutes)
        (t?.genres?.takeIf { it.isNotEmpty() } ?: item.subjects).forEach { tag("genre", it) }
        t?.countries?.forEach { tag("country", it) }
        t?.studios?.forEach { tag("studio", it) }
        (t?.directors?.takeIf { it.isNotEmpty() } ?: item.creators).forEach { tag("director", it) }
        t?.writers?.forEach { tag("credits", it) }

        if (t != null && t.votes > 0) {
            sb.append("  <ratings>\n")
            sb.append("    <rating name=\"themoviedb\" max=\"10\" default=\"true\">\n")
            sb.append("      <value>").append(String.format(Locale.US, "%.1f", t.rating)).append("</value>\n")
            sb.append("      <votes>").append(t.votes).append("</votes>\n")
            sb.append("    </rating>\n  </ratings>\n")
        }

        if (t != null) {
            tag("uniqueid", t.id, " type=\"tmdb\" default=\"true\"")
            tag("tmdbid", t.id)
            t.imdbId?.let {
                tag("uniqueid", it, " type=\"imdb\"")
                tag("id", it)
            }
        }
        tag("uniqueid", item.id, " type=\"archive.org\"" + if (t == null) " default=\"true\"" else "")

        posterUrl?.let { tag("thumb", it, " aspect=\"poster\"") }
        fanartUrl?.let { sb.append("  <fanart>\n    <thumb>").append(esc(it)).append("</thumb>\n  </fanart>\n") }

        t?.cast?.forEachIndexed { i, (name, role) ->
            sb.append("  <actor>\n")
            sb.append("    <name>").append(esc(name)).append("</name>\n")
            if (role.isNotBlank()) sb.append("    <role>").append(esc(role)).append("</role>\n")
            sb.append("    <order>").append(i).append("</order>\n")
            sb.append("  </actor>\n")
        }

        tag("tag", "archive.org")
        sb.append("</movie>\n")
        return sb.toString()
    }

    fun esc(s: String): String =
        s.filter { it == '\t' || it == '\n' || it == '\r' || it >= ' ' }
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
}
