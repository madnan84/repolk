package com.LayarKacaProvider

import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

// Penggunaan jsonMapper unik khusus ekstraktor agar tidak tabrakan dengan classpath global
private val jsonMapper: ObjectMapper = jacksonObjectMapper()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

// =========================================================================
// DATA CLASSES UNTUK TYPE-SAFE JSON PARSING
// =========================================================================
data class HydraxData(
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("md5_id") val md5_id: String? = null,
    @JsonProperty("user_id") val user_id: String? = null,
    @JsonProperty("media") val media: String? = null
)

data class HydraxMedia(
    @JsonProperty("mp4") val mp4: HydraxMp4? = null
)

data class HydraxMp4(
    @JsonProperty("sources") val sources: List<HydraxSource>? = null,
    @JsonProperty("domains") val domains: JsonNode? = null,
    @JsonProperty("fristDatas") val firstDatas: List<HydraxFirstData>? = null
)

data class HydraxSource(
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("res_id") val resId: Int? = null,
    @JsonProperty("codec") val codec: String? = null,
    @JsonProperty("path") val path: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("size") val size: Long? = null,
    @JsonProperty("partSize") val partSize: Long? = null,
    @JsonProperty("sub") val sub: String? = null,
    @JsonProperty("status") val status: Boolean? = null
)

data class HydraxFirstData(
    @JsonProperty("res_id") val resId: Int? = null,
    @JsonProperty("size") val size: Long? = null,
    @JsonProperty("codec") val codec: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("partSize") val partSize: Long? = null
)

data class HowNetworkResponse(
    @JsonProperty("poster") val poster: String?,
    @JsonProperty("file") val file: String?,
    @JsonProperty("type") val type: String?,
    @JsonProperty("title") val title: String?
)

data class PlayCdnVerifyResponse(
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("fileUrl") val fileUrl: String? = null,
    @JsonProperty("message") val message: String? = null
)

data class CastChalResp(
    @JsonProperty("nonce") val nonce: String?,
    @JsonProperty("challenge_id") val challenge_id: String?
)
data class CastAttestResp(
    @JsonProperty("viewer_id") val viewer_id: String?,
    @JsonProperty("device_id") val device_id: String?,
    @JsonProperty("token") val token: String?
)
data class CastCaptchaResp(
    @JsonProperty("pow_token") val pow_token: String?,
    @JsonProperty("pow_nonce") val pow_nonce: String?,
    @JsonProperty("pow_difficulty") val pow_difficulty: Int?
)
data class CastVerifyResp(
    @JsonProperty("token") val token: String?,
    @JsonProperty("captcha_token") val captcha_token: String?
)
data class CastPbResp(
    @JsonProperty("playback") val playback: CastPlaybackInfo?
)
data class CastPlaybackInfo(
    @JsonProperty("iv") val iv: String?,
    @JsonProperty("payload") val payload: String?,
    @JsonProperty("key_parts") val key_parts: List<String>?
)
data class CastDecrypted(
    @JsonProperty("sources") val sources: List<CastSource>?
)
data class CastSource(
    @JsonProperty("url") val url: String?,
    @JsonProperty("label") val label: String?,
    @JsonProperty("type") val type: String?
)

// =========================================================================
// MESIN SERVER PROXY LOKAL (OBAT ANTI-CRONET & BYPASS LIMIT HYDRAX)
// =========================================================================
object HydraxProxy {
    var port: Int = 0
    @Volatile private var isRunning = false
    private var serverSocket: ServerSocket? = null

    private data class PartMap(
        val partUrls: List<String>,
        val partSizes: List<Long>,
        val cumulativeStarts: List<Long>,
        val virtualTotalSize: Long,
        val isSingleChunkOnly: Boolean
    )

    private val partMapCache = ConcurrentHashMap<String, PartMap>()
    private const val MAX_DISCOVERY_PARTS = 32

    private val proxyClient by lazy {
        app.baseClient.newBuilder()
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 100
                maxRequestsPerHost = 100
            })
            .build()
    }

    fun sourceId(realUrl: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(realUrl.toByteArray(Charsets.UTF_8))
            .take(6)
            .joinToString("") { "%02x".format(it) }

    private fun physicalPartUrl(realUrl: String, partIndex: Int): String =
        if (partIndex == 0) realUrl else "$realUrl$partIndex"

    private fun probeRangeSize(targetUrl: String): Long? {
        val probe = Request.Builder()
            .url(targetUrl)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
            .header("Referer", "https://abyssplayer.com/")
            .header("Origin", "https://abyssplayer.com")
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=0-0")
            .build()

        return try {
            proxyClient.newCall(probe).execute().use { resp ->
                if (resp.code !in 200..299) return null
                val contentRange = resp.header("Content-Range").orEmpty()
                Regex("(?i)^bytes\\s+\\d+-\\d+/(\\d+)$")
                    .find(contentRange)?.groupValues?.getOrNull(1)?.toLongOrNull()
                    ?: if (resp.code == 200) resp.header("Content-Length")?.toLongOrNull() else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun buildCandidateBases(realUrl: String, fallbackUrl: String?): List<String> {
        val out = linkedSetOf<String>()
        val cleanFallback = fallbackUrl?.takeIf { it.isNotBlank() && it != realUrl }
        val isFdUrl = realUrl.substringBefore("?").endsWith(".fd", ignoreCase = true)

        if (isFdUrl && cleanFallback != null) out.add(cleanFallback)
        out.add(realUrl)
        if (cleanFallback != null) out.add(cleanFallback)

        // Jika URL berakhiran .fd dan tidak ada alt, coba derivasi kandidat tanpa .fd
        if (isFdUrl) {
            val noFd = realUrl.replace(Regex("(?i)\\.fd(?=($|\\?))"), "")
            if (noFd.isNotBlank() && noFd != realUrl) out.add(noFd)
        }
        return out.toList()
    }

    private fun discoverPartMap(
        realUrl: String,
        fallbackUrl: String?,
        expectedVirtualSize: Long?,
        sourceId: String
    ): PartMap? {
        val candidates = buildCandidateBases(realUrl, fallbackUrl)
        var fallbackSingleChunkMap: PartMap? = null

        for (baseCandidate in candidates) {
            val urls = mutableListOf<String>()
            val sizes = mutableListOf<Long>()
            var total = 0L

            for (partIndex in 0 until MAX_DISCOVERY_PARTS) {
                val partUrl = physicalPartUrl(baseCandidate, partIndex)
                val partSize = probeRangeSize(partUrl) ?: break
                if (partSize <= 0L) break
                urls.add(partUrl)
                sizes.add(partSize)
                total += partSize

                if (expectedVirtualSize != null && total >= expectedVirtualSize) {
                    break
                }
            }

            if (urls.isNotEmpty()) {
                val isSingleChunk = urls.size == 1 &&
                    expectedVirtualSize != null &&
                    total < expectedVirtualSize
                val virtualTotal = expectedVirtualSize ?: total
                val starts = ArrayList<Long>(sizes.size)
                var cumulative = 0L
                sizes.forEach { size ->
                    starts.add(cumulative)
                    cumulative += size
                }
                val map = PartMap(urls, sizes, starts, virtualTotal, isSingleChunk)
                val hostLabel = runCatching { URI(baseCandidate).host }.getOrDefault("unknown")
                Log.i(
                    "HydraxProxy",
                    "sourceMap sourceId=$sourceId base=$hostLabel " +
                        "parts=${urls.size} sum=$total virtualTotal=$virtualTotal singleChunk=$isSingleChunk"
                )
                if (!isSingleChunk || urls.size > 1) {
                    return map
                }
                if (fallbackSingleChunkMap == null) {
                    fallbackSingleChunkMap = map
                }
            }
        }
        return fallbackSingleChunkMap
    }

    private fun getPartMap(
        realUrl: String,
        fallbackUrl: String?,
        expectedVirtualSize: Long?,
        sourceId: String
    ): PartMap? {
        partMapCache[realUrl]?.let { return it }
        return synchronized(partMapCache) {
            partMapCache[realUrl] ?: discoverPartMap(
                realUrl,
                fallbackUrl,
                expectedVirtualSize,
                sourceId
            )?.also { partMapCache[realUrl] = it }
        }
    }

    private fun writeRangeNotSatisfiable(
        output: java.io.OutputStream,
        virtualTotalSize: Long
    ) {
        output.write("HTTP/1.1 416 Range Not Satisfiable\r\n".toByteArray())
        output.write("Content-Range: bytes */$virtualTotalSize\r\n".toByteArray())
        output.write("Content-Length: 0\r\n".toByteArray())
        output.write("Connection: close\r\n\r\n".toByteArray())
        output.flush()
    }

    fun start() {
        Log.i("HydraxProxy", "H3_MULTIPART_SEEK_FIX_BUILD=20261220_V4")
        if (isRunning) return
        try {
            serverSocket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
            port = serverSocket!!.localPort
            isRunning = true
            thread {
                while (isRunning) {
                    try {
                        val client = serverSocket!!.accept()
                        thread { handleClient(client) }
                    } catch (e: Exception) {
                        if (isRunning) Log.w("HydraxProxy", "Accept error: ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("HydraxProxy", "Gagal start server proxy: ${e.message}")
        }
    }

    fun stop() {
        isRunning = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        port = 0
        Log.i("HydraxProxy", "Proxy server dihentikan.")
    }

    private fun handleClient(client: Socket) {
        var response: Response? = null
        val clientId = System.currentTimeMillis().toString().takeLast(5)

        try {
            client.soTimeout = 15000
            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
            val output = client.getOutputStream()

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val path = parts[1]
            if (!path.contains("?url=")) return

            val query = path.substringAfter("?")
            val params = query.split("&").associate { pair ->
                val eqIdx = pair.indexOf('=')
                if (eqIdx < 0) pair to ""
                else pair.substring(0, eqIdx) to pair.substring(eqIdx + 1)
            }

            val encodedUrl = params["url"] ?: return
            val keyHex = params["key"] ?: return
            val realUrl = String(Base64.decode(encodedUrl, Base64.URL_SAFE))
            val fallbackUrl = params["alt"]?.takeIf { it.isNotBlank() }?.let {
                runCatching { String(Base64.decode(it, Base64.URL_SAFE)) }.getOrNull()
            }
            val expectedVirtualSize = params["size"]?.toLongOrNull()?.takeIf { it > 0L }
            val sourceId = params["sid"]?.takeIf { it.matches(Regex("[a-fA-F0-9]{12}")) }
                ?: sourceId(realUrl)

            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine()
                if (line.isNullOrEmpty()) break
                if (line.lowercase().startsWith("range:")) {
                    rangeHeader = line.substringAfter(":").trim()
                }
            }

            val requestedRange = rangeHeader
                ?.removePrefix("bytes=")
                ?.substringBefore(",")
                ?.split("-", limit = 2)
            val reqStart = requestedRange?.getOrNull(0)?.toLongOrNull() ?: 0L
            val reqEnd = requestedRange?.getOrNull(1)?.toLongOrNull()
            Log.i("HydraxProxy", "[$clientId] [->] EXO MINTA RANGE : ${rangeHeader ?: "FULL (bytes=0-)"}")

            val partMap = getPartMap(realUrl, fallbackUrl, expectedVirtualSize, sourceId)
            if (partMap == null) {
                Log.e("HydraxProxy", "[$clientId] sourceMapUnavailable sourceId=$sourceId")
                output.write("HTTP/1.1 503 Service Unavailable\r\n".toByteArray())
                output.write("Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                output.flush()
                return
            }

            if (reqStart < 0L || reqStart >= partMap.virtualTotalSize ||
                (reqEnd != null && reqEnd < reqStart)
            ) {
                writeRangeNotSatisfiable(output, partMap.virtualTotalSize)
                return
            }

            val partIndex = partMap.cumulativeStarts.indices.firstOrNull { idx ->
                val start = partMap.cumulativeStarts[idx]
                reqStart >= start && reqStart < start + partMap.partSizes[idx]
            }
            if (partIndex == null) {
                // Jika single-chunk (.fd saja) dan seek di luar chunk yang dipetakan,
                // coba probe langsung ke realUrl dengan Range asli (server mungkin mengembalikan 206 atau 416)
                if (partMap.isSingleChunkOnly) {
                    val directRangeEnd = reqEnd ?: (partMap.virtualTotalSize - 1L)
                    val directReq = Request.Builder()
                        .url(realUrl)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                        .header("Referer", "https://abyssplayer.com/")
                        .header("Origin", "https://abyssplayer.com")
                        .header("Accept-Encoding", "identity")
                        .header("Range", "bytes=$reqStart-$directRangeEnd")
                        .build()
                    response = proxyClient.newCall(directReq).execute()
                    if (response.code == 206) {
                        val code = response.code
                        output.write("HTTP/1.1 $code ${response.message}\r\n".toByteArray())
                        for ((key, value) in response.headers) {
                            if (key.equals("transfer-encoding", true) ||
                                key.equals("content-encoding", true) ||
                                key.equals("connection", true)) continue
                            output.write("$key: $value\r\n".toByteArray())
                        }
                        output.write("Connection: close\r\n\r\n".toByteArray())
                        output.flush()
                        val inputStream = response.body.byteStream()
                        val buffer = ByteArray(32768)
                        var bytesRead: Int
                        while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                            output.flush()
                        }
                        return
                    }
                    response.close()
                    response = null
                }
                Log.w(
                    "HydraxProxy",
                    "[$clientId] seekOutsideMappedParts sourceId=$sourceId reqStart=$reqStart " +
                        "mappedEnd=${partMap.cumulativeStarts.last() + partMap.partSizes.last()}"
                )
                writeRangeNotSatisfiable(output, partMap.virtualTotalSize)
                return
            }

            val partStart = partMap.cumulativeStarts[partIndex]
            val partSize = partMap.partSizes[partIndex]
            val localOffset = reqStart - partStart
            val requestedLocalEnd = reqEnd?.minus(partStart)
            val localEnd = minOf(partSize - 1L, requestedLocalEnd ?: (partSize - 1L))
            val targetUrl = partMap.partUrls[partIndex]
            val serverRangeHeader = "bytes=$localOffset-$localEnd"

            val request = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                .header("Referer", "https://abyssplayer.com/")
                .header("Origin", "https://abyssplayer.com")
                .header("Accept-Encoding", "identity")
                .header("Range", serverRangeHeader)
                .build()

            val startTime = System.currentTimeMillis()
            response = proxyClient.newCall(request).execute()
            val timeTaken = System.currentTimeMillis() - startTime

            val code = response.code
            val contentRange = response.header("Content-Range").orEmpty()
            var translatedContentRange: String? = null

            if (code == 206 && contentRange.isNotEmpty()) {
                val match = Regex("(?i)^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$").find(contentRange)
                val physStart = match?.groupValues?.getOrNull(1)?.toLongOrNull()
                val physEnd = match?.groupValues?.getOrNull(2)?.toLongOrNull()
                if (physStart != null && physEnd != null) {
                    val globalStart = partStart + physStart
                    val globalEnd = partStart + physEnd
                    translatedContentRange = "bytes $globalStart-$globalEnd/${partMap.virtualTotalSize}"
                }
            }

            output.write("HTTP/1.1 $code ${response.message}\r\n".toByteArray())
            for ((key, value) in response.headers) {
                if (key.equals("transfer-encoding", true) ||
                    key.equals("content-encoding", true) ||
                    key.equals("connection", true) ||
                    key.equals("content-range", true)) continue
                output.write("$key: $value\r\n".toByteArray())
            }
            if (code == 206 && translatedContentRange != null) {
                output.write("Content-Range: $translatedContentRange\r\n".toByteArray())
            }
            output.write("Connection: close\r\n\r\n".toByteArray())
            output.flush()

            if (!response.isSuccessful) return

            val inputStream = response.body.byteStream()
            val keyBytes = keyHex.toByteArray(Charsets.UTF_8)
            val secretKey = SecretKeySpec(keyBytes, "AES")
            val ivSpec = IvParameterSpec(keyBytes.copyOfRange(0, 16))
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, ivSpec)

            if (reqStart > 0 && reqStart < 65536) {
                cipher.update(ByteArray(reqStart.toInt()))
            }

            var offset = reqStart
            var totalSent = 0L
            val buffer = ByteArray(32768)
            var bytesRead: Int

            while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                if (offset < 65536) {
                    val n = minOf(bytesRead.toLong(), 65536L - offset).toInt()
                    val decrypted = cipher.update(buffer, 0, n)
                    if (decrypted != null) output.write(decrypted)
                    if (n < bytesRead) output.write(buffer, n, bytesRead - n)
                } else {
                    output.write(buffer, 0, bytesRead)
                }
                offset += bytesRead
                totalSent += bytesRead
                output.flush()
            }
            val finalTime = (System.currentTimeMillis() - startTime - timeTaken) / 1000.0
            val kbps = if (finalTime > 0) (totalSent / 1024.0) / finalTime else 0.0
            Log.i("HydraxProxy", "[$clientId] [OK] Streaming Selesai. Total: $totalSent bytes | Speed: ${String.format("%.2f", kbps)} KB/s")
        } catch (e: SocketException) {
            Log.w("HydraxProxy", "[$clientId] [X] ExoPlayer memutus koneksi/Seek/Cancel: ${e.message ?: "Broken Pipe"}")
        } catch (e: Exception) {
            Log.e("HydraxProxy", "[$clientId] [!] Error Stream putus di tengah jalan: ${e.message}")
        } finally {
            try { response?.close() } catch (_: Exception) {}
            try { client.close() } catch (_: Exception) {}
        }
    }
}

// =========================================================================
// EXTRACTOR 1: ABYSS / HYDRAX
// =========================================================================
open class AbyssExtractor : ExtractorApi() {
    override val name = "Abyss"
    override val mainUrl = "https://abyssplayer.com"
    override val requiresReferer = true

    private fun baseHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36",
        "Referer"    to referer,
        "Origin"     to mainUrl,
        "Accept"     to "*/*"
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val pageRef = referer ?: "$mainUrl/"
        val slug = extractSlugFromUrl(url) ?: return
        val hdrs = baseHeaders(pageRef)

        try {
            val html = app.get("$mainUrl/?v=$slug", headers = hdrs).text
            val datas = Regex("""datas\s*=\s*"([^"]+)"""").find(html)?.groupValues?.get(1) ?: return

            val decodedDatas = String(Base64.decode(datas, Base64.DEFAULT), Charsets.ISO_8859_1)
            val dataJson = jsonMapper.readValue(decodedDatas, HydraxData::class.java)

            val infoSlug = dataJson.slug ?: slug
            val md5Id = dataJson.md5_id ?: return
            val userId = dataJson.user_id ?: return
            val mediaStr = dataJson.media ?: return

            val hashInput = "$userId:$infoSlug:$md5Id".toByteArray(Charsets.UTF_8)
            val md5Hash = MessageDigest.getInstance("MD5").digest(hashInput)
            val keyHex = md5Hash.joinToString("") { "%02x".format(it) }

            val keyBytes = keyHex.toByteArray(Charsets.UTF_8)
            val ivBytes = keyBytes.copyOfRange(0, 16)

            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val secretKey = SecretKeySpec(keyBytes, "AES")
            val ivSpec = IvParameterSpec(ivBytes)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, ivSpec)

            val decryptedText = String(cipher.doFinal(mediaStr.toByteArray(Charsets.ISO_8859_1)), Charsets.UTF_8)
            val mediaJson = jsonMapper.readValue(decryptedText, HydraxMedia::class.java)

            val mp4 = mediaJson.mp4
            val mp4Sources = mp4?.sources.orEmpty()
            val firstDataByResolution = mp4?.firstDatas.orEmpty()
                .mapNotNull { item -> item.resId?.let { it to item } }
                .toMap()

            mp4Sources.forEach { src ->
                if (src.status == false) return@forEach
                val label = src.label ?: "Unknown"
                val firstData = src.resId?.let { firstDataByResolution[it] }
                val path = src.path.orEmpty()
                val baseUrl = src.url.orEmpty()

                val altUrl = when {
                    path.startsWith("https://") || path.startsWith("http://") -> path
                    baseUrl.startsWith("https://") || baseUrl.startsWith("http://") ->
                        if (path.isNotBlank()) "${baseUrl.trimEnd('/')}/${path.trimStart('/')}" else baseUrl
                    else -> ""
                }
                val srcUrl = firstData?.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: altUrl

                if (srcUrl.isNotBlank()) {
                    val filename = try {
                        URI(srcUrl).path.substringAfterLast("/")
                    } catch (_: Exception) {
                        path.substringAfterLast("/")
                    }
                    if (filename.isBlank()) return@forEach
                    val fnHash = MessageDigest.getInstance("MD5").digest(filename.toByteArray(Charsets.UTF_8))
                    val fnKeyHex = fnHash.joinToString("") { "%02x".format(it) }
                    val sourceId = HydraxProxy.sourceId(srcUrl)

                    HydraxProxy.start()

                    val encodedUrl = Base64.encodeToString(srcUrl.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP)
                    val altParam = if (altUrl.isNotBlank() && altUrl != srcUrl) {
                        "&alt=" + Base64.encodeToString(altUrl.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP)
                    } else ""
                    val sizeParam = (firstData?.size ?: src.size)?.takeIf { it > 0L }?.toString().orEmpty()
                    val localProxyUrl =
                        "http://127.0.0.1:${HydraxProxy.port}/?url=$encodedUrl" +
                            "&key=$fnKeyHex&size=$sizeParam&sid=$sourceId$altParam"

                    callback(
                        newExtractorLink(
                            source = name,
                            name = name,
                            url = localProxyUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = pageRef
                            this.quality = labelToQuality(label)
                        }
                    )
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun extractSlugFromUrl(url: String): String? {
        val vParam = url.substringAfter("?v=", "").substringBefore("&")
        if (vParam.isNotEmpty() && url.contains("?v=")) return vParam
        Regex("""(?:e|embed|v|play)/([a-zA-Z0-9_\-]{6,20})""").find(url)?.groupValues?.get(1)?.let { return it }
        return url.split("?").first().trimEnd('/').split('/').lastOrNull()?.takeIf { it.matches(Regex("[a-zA-Z0-9_\\-]{6,20}")) }
    }

    private fun labelToQuality(label: String): Int = when {
        label.contains("2160") || label.contains("4k", ignoreCase = true) -> Qualities.P2160.value
        label.contains("1440") -> Qualities.P1440.value
        label.contains("1080") -> Qualities.P1080.value
        label.contains("720")  -> Qualities.P720.value
        label.contains("480")  -> Qualities.P480.value
        label.contains("360")  -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }
}

// =========================================================================
// EXTRACTOR 2: TURBO VIP
// =========================================================================
open class Lk21TurboExtractor : ExtractorApi() {
    override var name    = "LK21 TurboVIP"
    override var mainUrl = "https://turbovidhls.com"
    override val requiresReferer = false

    companion object {
        private const val DEBUG_TAG = "LAYARKACA_DEBUG"
        private const val TURBO_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36"
    }

    private fun originOf(value: String): String? = try {
        val uri = URI(value)
        if (uri.scheme.isNullOrBlank() || uri.host.isNullOrBlank()) null
        else "${uri.scheme}://${uri.host}${if (uri.port > 0) ":${uri.port}" else ""}"
    } catch (_: Exception) {
        null
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val id = url.substringAfter("/t/").substringBefore("?")
            if (id.isEmpty() || !url.contains("/t/")) return

            val playerUrl = if (url.startsWith("http://") || url.startsWith("https://")) url else "$mainUrl/t/$id"
            val wrapperReferer = referer ?: "https://playeriframe.sbs/"
            val pageHeaders = mutableMapOf(
                "User-Agent" to TURBO_UA,
                "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8",
                "Referer" to wrapperReferer
            ).apply {
                originOf(wrapperReferer)?.let { put("Origin", it) }
            }

            val playerResponse = app.get(playerUrl, headers = pageHeaders)
            val html = playerResponse.text
            var m3u8Url = Regex("""data-hash="([^"]+)"""").find(html)?.groupValues?.get(1)
            if (m3u8Url.isNullOrBlank()) {
                m3u8Url = Regex("""urlPlay\s*=\s*'([^']+)'""").find(html)?.groupValues?.get(1)
            }
            if (m3u8Url.isNullOrBlank()) return

            val type = if (m3u8Url.substringBefore("?").endsWith(".mp4", ignoreCase = true)) {
                ExtractorLinkType.VIDEO
            } else {
                ExtractorLinkType.M3U8
            }

            callback(
                newExtractorLink(
                    source = "LK21 TurboVIP",
                    name   = "TurboVIP HD",
                    url    = m3u8Url,
                    type   = type
                ) {
                    this.quality = Qualities.Unknown.value
                }
            )
        } catch (e: Exception) {
            Log.e(DEBUG_TAG, "extractor=TurboVIP exception url=$url", e)
        }
    }
}

private data class HlsVariant(val label: String, val url: String)

private fun qualityFromLabel(label: String): Int = when {
    label.contains("2160") || label.contains("4k", ignoreCase = true) -> Qualities.P2160.value
    label.contains("1440") -> Qualities.P1440.value
    label.contains("1080") -> Qualities.P1080.value
    label.contains("720") -> Qualities.P720.value
    label.contains("480") -> Qualities.P480.value
    label.contains("360") -> Qualities.P360.value
    else -> Qualities.Unknown.value
}

private fun parseHlsMasterVariants(playlist: String, masterUrl: String): List<HlsVariant> {
    if (!playlist.contains("#EXTM3U") || !playlist.contains("#EXT-X-STREAM-INF")) {
        return emptyList()
    }
    val lines = playlist.lineSequence().map { it.trim() }.toList()
    val result = mutableListOf<HlsVariant>()
    for (index in lines.indices) {
        val info = lines[index]
        if (!info.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) continue
        val uri = lines.drop(index + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: continue
        val resolution = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
            .find(info)?.groupValues?.getOrNull(1)
        val name = Regex("""NAME=\"([^\"]+)\"""", RegexOption.IGNORE_CASE)
            .find(info)?.groupValues?.getOrNull(1)
        val bandwidth = Regex("""AVERAGE-BANDWIDTH=(\d+)|BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
            .find(info)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
        val label = when {
            !resolution.isNullOrBlank() -> "${resolution}p"
            !name.isNullOrBlank() -> name
            !bandwidth.isNullOrBlank() -> "${(bandwidth.toLong() / 1000)}k"
            else -> "Auto"
        }
        val absolute = runCatching { URI(masterUrl).resolve(uri).toString() }.getOrDefault(uri)
        if (absolute.startsWith("http://") || absolute.startsWith("https://")) {
            result.add(HlsVariant(label, absolute))
        }
    }
    return result.distinctBy { it.url }
}

// =========================================================================
// EXTRACTOR 3: PLAYCDN P2P
// =========================================================================
open class PlayCdnP2PExtractor : ExtractorApi() {
    override var name = "LK21 PlayCDN P2P"
    override var mainUrl = "https://playcdn.de"
    override val requiresReferer = false

    companion object {
        private const val DEBUG_TAG = "LAYARKACA_DEBUG"
        private const val PLAYCDN_ORIGIN = "https://playcdn.de"
        private const val PLAYCDN_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    }

    private class SessionCookieJar : CookieJar {
        private val cookies = mutableListOf<Cookie>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            synchronized(this.cookies) {
                cookies.forEach { incoming ->
                    this.cookies.removeAll {
                        it.name == incoming.name && it.domain == incoming.domain && it.path == incoming.path
                    }
                    if (incoming.expiresAt > System.currentTimeMillis()) this.cookies.add(incoming)
                }
            }
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            return synchronized(cookies) {
                cookies.removeAll { it.expiresAt <= now }
                cookies.filter { it.matches(url) }
            }
        }
    }

    private fun requestBuilder(url: String, referer: String): Request.Builder = Request.Builder()
        .url(url)
        .header("User-Agent", PLAYCDN_UA)
        .header("Accept", "*/*")
        .header("Origin", PLAYCDN_ORIGIN)
        .header("Referer", referer)

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val client = app.baseClient.newBuilder()
                .cookieJar(SessionCookieJar())
                .followRedirects(true)
                .build()

            val pageRequest = Request.Builder()
                .url(url)
                .header("User-Agent", PLAYCDN_UA)
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .apply { referer?.takeIf { it.isNotBlank() }?.let { header("Referer", it) } }
                .build()

            val playerUrl = client.newCall(pageRequest).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("player HTTP ${response.code}")
                response.body.string()
                response.request.url.toString()
            }

            val playerUri = URI(playerUrl)
            val playerOrigin = "${playerUri.scheme}://${playerUri.host}" +
                if (playerUri.port > 0) ":${playerUri.port}" else ""
            val slug = playerUri.path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("player slug kosong")

            val verifyRequest = requestBuilder("$playerOrigin/verify/$slug", playerUrl).get().build()
            val verify = client.newCall(verifyRequest).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("verify HTTP ${response.code}")
                jsonMapper.readValue(response.body.string(), PlayCdnVerifyResponse::class.java)
            }

            if (!verify.status.equals("success", ignoreCase = true)) return
            val mediaUrl = verify.fileUrl?.takeIf { it.startsWith("http") } ?: return
            val mediaType = if (mediaUrl.substringBefore("?").endsWith(".mp4", ignoreCase = true)) {
                ExtractorLinkType.VIDEO
            } else {
                ExtractorLinkType.M3U8
            }

            val variants = if (mediaType == ExtractorLinkType.M3U8) {
                runCatching {
                    val playlist = client.newCall(requestBuilder(mediaUrl, playerUrl).get().build()).execute().use {
                        if (it.isSuccessful) it.body.string() else ""
                    }
                    parseHlsMasterVariants(playlist, mediaUrl)
                }.getOrDefault(emptyList())
            } else emptyList()

            if (variants.isNotEmpty()) {
                variants.forEach { variant ->
                    callback(
                        newExtractorLink(source = name, name = "PlayCDN ${variant.label}", url = variant.url, type = ExtractorLinkType.M3U8) {
                            this.quality = qualityFromLabel(variant.label)
                        }
                    )
                }
            } else {
                callback(
                    newExtractorLink(source = name, name = "PlayCDN P2P", url = mediaUrl, type = mediaType) {
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        } catch (e: Exception) {
            Log.e(DEBUG_TAG, "extractor=PlayCDN failed player=$url", e)
        }
    }
}

// =========================================================================
// EXTRACTOR 4: HOW NETWORK
// =========================================================================
open class HowNetworkExtractor : ExtractorApi() {
    override var name    = "LK21 HowNetwork"
    override var mainUrl = "https://cloud.hownetwork.xyz"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val id = url.substringAfter("id=").substringBefore("&")
            if (id.isEmpty()) return

            val response = app.post(
                url = "$mainUrl/api2.php?id=$id",
                headers = mapOf(
                    "Origin"     to mainUrl,
                    "Referer"    to url,
                    "Accept"     to "*/*",
                    "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36"
                ),
                data = mapOf("r" to "https://playeriframe.sbs/", "d" to "cloud.hownetwork.xyz")
            ).text

            val m3u8Url = runCatching { jsonMapper.readValue(response, HowNetworkResponse::class.java).file }.getOrNull()
            if (!m3u8Url.isNullOrBlank()) {
                callback(
                    newExtractorLink(source = "LK21 HowNetwork", name = "HowNetwork HD", url = m3u8Url, type = ExtractorLinkType.M3U8) {
                        this.referer = "$mainUrl/"
                        this.quality = Qualities.Unknown.value
                        this.headers = mapOf("Origin" to mainUrl, "Referer" to "$mainUrl/")
                    }
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}

// =========================================================================
// EXTRACTOR 5: CAST HD
// =========================================================================
open class CastExtractor : ExtractorApi() {
    override var name    = "CAST HD"
    override var mainUrl = "https://weneverbeenfree.com"
    override val requiresReferer = false

    companion object {
        private const val DEBUG_TAG = "LAYARKACA_DEBUG"
        private const val CAST_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36"
        private const val CAST_MEDIA_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    }

    private fun re(t: Long, e: Int): Long = ((t shl e) or (t ushr (32 - e))) and 0xFFFFFFFFL
    private fun ht(t: Long, e: Long): Long = (t * e) and 0xFFFFFFFFL

    private fun ye(t: LongArray) {
        t[0] = (t[0] + t[1]) and 0xFFFFFFFFL
        t[3] = re(t[3] xor t[0], 16)
        t[2] = (t[2] + t[3]) and 0xFFFFFFFFL
        t[1] = re(t[1] xor t[2], 12)
        t[0] = (t[0] + t[1]) and 0xFFFFFFFFL
        t[3] = re(t[3] xor t[0], 8)
        t[2] = (t[2] + t[3]) and 0xFFFFFFFFL
        t[1] = re(t[1] xor t[2], 7)
    }

    private fun gr(t: ByteArray): LongArray {
        val e = longArrayOf(1779033703L, 3144134277L, 1013904242L, 2773480762L)
        for (i in t.indices) {
            e[0] = (e[0] + (t[i].toLong() and 0xFFL)) and 0xFFFFFFFFL
            e[0] = re(e[0], 7)
            ye(e)
        }
        for (i in 0 until 8) { ye(e) }
        val r = LongArray(512)
        for (i in 0 until 512) {
            ye(e)
            r[i] = (e[0] xor e[2]) and 0xFFFFFFFFL
        }
        for (i in 0 until 2) {
            for (s in 0 until 512) {
                val a = (r[s] and 511L).toInt()
                var c = (r[s] + r[a]) and 0xFFFFFFFFL
                c = re(c, 13)
                c = (c xor ht(r[(s + 1) and 511], 2654435761L)) and 0xFFFFFFFFL
                r[s] = c
                e[0] = (e[0] xor c) and 0xFFFFFFFFL
                ye(e)
            }
        }
        val n = LongArray(8)
        for (i in 0 until 8) {
            ye(e)
            var sVal = e[0]
            val a = i * 64
            for (c in 0 until 64) {
                val d = r[a + c]
                sVal = (sVal + d) and 0xFFFFFFFFL
                sVal = re(sVal, 5)
                sVal = (sVal xor ht(d, 2246822519L)) and 0xFFFFFFFFL
            }
            n[i] = (sVal xor e[2]) and 0xFFFFFFFFL
        }
        return n
    }

    private fun wr(t: LongArray): Int {
        var e = 0
        for (n in t) {
            val nM = n and 0xFFFFFFFFL
            if (nM == 0L) { e += 32; continue }
            return e + java.lang.Integer.numberOfLeadingZeros(nM.toInt())
        }
        return e
    }

    private fun solvePow(powToken: String?, powNonce: String?, difficulty: Int): String? {
        if (difficulty <= 0) return "0"
        val keys = listOfNotNull(powNonce, powToken)
        for (baseKey in keys) {
            val prefix = "$baseKey:"
            var solution = 0L
            val startTime = System.currentTimeMillis()
            while (true) {
                val candidate = "$prefix$solution"
                if (wr(gr(candidate.toByteArray(Charsets.UTF_8))) >= difficulty) {
                    return solution.toString()
                }
                solution++
                if (solution % 2048 == 0L && (System.currentTimeMillis() - startTime) > 15000L) {
                    break
                }
            }
        }
        return null
    }

    private fun b64url(b: ByteArray): String =
        Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    private fun b64urlDecode(s: String): ByteArray {
        var std = s.replace("-", "+").replace("_", "/")
        val pad = 4 - (std.length % 4)
        if (pad != 4) std += "=".repeat(pad)
        return Base64.decode(std, Base64.DEFAULT)
    }

    private fun derToRaw(der: ByteArray): ByteArray {
        var idx = 2
        val rLen = der[idx + 1].toInt()
        val rOff = idx + 2
        idx += 2 + rLen
        val sLen = der[idx + 1].toInt()
        val sOff = idx + 2
        val rStr = der.copyOfRange(rOff, rOff + rLen).dropWhile { it == 0.toByte() }.toByteArray()
        val sStr = der.copyOfRange(sOff, sOff + sLen).dropWhile { it == 0.toByte() }.toByteArray()
        val raw = ByteArray(64) { 0 }
        System.arraycopy(rStr, 0, raw, 32 - rStr.size, rStr.size)
        System.arraycopy(sStr, 0, raw, 64 - sStr.size, sStr.size)
        return raw
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val playerUri = try { URI(url) } catch (e: Exception) {
            Log.e(DEBUG_TAG, "extractor=Cast invalidPlayerUrl url=$url", e)
            return
        }
        val playerOrigin = if (!playerUri.scheme.isNullOrBlank() && !playerUri.host.isNullOrBlank()) {
            "${playerUri.scheme}://${playerUri.host}" + if (playerUri.port > 0) ":${playerUri.port}" else ""
        } else return
        val videoId = playerUri.path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: return
        val refererUri = runCatching { referer?.let { URI(it) } }.getOrNull()
        val isVideonodeEmbed = refererUri?.host?.let {
            it.equals("videonode.de", ignoreCase = true) || it.endsWith(".videonode.de", ignoreCase = true)
        } == true ||
            playerUri.host.equals("gn1r5n.org", ignoreCase = true) ||
            playerUri.host?.endsWith(".gn1r5n.org", ignoreCase = true) == true ||
            playerUri.host.equals("mfw09.org", ignoreCase = true) ||
            playerUri.host?.endsWith(".mfw09.org", ignoreCase = true) == true

        val embedOrigin = if (isVideonodeEmbed) "videonode.de" else "playeriframe.sbs"
        val embedReferer = if (isVideonodeEmbed) "https://videonode.de/" else "https://playeriframe.sbs/"

        val commonHeaders = mapOf(
            "User-Agent"       to CAST_UA,
            "Origin"           to playerOrigin,
            "Referer"          to url,
            "X-Embed-Origin"   to embedOrigin,
            "X-Embed-Parent"   to url,
            "X-Embed-Referer"  to embedReferer
        )

        try {
            app.get("$playerOrigin/api/videos/$videoId/embed/details", headers = commonHeaders)
            app.get("$playerOrigin/api/videos/$videoId/embed/settings", headers = commonHeaders)

            val chalRes = app.post("$playerOrigin/api/videos/access/challenge", headers = commonHeaders)
            val chalJson = jsonMapper.readValue(chalRes.text, CastChalResp::class.java)
            val nonce = chalJson.nonce ?: return
            val cid = chalJson.challenge_id ?: return

            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"))
            val kp = kpg.generateKeyPair()

            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initSign(kp.private)
            sig.update(nonce.toByteArray(Charsets.UTF_8))
            val rawSignature = derToRaw(sig.sign())

            val pub = kp.public as ECPublicKey
            var xBytes = pub.w.affineX.toByteArray()
            var yBytes = pub.w.affineY.toByteArray()
            if (xBytes.size > 32) xBytes = xBytes.copyOfRange(xBytes.size - 32, xBytes.size)
            if (yBytes.size > 32) yBytes = yBytes.copyOfRange(yBytes.size - 32, yBytes.size)
            if (xBytes.size < 32) xBytes = ByteArray(32 - xBytes.size) { 0 } + xBytes
            if (yBytes.size < 32) yBytes = ByteArray(32 - yBytes.size) { 0 } + yBytes

            val attestPayload = mapOf(
                "viewer_id" to "", "device_id" to "", "challenge_id" to cid, "nonce" to nonce,
                "signature" to b64url(rawSignature),
                "public_key" to mapOf(
                    "crv" to "P-256", "ext" to true, "key_ops" to listOf("verify"), "kty" to "EC",
                    "x" to b64url(xBytes), "y" to b64url(yBytes)
                ),
                "client" to mapOf("user_agent" to commonHeaders["User-Agent"]!!),
                "attributes" to mapOf("entropy" to "high")
            )

            val attestRes = app.post("$playerOrigin/api/videos/access/attest", headers = commonHeaders, json = attestPayload)
            val attestJson = jsonMapper.readValue(attestRes.text, CastAttestResp::class.java)
            val sViewerId = attestJson.viewer_id ?: return
            val sDeviceId = attestJson.device_id ?: return
            val token = attestJson.token ?: return

            val fingerprintObj = mapOf("token" to token, "viewer_id" to sViewerId, "device_id" to sDeviceId, "confidence" to 0.9)
            val captchaRes = app.post("$playerOrigin/api/videos/$videoId/embed/captcha", headers = commonHeaders, json = mapOf("fingerprint" to fingerprintObj))
            val captchaJson = jsonMapper.readValue(captchaRes.text, CastCaptchaResp::class.java)
            val powToken = captchaJson.pow_token ?: return
            val solution = solvePow(powToken, captchaJson.pow_nonce, captchaJson.pow_difficulty ?: 8) ?: return

            val verifyRes = app.post(
                "$playerOrigin/api/videos/$videoId/embed/captcha/verify",
                headers = commonHeaders,
                json = mapOf("pow_token" to powToken, "solution" to solution, "fingerprint" to fingerprintObj)
            )
            val verifyJson = jsonMapper.readValue(verifyRes.text, CastVerifyResp::class.java)
            val finalCaptchaToken = verifyJson.captcha_token ?: verifyJson.token ?: return

            val playbackHeaders = commonHeaders.toMutableMap().apply {
                put("x-captcha-token", finalCaptchaToken)
                put("Cookie", "byse_viewer_id=$sViewerId; byse_device_id=$sDeviceId")
            }

            val pbRes = app.post("$playerOrigin/api/videos/$videoId/embed/playback", headers = playbackHeaders, json = mapOf("fingerprint" to fingerprintObj))
            val pbResp = jsonMapper.readValue(pbRes.text, CastPbResp::class.java)?.playback ?: return
            val iv = b64urlDecode(pbResp.iv ?: return)
            val payload = b64urlDecode(pbResp.payload ?: return)
            val keyParts = pbResp.key_parts ?: return

            val keysToTest = mutableListOf<ByteArray>()
            val chunks16 = mutableListOf<ByteArray>()
            for (p in keyParts) {
                if (p.length == 32) keysToTest.add(p.toByteArray(Charsets.UTF_8))
                try {
                    val dec = b64urlDecode(p)
                    if (dec.size == 32) keysToTest.add(dec)
                    else if (dec.size == 16) chunks16.add(dec)
                } catch (_: Exception) {}
            }
            for (i in chunks16.indices) {
                for (j in chunks16.indices) {
                    if (i != j) keysToTest.add(chunks16[i] + chunks16[j])
                }
            }

            var castSources: List<CastSource> = emptyList()
            for (keyBytes in keysToTest) {
                try {
                    val aes = Cipher.getInstance("AES/GCM/NoPadding")
                    aes.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
                    val decrypted = String(aes.doFinal(payload), Charsets.UTF_8)
                    val validSources = jsonMapper.readValue(decrypted, CastDecrypted::class.java)
                        ?.sources?.filter { !it.url.isNullOrBlank() }?.distinctBy { it.url }.orEmpty()
                    if (validSources.isNotEmpty()) {
                        castSources = validSources
                        break
                    }
                } catch (_: Exception) {}
            }

            if (castSources.isNotEmpty()) {
                val mediaHeaders = mapOf("Referer" to "$playerOrigin/", "User-Agent" to CAST_MEDIA_UA)
                val collectedVariants = mutableListOf<Pair<String, String>>()

                castSources.forEach { src ->
                    val srcUrl = src.url?.takeIf { it.isNotBlank() } ?: return@forEach
                    val srcLabel = src.label?.takeIf { it.isNotBlank() } ?: "HD"
                    val normalVariants = mutableListOf<Pair<String, String>>()

                    try {
                        val masterRes = app.get(srcUrl, headers = mediaHeaders)
                        val masterText = masterRes.text
                        val lines = masterText.lines().map { it.trim() }
                        if (masterRes.code in 200..299 && masterText.trimStart().startsWith("#EXTM3U")) {
                            lines.forEachIndexed { index, line ->
                                if (!line.startsWith("#EXT-X-STREAM-INF:")) return@forEachIndexed
                                val childUri = lines.drop(index + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: return@forEachIndexed
                                val absoluteChild = runCatching { URI(srcUrl).resolve(childUri).toString() }.getOrNull() ?: return@forEachIndexed
                                val height = Regex("RESOLUTION=\\d+x(\\d+)").find(line)?.groupValues?.getOrNull(1)
                                normalVariants.add(absoluteChild to (height?.let { "${it}p" } ?: srcLabel))
                            }
                        }
                    } catch (_: Exception) {}

                    if (normalVariants.isNotEmpty()) collectedVariants.addAll(normalVariants)
                    else collectedVariants.add(srcUrl to srcLabel)
                }

                collectedVariants
                    .distinctBy { it.first }
                    .sortedByDescending { castLabelToQuality(it.second) }
                    .forEach { (mediaUrl, variantLabel) ->
                        callback(
                            newExtractorLink(source = "CAST HD", name = "CAST $variantLabel", url = mediaUrl, type = ExtractorLinkType.M3U8) {
                                this.referer = "$playerOrigin/"
                                this.quality = castLabelToQuality(variantLabel)
                                this.headers = mediaHeaders
                            }
                        )
                    }
            }
        } catch (e: Exception) {
            Log.e(DEBUG_TAG, "extractor=Cast failed player=$url", e)
        }
    }

    private fun castLabelToQuality(label: String): Int = when {
        label.contains("2160") || label.contains("4k", ignoreCase = true) -> Qualities.P2160.value
        label.contains("1440") -> Qualities.P1440.value
        label.contains("1080") -> Qualities.P1080.value
        label.contains("720")  -> Qualities.P720.value
        label.contains("480")  -> Qualities.P480.value
        label.contains("360")  -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }
}
