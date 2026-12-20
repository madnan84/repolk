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
            Regex("\\(((?:19\vert{}20)\\d{2})\\)").find(text)?.groupValues?.get(1)?.toIntOrNull()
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

        // 3. Format ISO 8601 (PT1H49M atau quirk LK21 PT1M49S = 1 jam