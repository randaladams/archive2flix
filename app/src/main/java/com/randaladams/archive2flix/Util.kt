package com.randaladams.archive2flix

import android.text.Html
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/** An HTTP error with its status code, so callers can tell "bad key" from "no network". */
class HttpError(val code: Int, message: String) : IOException(message)

object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("User-Agent", "archive2flix/1.0 (personal media library)")
                    .build()
            )
        }
        .build()

    fun getString(url: String, headers: Map<String, String> = emptyMap()): String {
        val req = Request.Builder().url(url).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw HttpError(r.code, "HTTP ${r.code} from ${r.request.url.host}")
            return r.body.string()
        }
    }

    fun getJson(url: String, headers: Map<String, String> = emptyMap()) = JSONObject(getString(url, headers))

    /** Downloads a small file (artwork) in one go, writing to a temp file first. */
    fun downloadSmall(url: String, dest: File) {
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw HttpError(r.code, "HTTP ${r.code} for artwork")
            tmp.outputStream().use { out -> r.body.byteStream().copyTo(out) }
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) throw IOException("Could not save ${dest.name}")
    }
}

/** archive.org fields can be a string, a number, or an array of strings. */
fun JSONObject.flatString(key: String): String = when (val v = opt(key)) {
    null, JSONObject.NULL -> ""
    is JSONArray -> (0 until v.length()).joinToString("\n") { v.optString(it) }
    else -> v.toString()
}

fun JSONObject.firstString(key: String): String = when (val v = opt(key)) {
    null, JSONObject.NULL -> ""
    is JSONArray -> if (v.length() > 0) v.optString(0) else ""
    else -> v.toString()
}

fun JSONObject.stringList(key: String): List<String> = when (val v = opt(key)) {
    null, JSONObject.NULL -> emptyList()
    is JSONArray -> (0 until v.length()).map { v.optString(it).trim() }.filter { it.isNotEmpty() }
    else -> v.toString().split(';').map { it.trim() }.filter { it.isNotEmpty() }
}

fun String.stripHtml(): String =
    Html.fromHtml(this, Html.FROM_HTML_MODE_LEGACY).toString()
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

private val YEAR = Regex("""\b(18[89]\d|19\d\d|20\d\d)\b""")

fun parseYear(vararg candidates: String?): Int? =
    candidates.firstNotNullOfOrNull { c -> c?.let { YEAR.find(it)?.value?.toInt() } }

/** "01:36:00", "1:36:00", "96 min", "1 hour 36 minutes", "96" → minutes */
fun parseRuntimeMinutes(raw: String): Int? {
    val t = raw.trim().lowercase(Locale.US)
    if (t.isEmpty()) return null
    Regex("""^(\d{1,2}):(\d{2}):(\d{2})""").find(t)?.let {
        return it.groupValues[1].toInt() * 60 + it.groupValues[2].toInt()
    }
    Regex("""^(\d{1,3}):(\d{2})$""").find(t)?.let { return it.groupValues[1].toInt() }
    Regex("""(\d+)\s*h""").find(t)?.let { h ->
        val m = Regex("""(\d+)\s*m""").find(t)?.groupValues?.get(1)?.toInt() ?: 0
        return h.groupValues[1].toInt() * 60 + m
    }
    Regex("""(\d+)""").find(t)?.let { val n = it.value.toInt(); return if (n in 1..600) n else null }
    return null
}

/** archive.org "length" is seconds ("5823.45") or "01:36:03". */
fun parseLengthSeconds(raw: String): Double? {
    val t = raw.trim()
    if (t.isEmpty()) return null
    if (':' in t) {
        val p = t.split(':').map { it.toDoubleOrNull() ?: return null }
        return p.fold(0.0) { acc, v -> acc * 60 + v }
    }
    return t.toDoubleOrNull()
}

fun formatDuration(seconds: Double): String {
    val s = seconds.toLong()
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(Locale.US, "%d:%02d", m, sec)
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "?"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (i >= 2) String.format(Locale.US, "%.1f %s", v, units[i])
    else String.format(Locale.US, "%.0f %s", v, units[i])
}

/** Removes "(1968)" style years and filler from archive.org titles. */
fun cleanTitle(title: String): String =
    title.lineSequence().first()
        .replace(Regex("""\s*[(\[]\s*(18|19|20)\d{2}\s*[)\]]\s*$"""), "")
        .replace(Regex("""\s*[-–:]\s*(full movie|feature film|public domain).*$""", RegexOption.IGNORE_CASE), "")
        .trim()

/** Makes a name safe for SMB/Windows/Kodi folders and files. */
fun safeName(s: String): String =
    s.replace(":", " -")
        .replace(Regex("""[\\/*?"<>|\u0000-\u001F]"""), "")
        .replace(Regex("""\s+"""), " ")
        .trim()
        .trimEnd('.', ' ')
        .take(150)
        .ifBlank { "Untitled" }

/** "Movie name (year)" — the folder and file base name Kodi expects. */
fun kodiBaseName(title: String, year: Int?): String =
    safeName(title) + (year?.let { " ($it)" } ?: "")
