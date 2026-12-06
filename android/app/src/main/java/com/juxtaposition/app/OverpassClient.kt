package com.juxtaposition.app

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject

/**
 * Asks the public OpenStreetMap (Overpass) servers for nearby places straight from the phone.
 * The phone's own connection is not rate-limited like a shared cloud server's address, and several
 * mirrors are tried with staggered starts: the first good answer wins and the rest are cancelled.
 */
object OverpassClient {
    val MIRRORS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://overpass.openstreetmap.fr/api/interpreter",
    )
    val TYPES = listOf("restaurant", "fast_food", "cafe")
    private const val USER_AGENT = "NearbyEats-Android/1.4 (personal app)"
    private const val MAX_RESULTS = 250 // nearest N after sorting; the query is not capped (a cap would keep arbitrary, not nearest, places)

    /** Seconds Overpass may spend on a query: more for bigger areas. */
    fun timeoutSec(radiusM: Int) = minOf(60, 25 + Math.round(radiusM / 1000.0 * 8).toInt())

    fun buildQuery(lat: Double, lng: Double, radiusM: Int, types: List<String> = TYPES): String {
        // Exact matches on nodes and ways only (no relations: costly to resolve, almost never restaurants).
        val around = "(around:$radiusM,$lat,$lng)"
        val clauses = types.joinToString("") { "node[\"amenity\"=\"$it\"][\"name\"]$around;way[\"amenity\"=\"$it\"][\"name\"]$around;" }
        return "[out:json][timeout:${timeoutSec(radiusM)}];($clauses);out center tags;"
    }

    /** `post(url, query)` returns the response body or throws. Injectable for tests. */
    suspend fun nearby(
        lat: Double, lng: Double, radiusM: Int,
        mirrors: List<String> = MIRRORS, hedgeMs: Long = 3000, timeoutMs: Int = (timeoutSec(radiusM) + 5) * 1000,
        post: suspend (String, String, Int) -> String = ::httpPost,
    ): NearbyResult {
        val query = buildQuery(lat, lng, radiusM)
        val (winner, body) = firstSuccess(mirrors, hedgeMs) { url ->
            checkBody(post(url, query, timeoutMs)) // a bad answer fails THIS mirror, so the others still get their turn
        }
        return parse(body, lat, lng, radiusM).copy(via = URL(winner).host)
    }

    /**
     * Accepts a mirror's answer only if it is real JSON data. A busy mirror may answer HTTP 200 with an XML or HTML error page,
     * or with an empty list plus a "remark"; both are failures of that mirror, never "no places" and never a crash later on.
     */
    internal fun checkBody(text: String): String {
        val trimmed = text.trimStart()
        val json = if (trimmed.startsWith("{")) runCatching { JSONObject(trimmed) }.getOrNull() else null
        if (json == null) throw java.io.IOException(describeBadBody(trimmed))
        val remark = json.optString("remark")
        val empty = (json.optJSONArray("elements")?.length() ?: 0) == 0
        if (empty && Regex("(?i)error|timed out|out of memory|too busy").containsMatchIn(remark)) {
            throw java.io.IOException(remark.removePrefix("runtime error: ").take(60))
        }
        if (!json.has("elements")) throw java.io.IOException("unexpected reply")
        return text
    }

    /** A short reason for an XML/HTML/plain-text reply: the server's own message when it gives one. */
    internal fun describeBadBody(body: String): String {
        val message = Regex("(?is)<remark>\\s*(.*?)\\s*</remark>").find(body)?.groupValues?.get(1)
            ?: Regex("(?is)<strong[^>]*>\\s*Error\\s*</strong>\\s*:?\\s*(.*?)</p>").find(body)?.groupValues?.get(1)
        val clean = message?.replace(Regex("<[^>]*>"), "")?.removePrefix("runtime error: ")?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        return if (clean.isNotEmpty()) clean.take(60) else "busy (sent a web page, not data)"
    }

    /** Mirror i starts after i * hedgeMs. The first success wins and cancels the rest; if all fail, the error names each. */
    internal suspend fun <T> firstSuccess(mirrors: List<String>, hedgeMs: Long, attempt: suspend (String) -> T): Pair<String, T> = coroutineScope {
        val results = Channel<Pair<String, Result<T>>>(Channel.UNLIMITED)
        val jobs = mirrors.mapIndexed { i, url ->
            launch {
                delay(i * hedgeMs)
                val r = try { Result.success(attempt(url)) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Result.failure(e) }
                results.send(url to r)
            }
        }
        val errors = mutableListOf<String>()
        repeat(mirrors.size) {
            val (url, result) = results.receive()
            result.onSuccess { value -> jobs.forEach { j -> j.cancel() }; return@coroutineScope url to value }
            result.onFailure { e -> errors += "${URL(url).host}: ${describe(e)}" }
        }
        throw ApiException(errors.joinToString("; "))
    }

    private fun describe(e: Throwable) = when (e) {
        is java.net.SocketTimeoutException -> "timeout"
        is java.net.UnknownHostException -> "no connection"
        else -> e.message ?: e.javaClass.simpleName
    }

    private suspend fun httpPost(url: String, query: String, timeoutMs: Int): String = suspendCancellableCoroutine { cont ->
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        cont.invokeOnCancellation { runCatching { conn.disconnect() } } // unblocks the reader thread
        Thread {
            try {
                conn.outputStream.use { it.write(("data=" + URLEncoder.encode(query, "UTF-8")).toByteArray()) }
                val code = conn.responseCode
                if (code !in 200..299) throw java.io.IOException("HTTP $code")
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                if (cont.isActive) cont.resume(text)
            } catch (e: Throwable) {
                if (cont.isActive) cont.resumeWithException(e)
            } finally {
                runCatching { conn.disconnect() }
            }
        }.start()
    }

    fun parse(json: String, lat: Double, lng: Double, radiusM: Int): NearbyResult {
        val elements = JSONObject(json).optJSONArray("elements")
        val seen = HashSet<String>()
        val out = ArrayList<Place>()
        for (i in 0 until (elements?.length() ?: 0)) {
            val el = elements!!.getJSONObject(i)
            val tags = el.optJSONObject("tags") ?: continue
            val name = tags.optString("name").takeIf { it.isNotEmpty() } ?: continue
            val center = el.optJSONObject("center")
            val plat = if (el.has("lat")) el.getDouble("lat") else center?.optDouble("lat", Double.NaN) ?: Double.NaN
            val plng = if (el.has("lon")) el.getDouble("lon") else center?.optDouble("lon", Double.NaN) ?: Double.NaN
            if (plat.isNaN() || plng.isNaN()) continue
            val key = "${name.lowercase()}|%.4f|%.4f".format(plat, plng)
            if (!seen.add(key)) continue
            val km = Geo.distanceKm(lat, lng, plat, plng)
            val bearing = Geo.bearingDeg(lat, lng, plat, plng)
            fun tag(vararg k: String) = k.firstNotNullOfOrNull { tags.optString(it).takeIf { v -> v.isNotEmpty() } }
            out += Place(
                id = "osm:${el.optString("type")}/${el.optLong("id")}", name = name, type = tags.optString("amenity", "restaurant"),
                cuisine = tag("cuisine")?.replace(";", ", ")?.replace("_", " "),
                lat = plat, lng = plng, distanceKm = Math.round(km * 100) / 100.0, bearingDeg = bearing, direction = Geo.compass(bearing),
                address = listOfNotNull(tag("addr:housenumber"), tag("addr:street"), tag("addr:suburb", "addr:neighbourhood"), tag("addr:city"))
                    .joinToString(", ").takeIf { it.isNotEmpty() },
                openingHours = tag("opening_hours"), phone = tag("phone", "contact:phone"), website = tag("website", "contact:website"),
                vegetarian = when (tags.optString("diet:vegetarian")) { "only" -> "only"; "yes" -> "yes"; else -> null },
            )
        }
        return NearbyResult(radiusM, out.sortedBy { it.distanceKm }.take(MAX_RESULTS))
    }
}

/** Raised when no OpenStreetMap mirror gave a usable answer. */
class ApiException(message: String) : Exception(message)
