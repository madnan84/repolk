package com.LayarKacaProvider

import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import okhttp3.Interceptor
import org.jsoup.nodes.Element
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class LayarKacaProvider : MainAPI() {
    companion object {
        private const val DEBUG_TAG = "LAYARKACA_DEBUG"
        private const val PLAYBACK_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36"
        private val posterRatingCache = ConcurrentHashMap<String, Double>()
        private val posterUrlCache = ConcurrentHashMap<String, String>()
    }

    private fun cacheKey(url: String?): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val path = try { URI(raw).path.orEmpty() } catch (_: Exception) { raw.substringBefore("?").substringBefore("#") }
        return path.trimEnd('/').lowercase().takeIf { it.isNotEmpty() }
    }

    override var mainUrl = "https://tv14.lk21official.cc"
    override var name = "Layarkaca21"
    override val hasMainPage = true
    override var lang = "id"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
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
        "country/india/" to "India Terbaru"
    )

    override var sequentialMainPage = true
    override var sequentialMainPageDelay = 250L

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val rawData = request.data.trimStart('/')
        val path = rawData.substringBefore('?').trimEnd('/')
        val query = rawData.substringAfter('?', "")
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

            if (isCurrentP2p || isCurrentTurboVip || isCurrentCast || isCurrentHydrax) {
                val hostName = when {
                    isCurrentP2p -> "p2p"
                    isCurrentTurboVip -> "turbovip"
                    isCurrentCast -> "cast"
                    else -> "hydrax"
                }
                val wrapperId = pathParts[2].takeIf { it.isNotBlank() } ?: return null
                val wrapperOrigin = originOf(url) ?: "https://videonode.de"

                Log.d(
                    DEBUG_TAG,
                    "resolver=${hostName.uppercase()} current wrapperHost=${wrapperUri.host} idLength=${wrapperId.length}"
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
                        "host" to hostName,
                        "id" to wrapperId
                    )
                )

                val embedUrl = tryParseJson<VideonodeApiResponse>(apiResponse.text)
                    ?.embedUrl
                    ?.takeIf { it.isNotBlank() }

                val resolved = embedUrl?.let { resolveAgainst(url, it) }
                Log.d(
                    DEBUG_TAG,
                    "resolver=${hostName.uppercase()} current apiStatus=${apiResponse.code} " +
                        "embedHost=${resolved?.let { runCatching { URI(it).host }.getOrNull() }.orEmpty()} " +
                        "embedPath=${resolved?.let { runCatching { URI(it).path }.getOrNull() }.orEmpty()}"
                )
                resolved
            } else {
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
            Regex("\\(((?:19|20)\\d{2})\\)").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1900..2100 }?.let { return it }
            Regex("-((?:19|20)\\d{2})(?:-\\d{1,2})?(?:$|/|\\?)").findAll(text).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1900..2100 }?.let { return it }
            Regex("\\b((?:19|20)\\d{2})\\b").find(text)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1900..2100 }?.let { return it }
        }
        return null
    }

    private fun extractYearFromUrl(url: String?): Int? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val path = try { URI(raw).path.orEmpty() } catch (_: Exception) { raw.substringBefore("?").substringBefore("#") }
        val slug = path.trimEnd('/').substringAfterLast('/')
        return Regex("-((?:19|20)\\d{2})(?:-\\d{1,2})?$").find(slug)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1900..2100 }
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
        return cleanUrl.replace(Regex("-\\d{2,4}x\\d{2,4}"), "")
    }

    private fun parseRatingValue(raw: String?): Double? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val match = Regex("\\b(10(?:\\.0+)?|[0-9](?:\\.\\d+)?)\\b").find(text) ?: return null
        return match.groupValues[1].toDoubleOrNull()?.takeIf { it in 0.1..10.0 }
    }

    private fun parsePosterRating(element: Element): Double? {
        val ratingEl = element.selectFirst("span.rating") ?: return null
        val raw = ratingEl.selectFirst("[itemprop='ratingValue']")?.let { it.attr("content").trim().ifEmpty { it.text().trim() } }?.takeIf { it.isNotEmpty() } ?: ratingEl.text().trim()
        return parseRatingValue(raw)
    }

    private fun extractDetailRating(document: org.jsoup.nodes.Document, detailScope: Element?): Double? {
        val scopedCandidates = listOfNotNull(
            detailScope?.selectFirst("[itemprop='ratingValue']")?.let { it.attr("content").trim().ifEmpty { it.text().trim() } },
            detailScope?.selectFirst("span.rating-value, div.rating-value")?.text(),
            detailScope?.selectFirst("span.rating")?.text()
        )
        for (candidate in scopedCandidates) parseRatingValue(candidate)?.let { return it }
        return null
    }

    private fun parseDurationMinutes(raw: String?, strictOnly: Boolean = false): Int? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null

        // 1. Format jam + menit (contoh: 3h 22m, 3j 22m, 3 jam 22 menit, 3h22m)
        Regex("(?i)(\\d+)\\s*(?:h|hr|hrs|hour|hours|j|jam)\\s*(\\d+)\\s*(?:m|min|mins|minute|minutes|menit)\\b").find(text)?.let { m ->
            val hours = m.groupValues[1].toIntOrNull() ?: 0
            val mins = m.groupValues[2].toIntOrNull() ?: 0
            val total = hours * 60 + mins
            if (total in 15..600) return total
        }

        // 2. Format HH:MM:SS atau H:MM (contoh: 03:22, 3:22, 03:22:00)
        Regex("\\b(\\d{1,2}):(\\d{2})(?::\\d{2})?\\b").find(text)?.let { m ->
            val hours = m.groupValues[1].toIntOrNull() ?: 0
            val mins = m.groupValues[2].toIntOrNull() ?: 0
            val total = hours * 60 + mins
            if (total in 15..600) return total
        }

        // 3. Format ISO-8601 (contoh: PT3H22M, PT202M)
        Regex("(?i)^PT(?:(\\d+)H)?(?:(\\d+)M)?(?:\\d+S)?$").find(text)?.let { m ->
            val hours = m.groupValues[1].toIntOrNull() ?: 0
            val mins = m.groupValues[2].toIntOrNull() ?: 0
            val total = hours * 60 + mins
            if (total in 15..600) return total
        }

        // 4. Format menit eksplisit (contoh: 202 min, 202 menit)
        Regex("(?i)\\b(\\d{2,3})\\s*(?:min|mins|minute|minutes|menit)\\b").find(text)?.let { m ->
            val total = m.groupValues[1].toIntOrNull() ?: 0
            if (total in 15..600) return total
        }

        if (strictOnly) return null

        // 5. Format jam saja (contoh: 2h, 2 jam)
        Regex("(?i)\\b(\\d+)\\s*(?:h|hr|hrs|hour|hours|j|jam)\\b").find(text)?.let { m ->
            val total = (m.groupValues[1].toIntOrNull() ?: 0) * 60
            if (total in 15..600) return total
        }

        // 6. Format 'm' huruf kecil saja (menghindari '1M' views), minimal 15 menit
        Regex("\\b(\\d{2,3})\\s*m\\b").find(text)?.let { m ->
            val total = m.groupValues[1].toIntOrNull() ?: 0
            if (total in 15..600) return total
        }

        return null
    }

    private fun extractDetailDuration(document: org.jsoup.nodes.Document, detailScope: Element?): Int? {
        // Prioritas 1: JSON watch-history-data di halaman film LK21 (contoh: "runtime":"03:22")
        val watchHistoryJson = document.selectFirst("script#watch-history-data")?.data().orEmpty()
            .ifBlank { document.selectFirst("script#watch-history-data")?.html().orEmpty() }
        if (watchHistoryJson.isNotBlank()) {
            Regex("\"runtime\"\\s*:\\s*\"([^\"]+)\"").find(watchHistoryJson)
                ?.groupValues?.getOrNull(1)
                ?.let { parseDurationMinutes(it, strictOnly = true) }
                ?.let { return it }
        }

        // Prioritas 2: Tag info di halaman detail film LK21 (contoh: <div class="info-tag">...<span>3h 22m</span></div>)
        val infoTagSpans = document.select("div.movie-info div.info-tag span, div.info-tag span")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        for (candidate in infoTagSpans) {
            parseDurationMinutes(candidate, strictOnly = true)?.let { return it }
        }

        // Prioritas 3: Elemen durasi lain di area detail film (di luar related/widget)
        val candidates = mutableListOf<String>()
        val scope = detailScope ?: document.selectFirst("main, article, div#content") ?: document
        scope.select("span.duration, div.duration, span.runtime, div.runtime, div.detail p:contains(Durasi), div.movie-info p:contains(Durasi), tr:contains(Durasi) td").forEach { el ->
            if (el.parents().none { it.className().contains("related", true) || it.className().contains("widget", true) }) {
                el.text().trim().takeIf { it.isNotEmpty() }?.let { candidates.add(it) }
            }
        }

        for (candidate in candidates.distinct()) {
            parseDurationMinutes(candidate, strictOnly = true)?.let { return it }
        }
        for (candidate in (infoTagSpans + candidates).distinct()) {
            parseDurationMinutes(candidate, strictOnly = false)?.let { return it }
        }

        return null
    }

    data class LkSearchResponse(@JsonProperty("totalPages") val totalPages: Int?, @JsonProperty("data") val data: List<LkSearchData>?)
    data class LkSearchData(@JsonProperty("title") val title: String?, @JsonProperty("slug") val slug: String?, @JsonProperty("type") val type: String?, @JsonProperty("poster") val poster: String?, @JsonProperty("quality") val quality: String?, @JsonProperty("year") val year: Int?)
    private data class VideonodeApiResponse(@JsonProperty("embedUrl") val embedUrl: String? = null)

    private fun toSearchResult(element: Element): SearchResponse? {
        val rawTitle = element.select("h3.poster-title, h2.entry-title, h1.page-title, div.title").text().trim()
        if (rawTitle.isEmpty()) return null
        val rawHref = element.select("a").first()?.attr("href") ?: return null
        val href = fixUrl(rawHref)
        val imgElement = element.select("img").first()
        val rawPoster = imgElement?.attr("data-src")?.takeIf { it.isNotBlank() } ?: imgElement?.attr("data-lazy-src")?.takeIf { it.isNotBlank() } ?: imgElement?.attr("src")
        val posterUrl = fixPosterUrl(rawPoster)
        val cleanTitle = getCleanTitle(rawTitle)
        val year = extractYearFromText(element.select("div.year, span.year").text(), rawTitle, href)
        val displayTitle = formatTitleWithYear(cleanTitle, year)
        val quality = getQualityFromString(element.select("span.label").text())
        val rating = parsePosterRating(element)
        val key = cacheKey(href)
        if (rating != null && key != null) posterRatingCache[key] = rating
        if (posterUrl != null && key != null) posterUrlCache[key] = posterUrl
        val isSeries = rawHref.contains("/nontondrama", ignoreCase = true) ||
            element.select("span.episode").isNotEmpty() ||
            element.selectFirst("span.duration")?.text()?.contains("S.") == true

        return if (isSeries) {
            newTvSeriesSearchResponse(displayTitle, href, TvType.TvSeries) { this.posterUrl = posterUrl; this.quality = quality; this.year = year; this.score = Score.from10(rating) }
        } else {
            newMovieSearchResponse(displayTitle, href, TvType.Movie) { this.posterUrl = posterUrl; this.quality = quality; this.year = year; this.score = Score.from10(rating) }
        }
    }

    private fun toMovieRecommendation(element: Element): SearchResponse? {
        val card = element.selectFirst("article") ?: element
        toSearchResult(card)?.let { return it }
        val link = card.selectFirst("a[href]") ?: element.selectFirst("a[href]") ?: return null
        val rawHref = link.attr("href").trim()
        if (rawHref.isBlank() || rawHref.startsWith("#") || rawHref.startsWith("javascript:", true)) return null
        val href = fixUrl(rawHref)
        val rawTitle = card.selectFirst("h3.poster-title, h3, h2.entry-title, h2, div.title, span.title")?.text()?.trim()?.takeIf { it.isNotBlank() } ?: link.attr("title").trim().takeIf { it.isNotBlank() } ?: return null
        val cleanTitle = getCleanTitle(rawTitle)
        val year = extractYearFromText(rawTitle, href)
        return newMovieSearchResponse(formatTitleWithYear(cleanTitle, year), href, TvType.Movie) { this.year = year }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val searchUrl = "https://gudangvape.com/search.php?s=$query&page=$page"
        val headers = mapOf("Origin" to mainUrl, "Referer" to "$mainUrl/", "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36")
        return try {
            val response = app.get(searchUrl, headers = headers).parsedSafe<LkSearchResponse>() ?: return null
            val results = response.data?.mapNotNull { item ->
                val rawTitle = item.title ?: return@mapNotNull null
                val slug = item.slug ?: return@mapNotNull null
                val cleanTitle = getCleanTitle(rawTitle)
                val href = fixUrl(slug)
                val posterUrl = fixPosterUrl(item.poster?.let { "https://poster.assetsy.de/wp-content/uploads/$it" })
                if (posterUrl != null) cacheKey(href)?.let { posterUrlCache[it] = posterUrl }
                val itemYear = item.year ?: extractYearFromUrl(href) ?: extractYearFromText(rawTitle)
                val displayTitle = formatTitleWithYear(cleanTitle, itemYear)
                if (item.type?.contains("series", true) == true) {
                    newTvSeriesSearchResponse(displayTitle, href, TvType.TvSeries) { this.posterUrl = posterUrl; this.quality = getQualityFromString(item.quality); this.year = itemYear }
                } else {
                    newMovieSearchResponse(displayTitle, href, TvType.Movie) { this.posterUrl = posterUrl; this.quality = getQualityFromString(item.quality); this.year = itemYear }
                }
            } ?: emptyList()
            newSearchResponseList(results, page < (response.totalPages ?: 1))
        } catch (_: Exception) { null }
    }

    override suspend fun load(url: String): LoadResponse? {
        var cleanUrl = fixUrl(url)
        var response = app.get(cleanUrl)
        var document = response.document

        if (cleanUrl.contains("/nontondrama", ignoreCase = true)) {
            val query = try { URI(cleanUrl).query.orEmpty() } catch (_: Exception) { cleanUrl.substringAfter("?", "") }
            val pageSlug = query.split("&")
                .firstOrNull { it.startsWith("page=", ignoreCase = true) }
                ?.substringAfter("=")
                ?.trim()
                .orEmpty()
            if (pageSlug.isNotBlank() && !pageSlug.contains("/")) {
                val dramaCandidates = listOf(
                    "https://tv1.nontondrama.vip/$pageSlug",
                    "https://nontondrama.vip/$pageSlug",
                    "$mainUrl/nontondrama?page=$pageSlug"
                )
                for (candidate in dramaCandidates) {
                    val res = app.get(candidate)
                    val doc = res.document
                    if (res.isSuccessful && !doc.title().contains("Loading", true) &&
                        doc.selectFirst("h1.entry-title, h1.page-title, div.movie-info h1, script#season-data") != null
                    ) {
                        cleanUrl = candidate
                        response = res
                        document = doc
                        break
                    }
                }
            }
        }

        if (document.title().contains("Loading", true) || document.select("#loading").isNotEmpty()) {
            val path = try { URI(cleanUrl).path } catch (_: Exception) { "" }
            val fallbackUrl = if (cleanUrl.contains("nontondrama", true)) {
                "https://tv1.nontondrama.vip$path"
            } else {
                "$mainUrl$path"
            }
            response = app.get(fallbackUrl)
            document = response.document
            cleanUrl = fallbackUrl
        }

        val explicitRedirectBtn = document.select("a:contains(Buka Sekarang), a.btn:contains(Nontondrama)").first()
        if (explicitRedirectBtn != null) {
            val nextHref = explicitRedirectBtn.attr("href").trim()
            if (nextHref.isNotEmpty() && !nextHref.startsWith("#")) {
                cleanUrl = fixUrl(nextHref)
                response = app.get(cleanUrl)
                document = response.document
            }
        }

        val rawTitle = document.select("h1.entry-title, h1.page-title, div.movie-info h1, h1").text().trim()
            .ifEmpty { document.select("meta[property='og:title']").attr("content").trim() }
        val title = getCleanTitle(rawTitle).ifEmpty { rawTitle.ifEmpty { "Untitled" } }
        val plot = document.select("div.synopsis, div.entry-content p, [itemprop='description']").text().trim()
            .ifEmpty { document.select("meta[name='description']").attr("content").trim() }
        val fallbackPoster = fixPosterUrl(document.select("meta[property='og:image']").attr("content").ifEmpty { document.select("div.poster img").attr("src") })
        val finalPoster = cacheKey(url)?.let { posterUrlCache[it] }
            ?: cacheKey(cleanUrl)?.let { posterUrlCache[it] }
            ?: fallbackPoster
        val detailScope = document.selectFirst("div.movie-info, div.detail, div.info-wrapper, main section:not([class*=related]):not([class*=widget])")
        val ratingValue = cacheKey(url)?.let { posterRatingCache[it] } ?: extractDetailRating(document, detailScope)
        val year = extractYearFromUrl(cleanUrl) ?: extractYearFromUrl(url) ?: extractYearFromText(rawTitle)
        val displayTitle = formatTitleWithYear(title, year)
        val tags = document.select("div.tag-list a, div.genre a").map { it.text() }
        val actors = document.select("div.detail p:contains(Bintang Film) a, div.cast a").map { ActorData(Actor(it.text(), "")) }
        val recommendations = document.select("div.related-video li.slider article, div.mob-related-series li.slider article").mapNotNull { toSearchResult(it) }
        val episodes = ArrayList<Episode>()
        val jsonScript = document.select("script#season-data").html()
        if (jsonScript.isNotBlank()) {
            val slugs = Regex("\"slug\"\\s*:\\s*\"([^\"]+)\"").findAll(jsonScript).map { it.groupValues[1] }.toList()
            val titles = Regex("\"title\"\\s*:\\s*\"([^\"]+)\"").findAll(jsonScript).map { it.groupValues[1] }.toList()
            val epNos = Regex("\"episode_no\"\\s*:\\s*(\\d+)").findAll(jsonScript).map { it.groupValues[1].toIntOrNull() }.toList()
            val sNos = Regex("\"s\"\\s*:\\s*(\\d+)").findAll(jsonScript).map { it.groupValues[1].toIntOrNull() }.toList()
            for (i in slugs.indices) {
                episodes.add(newEpisode(fixUrl(slugs[i])) {
                    this.name = titles.getOrNull(i) ?: "Episode ${i + 1}"; this.season = sNos.getOrNull(i); this.episode = epNos.getOrNull(i); this.posterUrl = finalPoster
                })
            }
        }
        val isExplicitMoviePage =
            document.selectFirst("body[data-web_type='movie'], div.main-player[data-host='movie'], div.main-player[data-related_type='movie']") != null &&
                !cleanUrl.contains("nontondrama", ignoreCase = true)

        if (episodes.isEmpty() && !isExplicitMoviePage) {
            val epRegex = Regex("(?i)(?:ep(?:isode)?|eps)\\s*(\\d+)")
            document.select("ul.episodes li a, div.mob-list-eps a, .episode-list a, a[href*='episode'], a[href*='season']").forEach { epEl ->
                val isOutsideEpisodeArea = epEl.parents().any { parent ->
                    val cls = parent.className().lowercase()
                    val tag = parent.tagName().lowercase()
                    cls.contains("related") || cls.contains("widget") || cls.contains("video-list") ||
                        cls.contains("popular") || tag == "header" || tag == "nav" || tag == "footer"
                }
                if (isOutsideEpisodeArea) return@forEach
                val epHref = epEl.attr("href").trim()
                if (epHref.isNotBlank() && !epHref.startsWith("#")) {
                    val epText = epEl.text().trim().ifEmpty { "Episode ${episodes.size + 1}" }
                    val epNum = epRegex.find(epText)?.groupValues?.get(1)?.toIntOrNull()
                    episodes.add(newEpisode(fixUrl(epHref)) {
                        this.name = epText
                        this.episode = epNum
                        this.posterUrl = finalPoster
                    })
                }
            }
        }
        val movieRecommendations = if (episodes.isEmpty() && recommendations.isEmpty()) {
            document.select("div.related-video li.slider, div.related-video article, div[class*=related] article").mapNotNull { toMovieRecommendation(it) }.distinctBy { it.url }
        } else recommendations

        var trailerUrl = document.select("iframe[src*='youtube.com']").attr("src")
        if (trailerUrl.isBlank()) trailerUrl = Regex("youtube\\.com/embed/([a-zA-Z0-9_-]+)").find(document.html())?.groupValues?.get(1) ?: ""
        val ytId = Regex("(?:youtube\\.com/(?:watch\\?v=|embed/)|youtu\\.be/)([a-zA-Z0-9_-]{11})").find(trailerUrl)?.groupValues?.get(1) ?: trailerUrl.takeIf { it.length == 11 }
        val finalTrailerUrl = if (!ytId.isNullOrEmpty()) "https://www.youtube.com/watch?v=$ytId" else null

        return if (episodes.isNotEmpty()) {
            newTvSeriesLoadResponse(displayTitle, cleanUrl, TvType.TvSeries, episodes) {
                this.posterUrl = finalPoster
                this.backgroundPosterUrl = finalPoster
                this.plot = plot; this.year = year; this.score = Score.from10(ratingValue); this.tags = tags; this.actors = actors; this.recommendations = recommendations
                if (!finalTrailerUrl.isNullOrEmpty()) this.trailers.add(TrailerData(finalTrailerUrl, null, false))
            }
        } else {
            val runtimeMinutes = extractDetailDuration(document, detailScope)
            newMovieLoadResponse(displayTitle, cleanUrl, TvType.Movie, cleanUrl) {
                this.posterUrl = finalPoster
                this.backgroundPosterUrl = finalPoster
                this.plot = plot; this.year = year; this.score = Score.from10(ratingValue)
                this.duration = runtimeMinutes
                this.tags = tags; this.actors = actors; this.recommendations = movieRecommendations
                if (!finalTrailerUrl.isNullOrEmpty()) this.trailers.add(TrailerData(finalTrailerUrl, null, false))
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
        var response = app.get(currentUrl)
        var document = response.document

        if (currentUrl.contains("/nontondrama", ignoreCase = true)) {
            val query = try { URI(currentUrl).query.orEmpty() } catch (_: Exception) { currentUrl.substringAfter("?", "") }
            val pageSlug = query.split("&")
                .firstOrNull { it.startsWith("page=", ignoreCase = true) }
                ?.substringAfter("=")
                ?.trim()
                .orEmpty()
            if (pageSlug.isNotBlank() && !pageSlug.contains("/")) {
                val candidate = "https://tv1.nontondrama.vip/$pageSlug"
                val res = app.get(candidate)
                if (res.isSuccessful && res.document.selectFirst("ul#player-list li a") != null) {
                    currentUrl = candidate
                    response = res
                    document = res.document
                }
            }
        }

        if (document.title().contains("Loading", ignoreCase = true) || document.select("#loading").isNotEmpty()) {
            val path = try { URI(currentUrl).path } catch (e: Exception) { "" }
            currentUrl = if (currentUrl.contains("nontondrama", true)) {
                "https://tv1.nontondrama.vip$path"
            } else {
                "$mainUrl$path"
            }
            response = app.get(currentUrl)
            document = response.document
        }

        val redirectButton = document.select("a:contains(Buka Sekarang), a.btn:contains(Nontondrama)").first()
        if (redirectButton != null && redirectButton.attr("href").isNotEmpty()) {
            currentUrl = fixUrl(redirectButton.attr("href"))
            document = app.get(currentUrl).document
        }

        val playerLinks = document.select("ul#player-list li a")
            .mapNotNull { it.attr("data-url").takeIf { u -> u.isNotBlank() } }

        Log.d(DEBUG_TAG, "loadLinks page=$currentUrl players=${playerLinks.size}")
        playerLinks.forEachIndexed { index, raw ->
            Log.d(DEBUG_TAG, "rawPlayer[$index]=$raw")
        }

        val host = try { URI(currentUrl).host } catch (e: Exception) { "tv1.nontondrama.vip" }
        val baseDomain = host?.split(".")?.takeLast(2)?.joinToString(".")

        val possibleKeys = listOfNotNull(
            host, baseDomain,
            "tv1.lk21official.cc", "tv2.lk21official.cc", "tv3.lk21official.cc",
            "tv4.lk21official.cc", "tv5.lk21official.cc", "tv6.lk21official.cc",
            "tv7.lk21official.cc", "tv8.lk21official.cc", "tv9.lk21official.cc",
            "tv10.lk21official.cc", "tv11.lk21official.cc", "tv12.lk21official.cc",
            "tv13.lk21official.cc", "tv14.lk21official.cc", "lk21official.cc",
            "tv1.nontondrama.vip", "tv2.nontondrama.vip", "tv3.nontondrama.vip",
            "tv4.nontondrama.vip", "nontondrama.vip",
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

        val emittedCount = AtomicInteger(0)
        val routedPlayers = AtomicInteger(0)

        val tracedCallback: (ExtractorLink) -> Unit = { link ->
            emittedCount.incrementAndGet()
            Log.d(
                DEBUG_TAG,
                "callback media source=${link.source} name=${link.name} type=${link.type} " +
                    "url=${link.url} referer=${link.referer} headers=${link.headers.keys}"
            )
            callback(link)
        }

        allSources.amap { rawPlayer ->
            val resolvedUrl = resolveVideonode(rawPlayer, currentUrl)
            if (resolvedUrl.isNullOrBlank()) {
                Log.w(DEBUG_TAG, "routing failed rawPlayer=$rawPlayer reason=resolver_empty")
                return@amap
            }

            val extractorReferer = if (hostMatches(rawPlayer, "videonode.de")) rawPlayer else currentUrl
            Log.d(DEBUG_TAG, "resolvedIframe=$resolvedUrl rawPlayer=$rawPlayer")

            when {
                hostMatches(resolvedUrl, "emturbovid.com") ||
                    hostMatches(resolvedUrl, "turbovidhls.com") -> {
                    routedPlayers.incrementAndGet()
                    Lk21TurboExtractor().getUrl(resolvedUrl, extractorReferer, subtitleCallback, tracedCallback)
                }
                resolvedUrl.contains("/iframe/turbovip/") -> {
                    routedPlayers.incrementAndGet()
                    val id = resolvedUrl.substringAfter("/iframe/turbovip/").substringBefore("/")
                    Lk21TurboExtractor().getUrl("https://turbovidhls.com/t/$id", currentUrl, subtitleCallback, tracedCallback)
                }
                hostMatches(resolvedUrl, "playcdn.de") -> {
                    routedPlayers.incrementAndGet()
                    PlayCdnP2PExtractor().getUrl(resolvedUrl, extractorReferer, subtitleCallback, tracedCallback)
                }
                resolvedUrl.contains("/iframe/p2p/") -> {
                    routedPlayers.incrementAndGet()
                    val id = resolvedUrl.substringAfter("/iframe/p2p/").substringBefore("/")
                    HowNetworkExtractor().getUrl("https://cloud.hownetwork.xyz/video.php?id=$id", currentUrl, subtitleCallback, tracedCallback)
                }
                rawPlayer.contains("/iframe3/cast/", ignoreCase = true) ||
                    hostMatches(resolvedUrl, "mfw09.org") ||
                    hostMatches(resolvedUrl, "gn1r5n.org") ||
                    hostMatches(resolvedUrl, "weneverbeenfree.com") -> {
                    routedPlayers.incrementAndGet()
                    Log.d(DEBUG_TAG, "extractor=Cast resolvedIframe=$resolvedUrl referer=$extractorReferer")
                    try {
                        CastExtractor().getUrl(resolvedUrl, extractorReferer, subtitleCallback, tracedCallback)
                    } catch (e: Exception) {
                        Log.e(DEBUG_TAG, "extractor=Cast failed resolvedIframe=$resolvedUrl", e)
                    }
                }
                resolvedUrl.contains("/iframe/cast/") -> {
                    routedPlayers.incrementAndGet()
                    val id = resolvedUrl.substringAfter("/iframe/cast/").substringBefore("/")
                    CastExtractor().getUrl("https://weneverbeenfree.com/e/$id", currentUrl, subtitleCallback, tracedCallback)
                }
                (rawPlayer.contains("/iframe3/hydrax/", ignoreCase = true) ||
                    hostMatches(resolvedUrl, "abyssplayer.com") ||
                    hostMatches(resolvedUrl, "abysscdn.com") ||
                    hostMatches(resolvedUrl, "abyss.to")) &&
                    !resolvedUrl.contains("/iframe/hydrax/") -> {
                    routedPlayers.incrementAndGet()
                    AbyssExtractor().getUrl(resolvedUrl, currentUrl, subtitleCallback, tracedCallback)
                }
                resolvedUrl.contains("/iframe/hydrax/") -> {
                    routedPlayers.incrementAndGet()
                    val id = resolvedUrl.substringAfter("/iframe/hydrax/").substringBefore("/")
                    AbyssExtractor().getUrl("https://abyssplayer.com/?v=$id", currentUrl, subtitleCallback, tracedCallback)
                }
                else -> Log.w(DEBUG_TAG, "routing unmatched rawPlayer=$rawPlayer resolvedIframe=$resolvedUrl")
            }
        }

        Log.d(
            DEBUG_TAG,
            "loadLinks done page=$currentUrl routed=${routedPlayers.get()} emittedMedia=${emittedCount.get() > 0}"
        )
        return emittedCount.get() > 0
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor? {
        val mobileUA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36"
        return Interceptor { chain ->
            val originalRequest = chain.request()
            val url = originalRequest.url.toString()
            if (url.contains("127.0.0.1")) return@Interceptor chain.proceed(originalRequest)
            when {
                url.contains("turbovidhls.com") || url.contains("etvp.cc") || url.contains("hownetwork.xyz") -> {
                    val host = try { URI(url).host ?: "" } catch (_: Exception) { "" }
                    chain.proceed(originalRequest.newBuilder().header("User-Agent", mobileUA).header("Origin", "https://$host").header("Referer", "https://$host/").build())
                }
                url.contains("googleusercontent.com") -> {
                    val cleanRequest = originalRequest.newBuilder().removeHeader("Referer").removeHeader("Origin").build()
                    val response = chain.proceed(cleanRequest)
                    if (response.code == 429) { response.close(); Thread.sleep(1000L); chain.proceed(cleanRequest) } else response
                }
                else -> chain.proceed(originalRequest)
            }
        }
    }
}
