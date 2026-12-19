package com.LayarKacaProvider

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Interceptor
import org.jsoup.nodes.Element
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class LayarKacaProvider : MainAPI() {
    companion object {
        private const val DEBUG_TAG = "LAYARKACA_DEBUG"
        private const val PLAYBACK_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36"
        // Simpan rating asli dari kartu poster agar halaman detail konsisten (termasuk saat redirect domain)
        private val posterRatingCache = ConcurrentHashMap<String, Double>()
    }

    private fun ratingCacheKey(url: String?): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val path = try { URI(raw).path.orEmpty() } catch (_: Exception) { raw.substringBefore("?").substringBefore("#") }
        return path.trimEnd('/').lowercase().takeIf { it.isNotEmpty() }
    }

    override var mainUrl = "https://tv13.lk21official.cc"
    override var name = "LayarKaca21"
    override val hasMainPage = true
    override var lang = "id"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    // =========================================================================
    // KATEGORI LENGKAP & ANTI-DDOS (SESUAI WEB LK21)
    // =========================================================================
    override val mainPage = mainPageOf(
        // Urutan bagian sesuai beranda tv13.lk21official.cc
        "top-movie-today/" to "Film Unggulan",
        "latest/" to "Film Terbaru",
        "top-series-today" to "SERIES UNGGULAN",
        "latest-series/" to "SERIES UPDATE",
        "populer/" to "TOP BULAN INI",
        "nonton-bareng-keluarga/" to "Nonton Bareng Keluarga",
        "genre/action/" to "Action Terbaru",
        "maraton-drakor/" to "Maraton Drakor",
        "genre/horror/" to "Horror Terbaru",
        "genre/romance/" to "Romance Terbaru",
        "genre/comedy/" to "Comedy Terbaru",
        "country/south-korea/" to "Korea Terbaru",
        "country/thailand/" to "Thailand Terbaru",
        "country/india/" to "India Terbaru",
        "release/" to "Daftar Lengkap Film Terbaru"
    )

    // Fitur wajib agar server LK21 tidak memblokir koneksi kita
    override var sequentialMainPage = true
    override var sequentialMainPageDelay = 250L

    // =========================================================================
    // INFINITE SCROLL HOME PAGE
    // =========================================================================
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val rawData = request.data.trimStart('/')
        val path = rawData.substringBefore('?').trimEnd('/')
        val query = rawData.substringAfter('?', "")
        // Aturan Path LK21: Halaman 1 tanpa "page/1", Halaman 2 dst menggunakan "page/x/"
        val url = when {
            page <= 1 -> "$mainUrl/$path" + if (query.isNotEmpty()) "?$query" else ""
            query.isNotEmpty() -> "$mainUrl/$path?$query&paged=$page"
            else -> "$mainUrl/$path/page/$page/"
        }

        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
            "Accept" to "*/*",
            "Referer" to "$mainUrl/"
        )

        val document = app.get(url, headers = headers).document
        val elements = document.select("div#post-container article, div.grid-archive article, div.widget article, article.item")

        val list = elements.mapNotNull { element ->
            toSearchResult(element)
        }

        return newHomePageResponse(request, list, list.isNotEmpty())
    }

    // =========================================================================
    // RC4 DECRYPT
    // =========================================================================
    /**
     * Collect player payloads without depending on one exact LK21 DOM layout.
     * LK21 has used both #player-list/#player-select and class/data-attribute
     * variants. Read each possible attribute independently so a placeholder
     * data-url (for example "#") cannot hide a valid href/value fallback.
     */
    private fun extractPlayerPayloads(document: Document): List<String> {
        val result = linkedSetOf<String>()
        val playerAttributeNames = listOf(
            "data-url", "data-src", "data-embed", "data-link", "data-iframe",
            "data-player", "href", "value", "src"
        )
        val playerElementSelector =
            "a, option, [data-url], [data-src], [data-embed], [data-link], [data-iframe], [data-player]"

        fun isPlayerContext(element: Element): Boolean {
            fun hasPlayerMarker(node: Element): Boolean {
                val marker = (node.id() + " " + node.className()).lowercase()
                return listOf("player", "source", "server", "video").any { marker.contains(it) } ||
                    node.hasAttr("data-player")
            }
            return hasPlayerMarker(element) || element.parents().any { hasPlayerMarker(it) }
        }

        fun isUsablePayload(value: String): Boolean {
            val candidate = value.trim()
            if (candidate.isEmpty() || candidate == "#" || candidate.startsWith("javascript:", true) ||
                candidate.equals("about:blank", true)) return false
            if (candidate.startsWith("http://", true) || candidate.startsWith("https://", true) ||
                candidate.startsWith("//")) return true
            // Player values may be RC4-encrypted Base64 rather than a URL.
            return candidate.length >= 16 && candidate.matches(Regex("[A-Za-z0-9+/=_-]+"))
        }

        // Keep the known selectors first to preserve the site's current order.
        document.select("ul#player-list li a, select#player-select option").forEach { element ->
            playerAttributeNames.forEach { attr ->
                val value = element.attr(attr).trim()
                if (isUsablePayload(value)) result.add(value)
            }
        }

        // Fallback for renamed IDs/classes and data-* based player controls.
        document.select(playerElementSelector).forEach { element ->
            val inPlayerContext = isPlayerContext(element)
            playerAttributeNames.forEach { attr ->
                val value = element.attr(attr).trim()
                if (!isUsablePayload(value)) return@forEach

                val isKnownPlayerUrl = value.contains("/iframe3/", true) ||
                    value.contains("/iframe/", true) ||
                    value.contains("videonode.de", true) ||
                    value.contains("playcdn", true) ||
                    value.contains("turbovip", true) ||
                    value.contains("hydrax", true) ||
                    value.contains("abyss", true) ||
                    value.contains("hownetwork", true) ||
                    value.contains("cast", true)

                if (inPlayerContext || isKnownPlayerUrl) result.add(value)
            }
        }
        return result.toList()
    }

    private fun decryptRC4(key: String, encryptedBase64: String): String {
        return try {
            val cipher = android.util.Base64.decode(encryptedBase64, android.util.Base64.DEFAULT)
            val s = IntArray(256) { it }
            var j = 0
            for (i in 0..255) {
                j = (j + s[i] + key[i % key.length].code) % 256
                val temp = s[i]; s[i] = s[j]; s[j] = temp
            }
            var i = 0; j = 0
            val result = ByteArray(cipher.size)
            for (k in cipher.indices) {
                i = (i + 1) % 256
                j = (j + s[i]) % 256
                val temp = s[i]; s[i] = s[j]; s[j] = temp
                val kStream = s[(s[i] + s[j]) % 256]
                result[k] = ((cipher[k].toInt() and 0xFF) xor kStream).toByte()
            }
            String(result, Charsets.UTF_8)
        } catch (e: Exception) { "" }
    }

    private fun originOf(url: String): String? = try {
        val uri = URI(url)
        if (uri.scheme.isNullOrBlank() || uri.host.isNullOrBlank()) null
        else "${uri.scheme}://${uri.host}${if (uri.port > 0) ":${uri.port}" else ""}"
    } catch (_: Exception) {
        null
    }

    private fun resolveAgainst(baseUrl: String, value: String): String? = try {
        value.takeIf { it.isNotBlank() }?.let { URI(baseUrl).resolve(it).toString() }
    } catch (_: Exception) {
        null
    }

    private fun hostMatches(url: String, domain: String): Boolean = try {
        val host = URI(url).host?.lowercase() ?: return false
        host == domain || host.endsWith(".$domain")
    } catch (_: Exception) {
        false
    }

    /**
     * videonode.de/iframe3/... adalah wrapper.
     *
     * P2P current contract (P1B-P1E, 2026-09-16):
     *   POST /api.php
     *   host=p2p&id=<wrapper-id>
     *   -> {"embedUrl":"https://playcdn.de/<opaque>?..."}
     *
     * Server lain belum diinvestigasi pada tahap ini, jadi untuk Turbo/Cast/
     * Hydrax jalur static iframe lama dipertahankan byte-for-byte secara konsep.
     */
    private suspend fun resolveVideonode(url: String, pageReferer: String): String? {
        if (!hostMatches(url, "videonode.de")) return url

        return try {
            val wrapperUri = URI(url)
            val pathParts = wrapperUri.path
                ?.trim('/')
                ?.split('/')
                .orEmpty()

            val isCurrentP2p =
                pathParts.size >= 3 &&
                    pathParts[0].equals("iframe3", ignoreCase = true) &&
                    pathParts[1].equals("p2p", ignoreCase = true)

            val isCurrentTurboVip =
                pathParts.size >= 3 &&
                    pathParts[0].equals("iframe3", ignoreCase = true) &&
                    pathParts[1].equals("turbovip", ignoreCase = true)

            val isCurrentCast =
                pathParts.size >= 3 &&
                    pathParts[0].equals("iframe3", ignoreCase = true) &&
                    pathParts[1].equals("cast", ignoreCase = true)

            val isCurrentHydrax =
                pathParts.size >= 3 &&
                    pathParts[0].equals("iframe3", ignoreCase = true) &&
                    pathParts[1].equals("hydrax", ignoreCase = true)

            if (isCurrentP2p) {
                val wrapperId = pathParts[2].takeIf { it.isNotBlank() }
                    ?: return null
                val wrapperOrigin = originOf(url) ?: "https://videonode.de"

                Log.d(
                    DEBUG_TAG,
                    "resolver=P2P current wrapperHost=${wrapperUri.host} idLength=${wrapperId.length}"
                )

                val apiResponse = app.post(
                    url = "$wrapperOrigin/api.php",
                    headers = mapOf(
                        "User-Agent" to PLAYBACK_UA,
                        "Accept" to "*/*",
                        "Content-Type" to "application/x-www-form-urlencoded",
                        "Origin" to wrapperOrigin,
                        "Referer" to url
                    ),
                    data = mapOf(
                        "host" to "p2p",
                        "id" to wrapperId
                    )
                )

                val embedUrl = tryParseJson<VideonodeApiResponse>(apiResponse.text)
                    ?.embedUrl
                    ?.takeIf { it.isNotBlank() }

                val resolved = embedUrl?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver=P2P current apiStatus=${apiResponse.code} " +
                        "embedHost=${resolved?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()} " +
                        "embedPath=${resolved?.let { runCatching { URI(it).path }.getOrNull() }.orEmpty()}"
                )
                resolved
            } else if (isCurrentTurboVip) {
                val wrapperId = pathParts[2].takeIf { it.isNotBlank() }
                    ?: return null
                val wrapperOrigin = originOf(url) ?: "https://videonode.de"

                Log.d(
                    DEBUG_TAG,
                    "resolver=TurboVIP current wrapperHost=${wrapperUri.host} idLength=${wrapperId.length}"
                )

                val apiResponse = app.post(
                    url = "$wrapperOrigin/api.php",
                    headers = mapOf(
                        "User-Agent" to PLAYBACK_UA,
                        "Accept" to "*/*",
                        "Content-Type" to "application/x-www-form-urlencoded",
                        "Origin" to wrapperOrigin,
                        "Referer" to url
                    ),
                    data = mapOf(
                        "host" to "turbovip",
                        "id" to wrapperId
                    )
                )

                val embedUrl = tryParseJson<VideonodeApiResponse>(apiResponse.text)
                    ?.embedUrl
                    ?.takeIf { it.isNotBlank() }

                val resolved = embedUrl?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver=TurboVIP current apiStatus=${apiResponse.code} " +
                        "embedHost=${resolved?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()} " +
                        "embedPath=${resolved?.let { runCatching { URI(it).path }.getOrNull() }.orEmpty()}"
                )
                resolved
            } else if (isCurrentCast) {
                val wrapperId = pathParts[2].takeIf { it.isNotBlank() }
                    ?: return null
                val wrapperOrigin = originOf(url) ?: "https://videonode.de"

                Log.d(
                    DEBUG_TAG,
                    "resolver=CAST current wrapperHost=${wrapperUri.host} idLength=${wrapperId.length}"
                )

                val apiResponse = app.post(
                    url = "$wrapperOrigin/api.php",
                    headers = mapOf(
                        "User-Agent" to PLAYBACK_UA,
                        "Accept" to "*/*",
                        "Content-Type" to "application/x-www-form-urlencoded",
                        "Origin" to wrapperOrigin,
                        "Referer" to url
                    ),
                    data = mapOf(
                        "host" to "cast",
                        "id" to wrapperId
                    )
                )

                val embedUrl = tryParseJson<VideonodeApiResponse>(apiResponse.text)
                    ?.embedUrl
                    ?.takeIf { it.isNotBlank() }

                val resolved = embedUrl?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver=CAST current apiStatus=${apiResponse.code} " +
                        "embedHost=${resolved?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()} " +
                        "embedPath=${resolved?.let { runCatching { URI(it).path }.getOrNull() }.orEmpty()}"
                )
                resolved
            } else if (isCurrentHydrax) {
                val wrapperId = pathParts[2].takeIf { it.isNotBlank() }
                    ?: return null
                val wrapperOrigin = originOf(url) ?: "https://videonode.de"

                Log.d(
                    DEBUG_TAG,
                    "resolver=Hydrax current wrapperHost=${wrapperUri.host} idLength=${wrapperId.length}"
                )

                val apiResponse = app.post(
                    url = "$wrapperOrigin/api.php",
                    headers = mapOf(
                        "User-Agent" to PLAYBACK_UA,
                        "Accept" to "*/*",
                        "Content-Type" to "application/x-www-form-urlencoded",
                        "Origin" to wrapperOrigin,
                        "Referer" to url
                    ),
                    data = mapOf(
                        "host" to "hydrax",
                        "id" to wrapperId
                    )
                )

                val embedUrl = tryParseJson<VideonodeApiResponse>(apiResponse.text)
                    ?.embedUrl
                    ?.takeIf { it.isNotBlank() }

                val resolved = embedUrl?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver=Hydrax current apiStatus=${apiResponse.code} " +
                        "embedHost=${resolved?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()} " +
                        "embedPath=${resolved?.let { runCatching { URI(it).path }.getOrNull() }.orEmpty()}"
                )
                resolved
            } else {
                // Frozen legacy behavior for other videonode wrappers.
                Log.d(DEBUG_TAG, "resolver request wrapper=$url referer=$pageReferer")
                val response = app.get(
                    url,
                    headers = mapOf(
                        "User-Agent" to PLAYBACK_UA,
                        "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
                        "Referer" to pageReferer
                    ) + originOf(pageReferer)?.let { mapOf("Origin" to it) }.orEmpty()
                )
                val rawIframe = response.document.selectFirst("iframe[src]")?.attr("src")
                val resolved = rawIframe?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver status=${response.code} wrapper=$url " +
                        "rawIframe=${rawIframe.orEmpty()} resolvedIframe=${resolved.orEmpty()}"
                )
                resolved
            }
        } catch (e: Exception) {
            Log.e(DEBUG_TAG, "resolver failed wrapper=$url stage=videonode", e)
            null
        }
    }

    private fun formatTitleWithYear(title: String, year: Int?): String {
        val baseTitle = title.trim()
        if (baseTitle.isEmpty()) return baseTitle
        if (year == null || year !in 1900..2100) return baseTitle
        val yearStr = year.toString()
        if (Regex("\\b$yearStr\\b").containsMatchIn(baseTitle)) return baseTitle
        return "$baseTitle ($yearStr)"
    }

    private fun extractYearFromText(vararg texts: String?): Int? {
        for (raw in texts) {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) continue
            text.toIntOrNull()?.takeIf { it in 1900..2100 }?.let { return it }
            Regex("\\(((?:19|20)\\d{2})\\)").find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?.takeIf { it in 1900..2100 }?.let { return it }
            Regex("-((?:19|20)\\d{2})(?:-\\d{1,2})?(?:$|/|\\?)").findAll(text).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
                ?.takeIf { it in 1900..2100 }?.let { return it }
            Regex("\\b((?:19|20)\\d{2})\\b").find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?.takeIf { it in 1900..2100 }?.let { return it }
        }
        return null
    }

    private fun extractYearFromUrl(url: String?): Int? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val path = try { URI(raw).path.orEmpty() } catch (_: Exception) { raw.substringBefore("?").substringBefore("#") }
        val slug = path.trimEnd('/').substringAfterLast('/')
        return Regex("-((?:19|20)\\d{2})(?:-\\d{1,2})?$").find(slug)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 1900..2100 }
    }

    private fun getCleanTitle(title: String): String {
        var clean = title.replace(Regex("(?i)(nonton serial|nonton film|nonton|sub indo|di lk21|lk21|layarkaca21)"), "")
        clean = clean.replace(Regex("(?i)\\bseason\\s*\\d+.*"), "")
        clean = clean.replace(Regex("\\(\\d{4}\\)"), "")
        return clean.trim()
    }

    private fun fixPosterUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        var cleanUrl = url
        if (cleanUrl.startsWith("//")) cleanUrl = "https:$cleanUrl"
        cleanUrl = cleanUrl.substringBefore("?")
        // Menghapus ukuran thumbnail agar mendapatkan poster HD murni dari LK21
        return cleanUrl.replace(Regex("-\\d{2,4}x\\d{2,4}"), "")
    }

    private fun parseDurationMinutes(rawDuration: String?): Int? {
        val text = rawDuration?.trim().orEmpty()
        if (text.isEmpty()) return null
        // Abaikan label season pada kartu series (mis. "S.1", "S.2")
        if (Regex("(?i)^S(?:eason)?\\.?\\s*\\d+$").matches(text)) return null

        // 1. Format HH:MM atau HH:MM:SS (pada LK21 mis. "01:49" = 1 jam 49 menit = 109 menit)
        Regex("\\b(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\b").find(text)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: 0
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val total = h * 60 + min
            if (total in 10..600) return total
        }

        // 2. Format teks eksplisit seperti "109 min", "109 menit", atau "1j 49m"
        Regex("(?i)\\b(\\d)\\s*(?:j|jam|h|hr|hrs)\\s*(\\d{1,2})\\s*(?:m|min|menit)\\b").find(text)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: 0
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val total = h * 60 + min
            if (total in 10..600) return total
        }
        Regex("(?i)\\b(\\d{1,3})\\s*(?:min|menit)\\b").find(text)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 10..600 }?.let { return it }

        // 3. Format ISO 8601 (PT1H49M atau quirk LK21 PT1M49S = 1 jam 49 menit)
        Regex("(?i)^PT(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?$").matchEntire(text)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: 0
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val sec = m.groupValues[3].toIntOrNull() ?: 0
            val totalMin = when {
                h > 0 -> h * 60 + min
                min in 1..5 && sec in 0..59 -> min * 60 + sec
                else -> min + if (sec >= 30) 1 else 0
            }
            if (totalMin in 10..600) return totalMin
        }
        return null
    }

    private fun formatDurationLabel(minutes: Int?): String? {
        if (minutes == null || minutes <= 0) return null
        val h = minutes / 60
        val m = minutes % 60
        return when {
            h > 0 && m > 0 -> "${h}j ${m}m"
            h > 0 -> "${h}j"
            else -> "${m}m"
        }
    }

    private fun formatMovieTitleWithMeta(title: String, year: Int?, durationMinutes: Int?): String {
        val withYear = formatTitleWithYear(title, year)
        val durLabel = formatDurationLabel(durationMinutes) ?: return withYear
        return "$withYear • $durLabel"
    }

    private fun parsePosterDurationMinutes(element: Element): Int? {
        val durEl = element.selectFirst("span.duration") ?: return null
        val text = durEl.text().trim()
        val iso = durEl.attr("content").trim()
        return parseDurationMinutes(text) ?: parseDurationMinutes(iso)
    }

    private fun extractDetailDurationMinutes(document: org.jsoup.nodes.Document, detailScope: Element?): Int? {
        // 1. Cek di container detail utama
        val scopedCandidates = listOfNotNull(
            detailScope?.selectFirst("span.duration, div.duration, [itemprop='duration']")?.let {
                it.text().trim().ifEmpty { it.attr("content").trim() }
            },
            detailScope?.selectFirst("span.duration, [itemprop='duration']")?.attr("content"),
            detailScope?.selectFirst("div.info-tag")?.text(),
            detailScope?.selectFirst("div.detail")?.text()
        )
        for (candidate in scopedCandidates) {
            parseDurationMinutes(candidate)?.let { return it }
        }

        // 2. Cek JSON-LD duration
        for (script in document.select("script[type='application/ld+json']")) {
            val json = script.html()
            if (json.contains("duration", ignoreCase = true) && json.contains("Movie", ignoreCase = true)) {
                val m = Regex("\"duration\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1)
                parseDurationMinutes(m)?.let { return it }
            }
        }

        // 3. Fallback aman tanpa blok rekomendasi/widget/article
        val cleaned = document.clone()
        cleaned.select("div.related-video, div.mob-related-series, [class*=related], [class*=widget], aside, footer, article").remove()
        val fallbackCandidates = listOfNotNull(
            cleaned.selectFirst("span.duration, [itemprop='duration']")?.let {
                it.text().trim().ifEmpty { it.attr("content").trim() }
            },
            cleaned.selectFirst("span.duration, [itemprop='duration']")?.attr("content"),
            cleaned.selectFirst("div.info-tag")?.text()
        )
        for (candidate in fallbackCandidates) {
            parseDurationMinutes(candidate)?.let { return it }
        }
        return null
    }

    private fun parseRatingValue(raw: String?): Double? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val match = Regex("\\b(10(?:\\.0+)?|[0-9](?:\\.\\d+)?)\\b").find(text) ?: return null
        return match.groupValues[1].toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
    }

    private fun parsePosterRating(element: Element): Double? {
        val ratingEl = element.selectFirst("span.rating") ?: return null
        val raw = ratingEl.selectFirst("[itemprop='ratingValue']")?.let {
            it.attr("content").trim().ifEmpty { it.text().trim() }
        }?.takeIf { it.isNotEmpty() }
            ?: ratingEl.text().trim()
        return parseRatingValue(raw)
    }

    private fun extractDetailRating(document: org.jsoup.nodes.Document, detailScope: Element?): Double? {
        // 1. Cek langsung di dalam container detail utama (bukan kartu rekomendasi)
        val scopedCandidates = listOfNotNull(
            detailScope?.selectFirst("[itemprop='ratingValue']")?.let {
                it.attr("content").trim().ifEmpty { it.text().trim() }
            },
            detailScope?.selectFirst("span.rating-value, div.rating-value")?.text(),
            detailScope?.selectFirst("span.rating")?.let { el ->
                el.selectFirst("[itemprop='ratingValue']")?.let {
                    it.attr("content").trim().ifEmpty { it.text().trim() }
                }?.takeIf { it.isNotEmpty() } ?: el.text()
            },
            detailScope?.selectFirst("div.info-tag")?.let { tag ->
                Regex("(?i)(?:imdb|rating|score)?\\s*(10(?:\\.0+)?|[1-9]\\.\\d)\\s*(?:/\\s*10)?")
                    .find(tag.text())?.groupValues?.get(1)
            }
        )
        for (candidate in scopedCandidates) {
            parseRatingValue(candidate)?.let { return it }
        }

        // 2. Cek JSON-LD aggregateRating untuk Movie/TVSeries halaman utama
        for (script in document.select("script[type='application/ld+json']")) {
            val json = script.html()
            if (json.contains("ratingValue", ignoreCase = true) &&
                (json.contains("aggregateRating", ignoreCase = true) ||
                    json.contains("Movie", ignoreCase = true) ||
                    json.contains("TVSeries", ignoreCase = true))
            ) {
                val m = Regex("\"ratingValue\"\\s*:\\s*\"?([0-9]+(?:\\.[0-9]+)?)\"?")
                    .find(json)?.groupValues?.get(1)
                parseRatingValue(m)?.let { return it }
            }
        }

        // 3. Fallback aman: hapus seluruh blok rekomendasi/widget/article agar rating film lain tidak terbawa
        val cleaned = document.clone()
        cleaned.select("div.related-video, div.mob-related-series, [class*=related], [class*=widget], aside, footer, article").remove()
        val fallbackCandidates = listOfNotNull(
            cleaned.selectFirst("[itemprop='ratingValue']")?.let {
                it.attr("content").trim().ifEmpty { it.text().trim() }
            },
            cleaned.selectFirst("span.rating-value, div.rating-value")?.text(),
            cleaned.selectFirst("span.rating")?.let { el ->
                el.selectFirst("[itemprop='ratingValue']")?.let {
                    it.attr("content").trim().ifEmpty { it.text().trim() }
                }?.takeIf { it.isNotEmpty() } ?: el.text()
            },
            cleaned.selectFirst("div.info-tag")?.let { tag ->
                Regex("(?i)(?:imdb|rating|score)?\\s*(10(?:\\.0+)?|[1-9]\\.\\d)\\s*(?:/\\s*10)?")
                    .find(tag.text())?.groupValues?.get(1)
            }
        )
        for (candidate in fallbackCandidates) {
            parseRatingValue(candidate)?.let { return it }
        }
        return null
    }

    private fun parseSeasonNumber(element: Element): Int? {
        val durText = element.selectFirst("span.duration")?.text()?.trim().orEmpty()
        return Regex("(?i)\\bS(?:eason)?\\.?\\s*(\\d+)\\b").find(durText)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun parseEpisodeNumber(element: Element): Int? {
        val epText = element.selectFirst("span.episode")?.text()?.trim().orEmpty()
        return Regex("(?i)\\bEp(?:s|isode)?\\.?\\s*(\\d+)\\b").find(epText)?.groupValues?.get(1)?.toIntOrNull()
    }

    data class TmdbSearchResponse(val results: List<TmdbResult>?)
    data class TmdbResult(
        val backdrop_path: String?,
        val poster_path: String?,
        val release_date: String?,
        val first_air_date: String?
    )

    data class LkSearchResponse(
        @JsonProperty("totalPages") val totalPages: Int?,
        @JsonProperty("data") val data: List<LkSearchData>?
    )

    data class LkSearchData(
        @JsonProperty("title") val title: String?,
        @JsonProperty("slug") val slug: String?,
        @JsonProperty("type") val type: String?,
        @JsonProperty("poster") val poster: String?,
        @JsonProperty("quality") val quality: String?,
        @JsonProperty("year") val year: Int?
    )

    private data class VideonodeApiResponse(
        @JsonProperty("embedUrl") val embedUrl: String? = null
    )

    // =========================================================================
    // PARSING ITEM FILM INSTAN (BEBAS TMDB LIMIT)
    // =========================================================================
    private fun toSearchResult(element: Element): SearchResponse? {
        val rawTitle = element.select("h3.poster-title, h2.entry-title, h1.page-title, div.title").text().trim()
        if (rawTitle.isEmpty()) return null
        val href = fixUrl(element.select("a").first()?.attr("href") ?: return null)

        val imgElement = element.select("img").first()
        val rawPoster = imgElement?.attr("data-src")?.takeIf { it.isNotBlank() }
            ?: imgElement?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
            ?: imgElement?.attr("src")

        val posterUrl = fixPosterUrl(rawPoster)
        val cleanTitle = getCleanTitle(rawTitle)
        val year = extractYearFromText(
            element.select("div.year, span.year").text(),
            imgElement?.attr("alt"),
            imgElement?.attr("title"),
            rawTitle,
            href
        )
        val displayTitle = formatTitleWithYear(cleanTitle, year)

        val quality  = getQualityFromString(element.select("span.label").text())
        val rating   = parsePosterRating(element)
        if (rating != null) {
            ratingCacheKey(href)?.let { posterRatingCache[it] = rating }
        }
        val durationEl = element.selectFirst("span.duration")
        val isSeries = element.select("span.episode").isNotEmpty()
            || durationEl?.text()?.contains("S.") == true

        return if (isSeries) {
            val seasonNo = parseSeasonNumber(element)
            val episodeNo = parseEpisodeNumber(element)
            newTvSeriesSearchResponse(displayTitle, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.quality = quality
                this.year = year
                this.score = Score.from10(rating)
            }
        } else {
            newMovieSearchResponse(displayTitle, href, TvType.Movie) {
                this.posterUrl = posterUrl
                this.quality = quality
                this.year = year
                this.score = Score.from10(rating)
            }
        }
    }

    /**
     * Fallback khusus rekomendasi pada detail movie.
     *
     * Layout related-card movie LK21 tidak selalu memakai struktur
     * `li.slider > article` yang dipakai selector lama. Parser utama
     * `toSearchResult()` tetap diprioritaskan; fallback ini hanya dipakai
     * untuk card terkait movie yang mempunyai struktur lebih ringan.
     */
    private fun toMovieRecommendation(element: Element): SearchResponse? {
        val card = element.selectFirst("article") ?: element

        // Pertahankan parser normal bila struktur card masih kompatibel.
        toSearchResult(card)?.let { return it }

        val link = card.selectFirst("a[href]")
            ?: element.selectFirst("a[href]")
            ?: return null

        val rawHref = link.attr("href").trim()
        if (
            rawHref.isBlank() ||
            rawHref.startsWith("#") ||
            rawHref.startsWith("javascript:", ignoreCase = true)
        ) return null

        val imgElement = card.selectFirst("img") ?: element.selectFirst("img")

        val rawTitle = card.selectFirst(
            "h3.poster-title, h3, h2.entry-title, h2, div.title, span.title"
        )?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: link.attr("title").trim().takeIf { it.isNotBlank() }
            ?: imgElement?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        val rawPoster = imgElement?.attr("data-src")?.takeIf { it.isNotBlank() }
            ?: imgElement?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
            ?: imgElement?.attr("src")?.takeIf { it.isNotBlank() }

        val href = fixUrl(rawHref)
        val cleanTitle = getCleanTitle(rawTitle)
        val posterUrl = fixPosterUrl(rawPoster)

        val year = extractYearFromText(
            card.select("div.year, span.year").text(),
            imgElement?.attr("alt"),
            imgElement?.attr("title"),
            rawTitle,
            href,
            card.text()
        )

        val quality = getQualityFromString(
            card.select("span.label, span.quality, div.quality").text()
        )
        val rating = parsePosterRating(card)
        if (rating != null) {
            ratingCacheKey(href)?.let { posterRatingCache[it] = rating }
        }

        val isSeries = card.select("span.episode").isNotEmpty()
            || card.select("span.duration").text().contains("S.")

        val displayTitle = formatTitleWithYear(cleanTitle, year)

        return if (isSeries) {
            newTvSeriesSearchResponse(displayTitle, href, TvType.TvSeries) {
                this.posterUrl = posterUrl
                this.quality = quality
                this.year = year
                this.score = Score.from10(rating)
            }
        } else {
            newMovieSearchResponse(displayTitle, href, TvType.Movie) {
                this.posterUrl = posterUrl
                this.quality = quality
                this.year = year
                this.score = Score.from10(rating)
            }
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val searchUrl = "https://gudangvape.com/search.php?s=$query&page=$page"
        val headers = mapOf(
            "Origin"     to mainUrl,
            "Referer"    to "$mainUrl/",
            "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36"
        )

        return try {
            val response = app.get(searchUrl, headers = headers).parsedSafe<LkSearchResponse>() ?: return null

            val results = response.data?.mapNotNull { item ->
                val rawTitle = item.title ?: return@mapNotNull null
                val slug = item.slug ?: return@mapNotNull null

                val cleanTitle = getCleanTitle(rawTitle)
                val href = fixUrl(slug)

                val rawPoster = item.poster?.let { "https://poster.assetsy.de/wp-content/uploads/$it" }
                val posterUrl = fixPosterUrl(rawPoster)

                val quality = getQualityFromString(item.quality)
                val itemYear = item.year ?: extractYearFromUrl(href) ?: extractYearFromText(rawTitle)
                val displayTitle = formatTitleWithYear(cleanTitle, itemYear)
                val type = if (item.type?.contains("series", ignoreCase = true) == true) TvType.TvSeries else TvType.Movie

                if (type == TvType.TvSeries) {
                    newTvSeriesSearchResponse(displayTitle, href, TvType.TvSeries) {
                        this.posterUrl = posterUrl; this.quality = quality; this.year = itemYear
                    }
                } else {
                    newMovieSearchResponse(displayTitle, href, TvType.Movie) {
                        this.posterUrl = posterUrl; this.quality = quality; this.year = itemYear
                    }
                }
            } ?: emptyList()

            val totalPages = response.totalPages ?: 1
            newSearchResponseList(results, page < totalPages)
        } catch (e: Exception) {
            null
        }
    }

    // FIX #1: return type harus nullable LoadResponse?
    override suspend fun load(url: String): LoadResponse? {
        var cleanUrl = fixUrl(url)
        var response = app.get(cleanUrl)
        var document = response.document

        if (document.title().contains("Loading", ignoreCase = true) || document.select("#loading").isNotEmpty()) {
            val path = try { URI(cleanUrl).path } catch (e: Exception) { "" }
            // FIX #8: fallback series tetap pakai mainUrl agar ikut override setting
            cleanUrl = if (path.contains("season") || path.contains("episode")) {
                "https://series.lk21.de$path"
            } else {
                "$mainUrl$path"
            }
            response = app.get(cleanUrl)
            document = response.document
        }

        val redirectButton = document.select("a:contains(Buka Sekarang), a.btn:contains(Nontondrama)").first()
        if (redirectButton != null) {
            val newUrl = redirectButton.attr("href")
            if (newUrl.isNotEmpty()) {
                cleanUrl = fixUrl(newUrl)
                if (cleanUrl.contains("series") || cleanUrl.contains("nontondrama")) {
                    val path = try { URI(cleanUrl).path } catch (e: Exception) { "" }
                    cleanUrl = "https://series.lk21.de$path"
                }
                response = app.get(cleanUrl)
                document = response.document
            }
        }

        val rawTitle     = document.select("h1.entry-title, h1.page-title, div.movie-info h1").text().trim()
        val title        = getCleanTitle(rawTitle)
        val plot         = document.select("div.synopsis, div.entry-content p").text().trim()
        val rawPoster    = document.select("meta[property='og:image']").attr("content")
            .ifEmpty { document.select("div.poster img").attr("src") }
        val fallbackPoster = fixPosterUrl(rawPoster)
        val ogTitle      = document.select("meta[property='og:title']").attr("content")
        val detailScope  = document.selectFirst("div.movie-info, div.detail, div.info-wrapper, main section:not([class*=related]):not([class*=widget])")
        val cachedPosterRating = ratingCacheKey(url)?.let { posterRatingCache[it] }
            ?: ratingCacheKey(cleanUrl)?.let { posterRatingCache[it] }
        val ratingValue  = cachedPosterRating ?: extractDetailRating(document, detailScope)
        val scopedYear   = detailScope?.selectFirst("span.year, div.year")?.text()
        val scopedInfo   = detailScope?.selectFirst("div.info-tag")?.text()
        val scopedPoster = detailScope?.selectFirst("div.poster img")?.attr("alt")
        val year         = extractYearFromUrl(cleanUrl)
            ?: extractYearFromUrl(url)
            ?: extractYearFromText(
                scopedYear,
                rawTitle,
                ogTitle,
                scopedInfo,
                scopedPoster
            )
        val displayTitle = formatTitleWithYear(title, year)
        val tags         = document.select("div.tag-list a, div.genre a").map { it.text() }
        val actors       = document.select("div.detail p:contains(Bintang Film) a, div.cast a")
            .map { ActorData(Actor(it.text(), "")) }
        val recommendations = document.select(
            "div.related-video li.slider article, div.mob-related-series li.slider article"
        ).mapNotNull { toSearchResult(it) }

        val episodes   = ArrayList<Episode>()
        val jsonScript = document.select("script#season-data").html()

        if (jsonScript.isNotBlank()) {
            val slugs   = Regex("\"slug\"\\s*:\\s*\"([^\"]+)\"").findAll(jsonScript).map { it.groupValues[1] }.toList()
            val titles  = Regex("\"title\"\\s*:\\s*\"([^\"]+)\"").findAll(jsonScript).map { it.groupValues[1] }.toList()
            val epNos   = Regex("\"episode_no\"\\s*:\\s*(\\d+)").findAll(jsonScript).map { it.groupValues[1].toIntOrNull() }.toList()
            val sNos    = Regex("\"s\"\\s*:\\s*(\\d+)").findAll(jsonScript).map { it.groupValues[1].toIntOrNull() }.toList()
            val posters = Regex("\"poster\"\\s*:\\s*\"([^\"]+)\"").findAll(jsonScript).map { it.groupValues[1] }.toList()
            val plots   = Regex("\"description\"\\s*:\\s*\"([^\"]+)\"").findAll(jsonScript).map { it.groupValues[1] }.toList()
            val dates   = Regex("\"release_date\"\\s*:\\s*\"([^\"]+)\"").findAll(jsonScript).map { it.groupValues[1] }.toList()

            for (i in slugs.indices) {
                episodes.add(newEpisode(fixUrl(slugs[i])) {
                    this.name        = titles.getOrNull(i) ?: "Episode ${i + 1}"
                    this.season      = sNos.getOrNull(i)
                    this.episode     = epNos.getOrNull(i)
                    this.posterUrl   = posters.getOrNull(i)?.takeIf { it.isNotBlank() } ?: fallbackPoster
                    this.description = plots.getOrNull(i)
                    addDate(dates.getOrNull(i), format = "yyyy-MM-dd")
                })
            }
        }

        if (episodes.isEmpty()) {
            document.select("ul.episodes li a, div.mob-list-eps a, .movie-action a[href*='episode']").forEach {
                val href = it.attr("href")
                if (href.isNotBlank() && href.contains("episode", ignoreCase = true)) {
                    episodes.add(newEpisode(fixUrl(href)) {
                        this.name    = it.text().trim().ifEmpty { "Play Episode" }
                        this.episode = Regex("(?i)Episode\\s+(\\d+)").find(it.text())?.groupValues?.get(1)?.toIntOrNull()
                        this.posterUrl = fallbackPoster
                    })
                }
            }
        }

        // Series tetap memakai recommendations lama byte-for-byte secara perilaku.
        // Fallback berikut hanya aktif untuk movie (episodes kosong) dan hanya bila
        // selector related lama tidak menghasilkan apa pun.
        val movieRecommendations = if (episodes.isEmpty() && recommendations.isEmpty()) {
            document.select(
                "div.related-video li.slider, " +
                    "div.related-video article, " +
                    "div[class*=related] li:has(img):has(a[href]), " +
                    "div[class*=related] article, " +
                    "section[class*=related] li:has(img):has(a[href]), " +
                    "section[class*=related] article"
            )
                .mapNotNull { toMovieRecommendation(it) }
                .distinctBy { it.url }
        } else {
            recommendations
        }

        // TMDB dipanggil di Load untuk Banner Background (Aman, hanya 1 request)
        var tmdbPoster: String? = null
        var tmdbBackdrop: String? = null
        try {
            val encodedTitle  = URLEncoder.encode(title, "UTF-8")
            val tmdbSearchUrl = "https://api.themoviedb.org/3/search/multi?api_key=1865f43a0549ca50d341dd9ab8b29f49&query=$encodedTitle"
            val tmdbRes       = app.get(tmdbSearchUrl).parsedSafe<TmdbSearchResponse>()
            val match         = tmdbRes?.results?.firstOrNull {
                val resYear = (it.release_date ?: it.first_air_date)?.take(4)?.toIntOrNull()
                year == null || resYear == null || resYear == year
            } ?: tmdbRes?.results?.firstOrNull()
            if (match != null) {
                tmdbPoster   = match.poster_path?.let   { "https://image.tmdb.org/t/p/original$it" }
                tmdbBackdrop = match.backdrop_path?.let { "https://image.tmdb.org/t/p/original$it" }
            }
        } catch (e: Exception) {}

        var trailerUrl = document.select("iframe[src*='youtube.com']").attr("src")
        if (trailerUrl.isNullOrEmpty()) trailerUrl = document.select("a.btn-trailer, a:contains(Trailer)").attr("href")
        if (trailerUrl.isNullOrEmpty()) trailerUrl = Regex("youtube\\.com/embed/([a-zA-Z0-9_-]+)").find(document.html())?.groupValues?.get(1) ?: ""
        val ytIdRegex       = Regex("(?:youtube\\.com/(?:watch\\?v=|embed/)|youtu\\.be/)([a-zA-Z0-9_-]{11})")
        val ytId            = ytIdRegex.find(trailerUrl)?.groupValues?.get(1) ?: trailerUrl.takeIf { it.length == 11 }
        val finalTrailerUrl = if (!ytId.isNullOrEmpty()) "https://www.youtube.com/watch?v=$ytId" else null

        return if (episodes.isNotEmpty()) {
            newTvSeriesLoadResponse(displayTitle, cleanUrl, TvType.TvSeries, episodes) {
                this.posterUrl           = tmdbPoster ?: fallbackPoster
                this.backgroundPosterUrl = tmdbBackdrop ?: tmdbPoster ?: fallbackPoster
                this.plot = plot; this.year = year
                this.score = Score.from10(ratingValue)
                this.tags = tags; this.actors = actors; this.recommendations = recommendations
                if (!finalTrailerUrl.isNullOrEmpty())
                    this.trailers.add(TrailerData(extractorUrl = finalTrailerUrl, referer = null, raw = false))
            }
        } else {
            val movieDurationMinutes = extractDetailDurationMinutes(document, detailScope)
            newMovieLoadResponse(displayTitle, cleanUrl, TvType.Movie, cleanUrl) {
                this.posterUrl           = tmdbPoster ?: fallbackPoster
                this.backgroundPosterUrl = tmdbBackdrop ?: tmdbPoster ?: fallbackPoster
                this.plot = plot; this.year = year
                this.score = Score.from10(ratingValue)
                this.duration = movieDurationMinutes
                this.tags = tags; this.actors = actors; this.recommendations = movieRecommendations
                if (!finalTrailerUrl.isNullOrEmpty())
                    this.trailers.add(TrailerData(extractorUrl = finalTrailerUrl, referer = null, raw = false))
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var currentUrl = data
        var response   = app.get(currentUrl)
        var document   = response.document

        if (document.title().contains("Loading", ignoreCase = true) || document.select("#loading").isNotEmpty()) {
            val path   = try { URI(currentUrl).path } catch (e: Exception) { "" }
            currentUrl = "https://tv4.nontondrama.my$path"
            response   = app.get(currentUrl)
            document   = response.document
        }

        val redirectButton = document.select("a:contains(Buka Sekarang), a.btn:contains(Nontondrama)").first()
        if (redirectButton != null && redirectButton.attr("href").isNotEmpty()) {
            currentUrl = fixUrl(redirectButton.attr("href"))
            if (currentUrl.contains("series") || currentUrl.contains("nontondrama")) {
                val path   = try { URI(currentUrl).path } catch (e: Exception) { "" }
                currentUrl = "https://tv4.nontondrama.my$path"
            }
            document = app.get(currentUrl).document
        }

        val playerLinks = extractPlayerPayloads(document)

        Log.d(
            DEBUG_TAG,
            "loadLinks page=$currentUrl players=${playerLinks.size} " +
                "playerContainers=${document.select("[id*=player], [class*=player], [id*=source], [class*=source], [id*=server], [class*=server]").size}"
        )
        playerLinks.forEachIndexed { index, raw ->
            Log.d(DEBUG_TAG, "rawPlayer[$index]=$raw")
        }

        val host       = try { URI(currentUrl).host } catch (e: Exception) { "tv4.nontondrama.my" }
        val baseDomain = host?.split(".")?.takeLast(2)?.joinToString(".")

        val possibleKeys = listOfNotNull(
            host, baseDomain,
            "tv1.lk21official.cc", "tv2.lk21official.cc", "tv3.lk21official.cc",
            "tv4.lk21official.cc", "tv5.lk21official.cc", "tv6.lk21official.cc",
            "tv7.lk21official.cc", "tv8.lk21official.cc", "tv9.lk21official.cc",
            "tv10.lk21official.cc", "tv11.lk21official.cc", "tv12.lk21official.cc",
            "tv13.lk21official.cc", "lk21official.cc",
            "tv1.nontondrama.my",  "tv2.nontondrama.my",  "tv3.nontondrama.my",
            "tv4.nontondrama.my",  "nontondrama.my",
            "series.lk21.de", "lk21.de", "lk21.party", "gudangvape.com"
        ).distinct()

        val rawSources = mutableListOf<String>()
        playerLinks.forEach { encryptedString ->
            var decoded = ""
            if (encryptedString.startsWith("http") || encryptedString.startsWith("//")) {
                decoded = encryptedString
            } else {
                for (key in possibleKeys) {
                    val attempt = decryptRC4(key, encryptedString)
                    if (attempt.startsWith("http") || attempt.startsWith("//")) {
                        decoded = attempt; break
                    }
                }
            }
            if (decoded.isNotBlank()) rawSources.add(decoded)
        }

        val allSources = rawSources.distinct().map { fixUrl(it) }

        if (allSources.isEmpty()) {
            Log.w(DEBUG_TAG, "loadLinks stop=no_decoded_sources page=$currentUrl")
            return false
        }

        var emittedMedia = false
        var routedPlayers = 0
        val tracedCallback: (ExtractorLink) -> Unit = { link ->
            emittedMedia = true
            Log.d(
                DEBUG_TAG,
                "callback media source=${link.source} name=${link.name} type=${link.type} " +
                    "url=${link.url} referer=${link.referer} headers=${link.headers.keys}"
            )
            callback(link)
        }

        allSources.forEach { rawPlayer ->
            val resolvedUrl = resolveVideonode(rawPlayer, currentUrl)
            if (resolvedUrl.isNullOrBlank()) {
                Log.w(DEBUG_TAG, "routing failed rawPlayer=$rawPlayer reason=resolver_empty")
                return@forEach
            }

            val extractorReferer = if (hostMatches(rawPlayer, "videonode.de")) rawPlayer else currentUrl
            Log.d(DEBUG_TAG, "resolvedIframe=$resolvedUrl rawPlayer=$rawPlayer")

            when {
                // Stage 1 CONFIRMED: videonode Turbo resolve ke emturbovid/turbovidhls.
                rawPlayer.contains("/iframe3/turbovip/", ignoreCase = true) ||
                    hostMatches(resolvedUrl, "emturbovid.com") ||
                    hostMatches(resolvedUrl, "turbovidhls.com") -> {
                    routedPlayers++
                    Log.d(DEBUG_TAG, "extractor=TurboVIP resolvedIframe=$resolvedUrl referer=$extractorReferer")
                    try {
                        Lk21TurboExtractor().getUrl(
                            resolvedUrl, extractorReferer, subtitleCallback, tracedCallback
                        )
                    } catch (e: Exception) {
                        Log.e(DEBUG_TAG, "extractor=TurboVIP failed resolvedIframe=$resolvedUrl", e)
                    }
                }

                // Pertahankan jalur legacy untuk halaman lama yang belum memakai videonode.
                resolvedUrl.contains("/iframe/turbovip/") -> {
                    routedPlayers++
                    val id = resolvedUrl.substringAfter("/iframe/turbovip/").substringBefore("/")
                    Log.d(DEBUG_TAG, "extractor=TurboVIP legacyId=$id")
                    try {
                        Lk21TurboExtractor().getUrl(
                            "https://turbovidhls.com/t/$id", currentUrl, subtitleCallback, tracedCallback
                        )
                    } catch (e: Exception) {
                        Log.e(DEBUG_TAG, "extractor=TurboVIP legacy failed id=$id", e)
                    }
                }

                // P1E CONFIRMED: current P2P tetap memakai host playcdn.de,
                // tetapi player URL sekarang opaque (/slug?...), bukan /video.php.
                rawPlayer.contains("/iframe3/p2p/", ignoreCase = true) ||
                    hostMatches(resolvedUrl, "playcdn.de") -> {
                    routedPlayers++
                    Log.d(
                        DEBUG_TAG,
                        "extractor=PlayCDN current resolvedPlayer=$resolvedUrl referer=$extractorReferer"
                    )
                    try {
                        PlayCdnP2PExtractor().getUrl(
                            resolvedUrl, extractorReferer, subtitleCallback, tracedCallback
                        )
                    } catch (e: Exception) {
                        Log.e(DEBUG_TAG, "extractor=PlayCDN failed resolvedPlayer=$resolvedUrl", e)
                    }
                }

                // Pertahankan HowNetwork hanya untuk format P2P lama.
                resolvedUrl.contains("/iframe/p2p/") -> {
                    routedPlayers++
                    val id = resolvedUrl.substringAfter("/iframe/p2p/").substringBefore("/")
                    try {
                        HowNetworkExtractor().getUrl(
                            "https://cloud.hownetwork.xyz/video.php?id=$id", currentUrl, subtitleCallback, tracedCallback
                        )
                    } catch (e: Exception) {
                        Log.e(DEBUG_TAG, "extractor=HowNetwork legacy failed id=$id", e)
                    }
                }
                // Current CAST: actual iframe URL is the source of truth. The
                // videonode wrapper ID is not the CAST player ID.
                (rawPlayer.contains("/iframe3/cast/", ignoreCase = true) ||
                    hostMatches(resolvedUrl, "gn1r5n.org") ||
                    hostMatches(resolvedUrl, "weneverbeenfree.com")) &&
                    !resolvedUrl.contains("/iframe/cast/") -> {
                    routedPlayers++
                    Log.d(
                        DEBUG_TAG,
                        "extractor=Cast resolvedIframe=$resolvedUrl referer=$extractorReferer"
                    )
                    try {
                        CastExtractor().getUrl(
                            resolvedUrl, extractorReferer, subtitleCallback, tracedCallback
                        )
                    } catch (e: Exception) {
                        Log.e(DEBUG_TAG, "extractor=Cast failed resolvedIframe=$resolvedUrl", e)
                    }
                }

                // Pertahankan jalur CAST lama untuk wrapper non-videonode lama.
                resolvedUrl.contains("/iframe/cast/") -> {
                    routedPlayers++
                    val id = resolvedUrl.substringAfter("/iframe/cast/").substringBefore("/")
                    try {
                        CastExtractor().getUrl(
                            "https://weneverbeenfree.com/e/$id", currentUrl, subtitleCallback, tracedCallback
                        )
                    } catch (e: Exception) {
                        Log.e(DEBUG_TAG, "extractor=Cast legacy failed id=$id", e)
                    }
                }

                // Current Hydrax: gunakan actual nested iframe dari videonode.
                // Wrapper ID bukan slug Abyss dan tidak boleh dipakai extractor.
                (rawPlayer.contains("/iframe3/hydrax/", ignoreCase = true) ||
                    hostMatches(resolvedUrl, "abyssplayer.com") ||
                    hostMatches(resolvedUrl, "abysscdn.com") ||
                    hostMatches(resolvedUrl, "abyss.to") ||
                    hostMatches(resolvedUrl, "short.icu")) &&
                    !resolvedUrl.contains("/iframe/hydrax/") -> {
                    routedPlayers++
                    val resolvedHost = runCatching { URI(resolvedUrl).host }.getOrNull().orEmpty()
                    Log.d(
                        DEBUG_TAG,
                        "routing=HydraxModern hydraxResolvedUrl=$resolvedUrl " +
                            "hydraxResolvedHost=$resolvedHost"
                    )
                    try {
                        AbyssExtractor().getUrl(
                            resolvedUrl, currentUrl, subtitleCallback, tracedCallback
                        )
                    } catch (e: Exception) {
                        Log.e(DEBUG_TAG, "extractor=Abyss modern failed resolvedIframe=$resolvedUrl", e)
                    }
                }

                // Pertahankan jalur Hydrax lama untuk wrapper non-videonode lama.
                resolvedUrl.contains("/iframe/hydrax/") -> {
                    routedPlayers++
                    val id = resolvedUrl.substringAfter("/iframe/hydrax/").substringBefore("/")
                    try {
                        AbyssExtractor().getUrl(
                            "https://abyssplayer.com/?v=$id", currentUrl, subtitleCallback, tracedCallback
                        )
                    } catch (e: Exception) {
                        Log.e(DEBUG_TAG, "extractor=Abyss legacy failed id=$id", e)
                    }
                }

                // Stage 2 belum selesai: jangan arahkan host baru ke extractor lama.
                else -> Log.w(
                    DEBUG_TAG,
                    "routing unmatched rawPlayer=$rawPlayer resolvedIframe=$resolvedUrl"
                )
            }
        }

        Log.d(
            DEBUG_TAG,
            "loadLinks done page=$currentUrl routed=$routedPlayers emittedMedia=$emittedMedia"
        )
        return emittedMedia
    }

    // FIX #9: getVideoInterceptor return nullable Interceptor? (sesuai signature MainAPI)
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        val mobileUA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36"

        return Interceptor { chain ->
            val originalRequest = chain.request()
            val url = originalRequest.url.toString()

            // Bypass Localhost — langsung lanjut tanpa modifikasi
            if (url.contains("127.0.0.1")) {
                return@Interceptor chain.proceed(originalRequest)
            }

            when {
                url.contains("turbovidhls.com") || url.contains("etvp.cc") || url.contains("hownetwork.xyz") -> {
                    val host = try { URI(url).host ?: "" } catch (e: Exception) { "" }
                    val newRequest = originalRequest.newBuilder()
                        .header("User-Agent", mobileUA)
                        .header("Origin",  "https://$host")
                        .header("Referer", "https://$host/")
                        .build()
                    chain.proceed(newRequest)
                }
                url.contains("googleusercontent.com") -> {
                    // Header matrix Stage 2: fixed Turbo Referer/Origin membuat
                    // segmen Google 429, sedangkan request tanpa keduanya 206.
                    val cleanRequest = originalRequest.newBuilder()
                        .removeHeader("Referer")
                        .removeHeader("Origin")
                        .build()
                    Log.d(
                        DEBUG_TAG,
                        "segment request host=googleusercontent refererOrigin=stripped url=$url"
                    )
                    val response = chain.proceed(cleanRequest)
                    Log.d(DEBUG_TAG, "segment response host=googleusercontent status=${response.code} url=$url")
                    if (response.code == 429) {
                        response.close()
                        Thread.sleep(1000L)
                        val retry = chain.proceed(cleanRequest)
                        Log.w(DEBUG_TAG, "segment retry host=googleusercontent status=${retry.code} url=$url")
                        retry
                    } else {
                        response
                    }
                }
                else -> chain.proceed(originalRequest)
            }
        }
    }
}