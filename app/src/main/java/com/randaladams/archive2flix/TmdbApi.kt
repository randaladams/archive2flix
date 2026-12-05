package com.randaladams.archive2flix

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

data class TmdbMatch(
    val id: Int,
    val title: String,
    val year: Int?,
    val overview: String,
    val posterPath: String?,
) {
    val posterThumb get() = posterPath?.let { "https://image.tmdb.org/t/p/w185$it" }
}

data class TmdbDetails(
    val id: Int,
    val imdbId: String?,
    val title: String,
    val originalTitle: String,
    val year: Int?,
    val releaseDate: String,
    val overview: String,
    val tagline: String,
    val runtime: Int?,
    val genres: List<String>,
    val studios: List<String>,
    val countries: List<String>,
    val directors: List<String>,
    val writers: List<String>,
    val cast: List<Pair<String, String>>,
    val rating: Double,
    val votes: Int,
    val posterPath: String?,
    val backdropPath: String?,
) {
    val posterUrl get() = posterPath?.let { "https://image.tmdb.org/t/p/w780$it" }
    val fanartUrl get() = backdropPath?.let { "https://image.tmdb.org/t/p/w1280$it" }
}

/** Accepts either a TMDB v3 API key or a v4 "API Read Access Token". */
class TmdbApi(private val key: String) {

    private fun get(path: String, params: Map<String, String>): JSONObject {
        val b = "https://api.themoviedb.org/3/$path".toHttpUrl().newBuilder()
        params.forEach { (k, v) -> b.addQueryParameter(k, v) }
        val headers = mutableMapOf("Accept" to "application/json")
        if (key.length > 40) headers["Authorization"] = "Bearer $key" else b.addQueryParameter("api_key", key)
        return Http.getJson(b.build().toString(), headers)
    }

    fun search(title: String, year: Int?): List<TmdbMatch> {
        fun run(y: Int?): JSONArray = get("search/movie", buildMap {
            put("query", title)
            put("include_adult", "false")
            if (y != null) put("year", y.toString())
        }).getJSONArray("results")

        var arr = run(year)
        if (arr.length() == 0 && year != null) arr = run(null)
        return (0 until minOf(arr.length(), 6)).map { arr.getJSONObject(it) }.map { o ->
            TmdbMatch(
                id = o.getInt("id"),
                title = o.optString("title"),
                year = parseYear(o.optString("release_date")),
                overview = o.optString("overview"),
                posterPath = o.optString("poster_path").takeIf { it.startsWith("/") },
            )
        }
    }

    fun details(id: Int): TmdbDetails {
        val o = get("movie/$id", mapOf("append_to_response" to "credits"))
        fun names(key: String) = o.optJSONArray(key)?.let { a ->
            (0 until a.length()).map { a.getJSONObject(it).optString("name") }.filter { it.isNotBlank() }
        } ?: emptyList()

        val credits = o.optJSONObject("credits")
        val crew = credits?.optJSONArray("crew")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: emptyList()
        val castArr = credits?.optJSONArray("cast")
        val cast = castArr?.let { a ->
            (0 until minOf(a.length(), 15)).map { a.getJSONObject(it) }
                .map { it.optString("name") to it.optString("character") }
        } ?: emptyList()

        return TmdbDetails(
            id = o.getInt("id"),
            imdbId = o.optString("imdb_id").takeIf { it.startsWith("tt") },
            title = o.optString("title"),
            originalTitle = o.optString("original_title"),
            year = parseYear(o.optString("release_date")),
            releaseDate = o.optString("release_date"),
            overview = o.optString("overview"),
            tagline = o.optString("tagline"),
            runtime = o.optInt("runtime").takeIf { it > 0 },
            genres = names("genres"),
            studios = names("production_companies").take(3),
            countries = names("production_countries").take(3),
            directors = crew.filter { it.optString("job") == "Director" }.map { it.optString("name") }.distinct(),
            writers = crew.filter { it.optString("department") == "Writing" }.map { it.optString("name") }.distinct().take(4),
            cast = cast,
            rating = o.optDouble("vote_average", 0.0),
            votes = o.optInt("vote_count", 0),
            posterPath = o.optString("poster_path").takeIf { it.startsWith("/") },
            backdropPath = o.optString("backdrop_path").takeIf { it.startsWith("/") },
        )
    }
}
