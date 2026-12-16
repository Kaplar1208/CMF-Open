package dev.cmfcompanion.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI

/** What an app can put on the watch. Implemented by [SessionScreen]; tests use a fake. */
interface AppScreen {
    suspend fun status(line1: String, line2: String, playing: Boolean)
    suspend fun card(title: String, body: String)
    suspend fun ticker(value: String, tempC: Int)
    suspend fun menu(rows: List<Pair<String, String>>)
    suspend fun buzz()
}

/** Per-app `watch.storage`, persisted by the host. Values are JSON text. */
interface AppStorage {
    fun loadAll(appId: String): Map<String, String>
    /** An empty [json] removes the key. */
    fun put(appId: String, key: String, json: String)
}

class HttpRequest(val url: String, val method: String, val headers: Map<String, String>, val body: String?)
class HttpResponse(val url: String, val status: Int, val statusText: String, val headers: Map<String, String>, val body: String)

fun interface AppHttp {
    suspend fun fetch(req: HttpRequest): HttpResponse
}

/** A position from the phone; [accuracyM] is the radius in metres, when known. */
data class GeoFix(val lat: Double, val lon: Double, val accuracyM: Double?, val timeMs: Long)

/** The phone's location for `watch.location()` (apps with `permissions: ['location']`). */
fun interface AppLocation {
    /** A fix no older than [maxAgeMs], or null when there is none or no permission. */
    suspend fun current(maxAgeMs: Long): GeoFix?
}

/** Plain [HttpURLConnection] client: enough for JSON APIs (open-meteo, coingecko, Supabase). */
class UrlConnectionHttp(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 15_000,
    private val maxBodyBytes: Int = 2 * 1024 * 1024,
) : AppHttp {
    override suspend fun fetch(req: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        val uri = URI(req.url)
        require(uri.scheme == "https" || uri.scheme == "http") { "only http(s) URLs" }
        val conn = uri.toURL().openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.requestMethod = req.method.uppercase()
            conn.setRequestProperty("User-Agent", "cmf-companion")
            req.headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (req.body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(req.body.toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            // No InputStream.readNBytes: it needs Android API 33.
            val bytes = stream?.use { s ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    require(out.size() <= maxBodyBytes) { "response larger than $maxBodyBytes bytes" }
                }
                out.toByteArray()
            } ?: ByteArray(0)
            val headers = conn.headerFields.filterKeys { it != null }
                .mapKeys { it.key.lowercase() }.mapValues { it.value.joinToString(", ") }
            HttpResponse(req.url, status, conn.responseMessage ?: "", headers, String(bytes, Charsets.UTF_8))
        } finally {
            conn.disconnect()
        }
    }
}
