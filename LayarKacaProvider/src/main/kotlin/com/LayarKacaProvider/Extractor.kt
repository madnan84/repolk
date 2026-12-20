package com.LayarKacaProvider

import android.util.Base64
import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONArray
import org.json.JSONObject
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.annotation.JsonProperty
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
import java.security.spec.ECGenParameterSpec
import java.security.interfaces.ECPublicKey
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

private val jsonMapper: ObjectMapper = jacksonObjectMapper()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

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
    @JsonProperty("fristDatas") val firstDatas: List<HydraxFirstData>? = null
)

data class HydraxFirstData(
    @JsonProperty("res_id") val resId: Int? = null,
    @JsonProperty("size") val size: Long? = null,
    @JsonProperty("codec") val codec: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("partSize") val partSize: Long? = null
)

data class HydraxSource(
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("res_id") val resId: Int? = null,
    @JsonProperty("codec") val codec: String? = null,
    @JsonProperty("path") val path: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("size") val size: Long? = null,
    @JsonProperty("status") val status: Boolean? = null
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

object HydraxProxy {
    var port: Int = 0
    @Volatile private var isRunning = false
    private var serverSocket: ServerSocket? = null

    private data class PartMap(
        val partSizes: List<Long>,
        val cumulativeStarts: List<Long>,
        val virtualTotalSize: Long,
        val isPartial: Boolean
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

    private fun discoverPartMap(
        realUrl: String,
        expectedVirtualSize: Long?,
        sourceId: String
    ): PartMap? {
        val sizes = mutableListOf<Long>()
        var total = 0L

        for (partIndex in 0 until MAX_DISCOVERY_PARTS) {
            val probe = Request.Builder()
                .url(physicalPartUrl(realUrl, partIndex))
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                .header("Referer", "https://abyssplayer.com/")
                .header("Origin", "https://abyssplayer.com")
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=0-0")
                .build()

            val partSize = try {
                proxyClient.newCall(probe).execute().use { probeResponse ->
                    if (probeResponse.code !in 200..299) {
                        if (sizes.isNotEmpty() && probeResponse.code in setOf(404, 416)) {
                            Log.w(
                                "HydraxProxy",
                                "sourceMapSingleChunkFallback sourceId=$sourceId part=$partIndex " +
                                    "status=${probeResponse.code} mappedBytes=$total expected=${expectedVirtualSize ?: total}"
                            )
                            return@use null
                        }
                        Log.e(
                            "HydraxProxy",
                            "sourceMapFailed sourceId=$sourceId part=$partIndex " +
                                "status=${probeResponse.code}"
                        )
                        return null
                    } else {
                        val physicalRange = probeResponse.header("Content-Range").orEmpty()
                        Regex("(?i)^bytes\\s+\\d+-\\d+/(\\d+)$")
                            .find(physicalRange)?.groupValues?.getOrNull(1)?.toLongOrNull()
                            ?: if (probeResponse.code == 200) {
                                probeResponse.header("Content-Length")?.toLongOrNull()
                            } else {
                                null
                            }
                    }
                }
            } catch (e: Exception) {
                Log.e(
                    "HydraxProxy",
                    "sourceMapFailed sourceId=$sourceId part=$partIndex " +
                        "error=${e.javaClass.simpleName}"
                )
                return null
            }

            if (partSize == null) {
                if (sizes.isNotEmpty()) break
                Log.e("HydraxProxy", "sourceMapFailed sourceId=$sourceId reason=part_size_missing")
                return null
            }
            if (partSize <= 0L) {
                Log.e("HydraxProxy", "sourceMapFailed sourceId=$sourceId reason=invalid_part_size")
                return null
            }

            sizes.add(partSize)
            total += partSize

            if (expectedVirtualSize != null) {
                when {
                    total == expectedVirtualSize -> break
                    total > expectedVirtualSize -> {
                        Log.e(
                            "HydraxProxy",
                            "sourceMapFailed sourceId=$sourceId reason=parts_exceed_metadata " +
                                "sum=$total expected=$expectedVirtualSize"
                        )
                        return null
                    }
                }
            }
        }

        if (sizes.isEmpty()) return null
        if (expectedVirtualSize != null && total != expectedVirtualSize) {
            Log.w(
                "HydraxProxy",
                "sourceMapPartial sourceId=$sourceId reason=metadata_not_reached " +
                    "sum=$total expected=$expectedVirtualSize parts=${sizes.size}"
            )
        }

        val virtualTotal = expectedVirtualSize ?: total
        val starts = ArrayList<Long>(sizes.size)
        var cumulative = 0L
        sizes.forEach { size ->
            starts.add(cumulative)
            cumulative += size
        }
        val isPartial = expectedVirtualSize != null && total < expectedVirtualSize
        val map = PartMap(sizes.toList(), starts, virtualTotal, isPartial)
        Log.i(
            "HydraxProxy",
            "sourceMap sourceId=$sourceId virtualTotal=${map.virtualTotalSize} " +
                "partCount=${map.partSizes.size} partSizes=${map.partSizes}"
        )
        return map
    }

    private fun getPartMap(
        realUrl: String,
        expectedVirtualSize: Long?,
        sourceId: String
    ): PartMap? {
        val cacheKey = "$sourceId:${expectedVirtualSize ?: -1L}:$realUrl"
        partMapCache[cacheKey]?.let { return it }
        return synchronized(partMapCache) {
            partMapCache[cacheKey] ?: discoverPartMap(
                realUrl,
                expectedVirtualSize,
                sourceId
            )?.also { partMapCache[cacheKey] = it }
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
        Log.i("HydraxProxy", "H3_DYNAMIC_MULTIPART_BUILD=20261220_CAST4K_V4")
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

            val partMap = getPartMap(realUrl, expectedVirtualSize, sourceId)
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

            val partIndex = partMap.cumulativeStarts.indices.firstOrNull { index ->
                val start = partMap.cumulativeStarts[index]
                reqStart >= start && reqStart < start + partMap.partSizes[index]
            }
            if (partIndex == null) {
                val mappedEnd = partMap.cumulativeStarts.last() + partMap.partSizes.last()
                Log.w(
                    "HydraxProxy",
                    "[$clientId] partialSeek416 sourceId=$sourceId isPartial=${partMap.isPartial} " +
                        "reqStart=$reqStart mappedEnd=$mappedEnd virtualTotal=${partMap.virtualTotalSize}"
                )
                writeRangeNotSatisfiable(output, partMap.virtualTotalSize)
                return
            }

            val partStart = partMap.cumulativeStarts[partIndex]
            val partSize = partMap.partSizes[partIndex]
            val localOffset = reqStart - partStart
            val requestedLocalEnd = reqEnd?.minus(partStart)
            val localEnd = minOf(partSize - 1L, requestedLocalEnd ?: (partSize - 1L))

            val targetUrl = physicalPartUrl(realUrl, partIndex)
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
            val contentRange = response.header("Content-Range") ?: "Kosong"
            var translatedContentRange: String? = null

            if (code == 206 && contentRange != "Kosong") {
                val match = Regex("(?i)^bytes\\s+(\\d+)-(\\d+)/(\\d+)$").find(contentRange)
                val physicalStart = match?.groupValues?.getOrNull(1)?.toLongOrNull()
                val physicalEnd = match?.groupValues?.getOrNull(2)?.toLongOrNull()
                if (physicalStart != null && physicalEnd != null) {
                    val globalStart = partStart + physicalStart
                    val globalEnd = partStart + physicalEnd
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

            val decryptedBytes = cipher.doFinal(mediaStr.toByteArray(Charsets.ISO_8859_1))
            val mediaJson = jsonMapper.readValue(String(decryptedBytes, Charsets.UTF_8), HydraxMedia::class.java)

            val mp4 = mediaJson.mp4
            val mp4Sources = mp4?.sources.orEmpty()
            val firstDatas = mp4?.firstDatas.orEmpty()
            val firstDataByRes = firstDatas.mapNotNull { fd -> fd.resId?.let { it to fd } }.toMap()

            var emittedCount = 0

            mp4Sources.forEach { src ->
                if (src.status == false) return@forEach
                val label = src.label ?: "Unknown"
                val path = src.path.orEmpty()
                val baseUrl = src.url.orEmpty()
                val fd = src.resId?.let { firstDataByRes[it] }

                val resolvedSrcUrl = when {
                    path.isNotEmpty() && baseUrl.isNotEmpty() ->
                        if (path.startsWith("http")) path else "${baseUrl.trimEnd('/')}/${path.trimStart('/')}"
                    path.startsWith("http") -> path
                    baseUrl.startsWith("http") -> baseUrl
                    !fd?.url.isNullOrBlank() -> fd!!.url!!
                    else -> ""
                }
                if (resolvedSrcUrl.isNotEmpty()) {
                    val srcUrl = resolvedSrcUrl
                    val filename = try {
                        URI(srcUrl).path.substringAfterLast("/")
                    } catch (_: Exception) {
                        path.substringAfterLast("/")
                    }.ifBlank { "media.mp4" }
                    val fnHash = MessageDigest.getInstance("MD5").digest(filename.toByteArray(Charsets.UTF_8))
                    val fnKeyHex = fnHash.joinToString("") { "%02x".format(it) }
                    val sourceId = HydraxProxy.sourceId(srcUrl)

                    HydraxProxy.start()

                    val encodedUrl = Base64.encodeToString(srcUrl.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP)
                    val totalSize = src.size ?: fd?.size
                    val sizeParam = totalSize?.takeIf { it > 0L }?.toString().orEmpty()
                    val localProxyUrl =
                        "http://127.0.0.1:${HydraxProxy.port}/?url=$encodedUrl" +
                            "&key=$fnKeyHex&size=$sizeParam&sid=$sourceId"
                    Log.i(
                        "HydraxProxy",
                        "H3_SOURCE_REGISTER label=$label codec=${src.codec ?: fd?.codec ?: ""} " +
                            "virtualTotal=${totalSize ?: "UNKNOWN"} sourceId=$sourceId"
                    )

                    val isFdSource = srcUrl.substringBefore("?").endsWith(".fd", ignoreCase = true) ||
                        path.substringBefore("?").endsWith(".fd", ignoreCase = true)
                    val displayName = if (isFdSource) "$name (Limited Seek)" else name

                    emittedCount++
                    callback(
                        newExtractorLink(
                            source = name,
                            name = displayName,
                            url = localProxyUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = pageRef
                            this.quality = labelToQuality(label)
                        }
                    )
                }
            }

            if (emittedCount == 0 && firstDatas.isNotEmpty()) {
                firstDatas.forEachIndexed { idx, fd ->
                    val fdUrl = fd.url?.takeIf { it.startsWith("http") } ?: return@forEachIndexed
                    val filename = try { URI(fdUrl).path.substringAfterLast("/") } catch (_: Exception) { "fd_$idx.mp4" }
                        .ifBlank { "fd_$idx.mp4" }
                    val fnHash = MessageDigest.getInstance("MD5").digest(filename.toByteArray(Charsets.UTF_8))
                    val fnKeyHex = fnHash.joinToString("") { "%02x".format(it) }
                    val sourceId = HydraxProxy.sourceId(fdUrl)

                    HydraxProxy.start()

                    val encodedUrl = Base64.encodeToString(fdUrl.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP)
                    val sizeParam = fd.size?.takeIf { it > 0L }?.toString().orEmpty()
                    val localProxyUrl =
                        "http://127.0.0.1:${HydraxProxy.port}/?url=$encodedUrl" +
                            "&key=$fnKeyHex&size=$sizeParam&sid=$sourceId"
                    callback(
                        newExtractorLink(
                            source = name,
                            name = "$name (Limited Seek)",
                            url = localProxyUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = pageRef
                            this.quality = Qualities.Unknown.value
                        }
                    )
                }
            }
            // Tambahkan sumber HYDRAX (dari LK21.kt) tanpa mengganggu/menimpa sumber Abyss
            runCatching {
                extractHydraxViaApi("$mainUrl/?v=$slug", pageRef, subtitleCallback, callback)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }


    private fun sanitizeAbyssPayload(enc: String): String? {
        return try {
            val rawBytes = Base64.decode(enc, Base64.DEFAULT)
            val rawJsonStr = String(rawBytes, Charsets.ISO_8859_1)
            val json = JSONObject(rawJsonStr)
            val userId = json.optString("user_id")
            val slug = json.optString("slug")
            val md5Id = json.optString("md5_id")
            val mediaStr = json.optString("media")
            if (userId.isBlank() || slug.isBlank() || md5Id.isBlank() || mediaStr.isBlank()) return null

            val keyStr = "$userId:$slug:$md5Id"
            val md5 = MessageDigest.getInstance("MD5").digest(keyStr.toByteArray(Charsets.UTF_8))
            val md5Hex = md5.joinToString("") { "%02x".format(it) }
            val keyBytes = md5Hex.toByteArray(Charsets.UTF_8)
            val ivBytes = keyBytes.copyOfRange(0, 16)

            val mediaBytes = ByteArray(mediaStr.length) { mediaStr[it].code.toByte() }
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val keySpec = SecretKeySpec(keyBytes, "AES")
            val ivSpec = IvParameterSpec(ivBytes)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec)
            val decryptedJsonStr = String(cipher.doFinal(mediaBytes), Charsets.UTF_8)

            val mediaObj = JSONObject(decryptedJsonStr)
            val mp4 = mediaObj.optJSONObject("mp4") ?: return null
            val sources = mp4.optJSONArray("sources") ?: return null
            val newSources = JSONArray()
            for (i in 0 until sources.length()) {
                val src = sources.optJSONObject(i) ?: continue
                if (src.has("sub") && src.optString("sub").isNotBlank()) {
                    newSources.put(src)
                }
            }
            mp4.put("sources", newSources)

            val newMediaStr = mediaObj.toString()
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec)
            val reEncryptedBytes = cipher.doFinal(newMediaStr.toByteArray(Charsets.UTF_8))
            val reEncryptedBin = StringBuilder(reEncryptedBytes.size)
            for (b in reEncryptedBytes) {
                reEncryptedBin.append((b.toInt() and 0xFF).toChar())
            }
            json.put("media", reEncryptedBin.toString())
            val finalJsonBytes = json.toString().toByteArray(Charsets.ISO_8859_1)
            Base64.encodeToString(finalJsonBytes, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun extractAbyssSubtitles(enc: String, subtitleCallback: (SubtitleFile) -> Unit) {
        try {
            val rawBytes = Base64.decode(enc, Base64.DEFAULT)
            val rawJsonStr = String(rawBytes, Charsets.ISO_8859_1)
            val json = JSONObject(rawJsonStr)
            val md5Id = json.optString("md5_id")
            if (md5Id.isBlank()) return

            val subs = json.optJSONObject("config")?.optJSONArray("subtitles") ?: return
            for (i in 0 until subs.length()) {
                val subObj = subs.optJSONObject(i) ?: continue
                val subSlug = subObj.optString("slug")
                if (subSlug.isBlank()) continue
                val subType = subObj.optString("type", "srt").ifBlank { "srt" }
                val rawLang = subObj.optString("lang", "id").ifBlank { "id" }
                val langLabel = when (rawLang.lowercase()) {
                    "id", "ind", "indonesian", "indonesia" -> "Indonesian"
                    "en", "eng", "english" -> "English"
                    "ms", "may", "malay" -> "Malay"
                    else -> rawLang
                }
                val subUrl = "https://cdn.iamcdn.net/subtitle/$md5Id/$subSlug.$subType"
                subtitleCallback(com.lagradost.cloudstream3.newSubtitleFile(langLabel, subUrl))
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun extractHydraxViaApi(
        embedUrl: String,
        playerUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val areq = app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Referer" to playerUrl
                )
            ).text

            val enc = Regex("""const\s+datas\s*=\s*"([^"]*)"""").find(areq)?.groupValues?.getOrNull(1)
                ?: Regex("""datas\s*=\s*"([^"]+)"""").find(areq)?.groupValues?.getOrNull(1)
                ?: return false

            extractAbyssSubtitles(enc, subtitleCallback)

            val jsonPayload = JSONObject().put("text", enc).toString()
            var decRes = app.post(
                "https://enc-dec.app/api/dec-abyss",
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                    "Content-Type" to "application/json",
                    "Origin" to "https://playhydrax.com",
                    "Referer" to "https://playhydrax.com/"
                ),
                json = JsonAsString(jsonPayload)
            ).text

            var decJson = JSONObject(decRes)
            var result = decJson.optJSONObject("result")
            if (result == null || decJson.optInt("status") != 200) {
                val sanitizedEnc = sanitizeAbyssPayload(enc)
                if (sanitizedEnc != null) {
                    val sanitizedPayload = JSONObject().put("text", sanitizedEnc).toString()
                    decRes = app.post(
                        "https://enc-dec.app/api/dec-abyss",
                        headers = mapOf(
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
                            "Content-Type" to "application/json",
                            "Origin" to "https://playhydrax.com",
                            "Referer" to "https://playhydrax.com/"
                        ),
                        json = JsonAsString(sanitizedPayload)
                    ).text
                    decJson = JSONObject(decRes)
                    result = decJson.optJSONObject("result")
                }
            }

            if (result == null) return false
            val sources = result.optJSONArray("sources") ?: return false

            val parsedSources = mutableListOf<Pair<ExtractorLink, Int>>()
            for (i in 0 until sources.length()) {
                val srcObj = sources.optJSONObject(i) ?: continue
                if (!srcObj.optBoolean("status", true)) continue
                val srcUrl = srcObj.optString("url")
                if (srcUrl.isBlank() || !srcUrl.startsWith("http")) continue
                val type = srcObj.optString("type")
                val q = labelToQuality(type)
                val isFd = srcUrl.substringBefore("?").endsWith(".fd", ignoreCase = true)
                val linkName = if (isFd) "HYDRAX (Limited Seek)" else "HYDRAX"
                val link = newExtractorLink(
                    "HYDRAX",
                    linkName,
                    srcUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = q
                    this.referer = "$mainUrl/"
                    this.headers = mapOf("Referer" to "$mainUrl/")
                }
                parsedSources.add(Pair(link, q))
            }

            var found = false
            parsedSources.sortedByDescending { it.second }.forEach { (link, _) ->
                callback(link)
                found = true
            }
            found
        } catch (_: Exception) {
            false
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
        else -> Qualities.Unknown.value
    }
}

open class Lk21TurboExtractor : ExtractorApi() {
    override var name    = "LK21 TurboVIP"
    override var mainUrl = "https://turbovidhls.com"
    override val requiresReferer = false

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
            val html = app.get(playerUrl).text
            val m3u8Url = Regex("""data-hash="([^"]+)"""").find(html)?.groupValues?.get(1)
                ?: Regex("""urlPlay\s*=\s*'([^']+)'""").find(html)?.groupValues?.get(1)
                ?: return
            val type = if (m3u8Url.substringBefore("?").endsWith(".mp4", true)) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
            callback(newExtractorLink(name, "TurboVIP HD", m3u8Url, type) { this.quality = Qualities.Unknown.value })
        } catch (_: Exception) {}
    }
}

open class PlayCdnP2PExtractor : ExtractorApi() {
    override var name = "LK21 PlayCDN P2P"
    override var mainUrl = "https://playcdn.de"
    override val requiresReferer = false

    private class SessionCookieJar : CookieJar {
        private val cookies = mutableListOf<Cookie>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            synchronized(this.cookies) {
                cookies.forEach { incoming ->
                    this.cookies.removeAll { it.name == incoming.name && it.domain == incoming.domain && it.path == incoming.path }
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

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val client = app.baseClient.newBuilder().cookieJar(SessionCookieJar()).followRedirects(true).build()
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36").build()
            val playerUrl = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                resp.body.string()
                resp.request.url.toString()
            }
            val uri = URI(playerUrl)
            val origin = "${uri.scheme}://${uri.host}" + if (uri.port > 0) ":${uri.port}" else ""
            val slug = uri.path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: return
            val verifyReq = Request.Builder().url("$origin/verify/$slug").header("Referer", playerUrl).build()
            val verify = client.newCall(verifyReq).execute().use { resp ->
                if (!resp.isSuccessful) return
                jsonMapper.readValue(resp.body.string(), PlayCdnVerifyResponse::class.java)
            }
            if (!verify.status.equals("success", true)) return
            val mediaUrl = verify.fileUrl?.takeIf { it.startsWith("http") } ?: return
            val type = if (mediaUrl.substringBefore("?").endsWith(".mp4", true)) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
            callback(newExtractorLink(name, "PlayCDN P2P", mediaUrl, type) { this.quality = Qualities.Unknown.value })
        } catch (_: Exception) {}
    }
}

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
            val response = app.post("$mainUrl/api2.php?id=$id", data = mapOf("r" to "https://playeriframe.sbs/", "d" to "cloud.hownetwork.xyz")).text
            val m3u8Url = runCatching { jsonMapper.readValue(response, HowNetworkResponse::class.java).file }.getOrNull()
            if (!m3u8Url.isNullOrBlank()) {
                callback(newExtractorLink(name, "HowNetwork HD", m3u8Url, ExtractorLinkType.M3U8) { this.referer = "$mainUrl/" })
            }
        } catch (_: Exception) {}
    }
}

open class CastExtractor : ExtractorApi() {
    override var name    = "CAST HD"
    override var mainUrl = "https://weneverbeenfree.com"
    override val requiresReferer = false

    companion object {
        private const val DEBUG_TAG = "LAYARKACA_DEBUG"
        private const val CAST_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36"
        private const val CAST_MEDIA_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    }

    private fun re(t: Long, e: Int): Long = ((t shl e) or (t ushr (32 - e))) and 0xFFFFFFFFL
    private fun ht(t: Long, e: Long): Long = (t * e) and 0xFFFFFFFFL
    private fun ye(t: LongArray) {
        t[0] = (t[0] + t[1]) and 0xFFFFFFFFL; t[3] = re(t[3] xor t[0], 16)
        t[2] = (t[2] + t[3]) and 0xFFFFFFFFL; t[1] = re(t[1] xor t[2], 12)
        t[0] = (t[0] + t[1]) and 0xFFFFFFFFL; t[3] = re(t[3] xor t[0], 8)
        t[2] = (t[2] + t[3]) and 0xFFFFFFFFL; t[1] = re(t[1] xor t[2], 7)
    }
    private fun gr(t: ByteArray): LongArray {
        val e = longArrayOf(1779033703L, 3144134277L, 1013904242L, 2773480762L)
        for (i in t.indices) { e[0] = (e[0] + (t[i].toLong() and 0xFFL)) and 0xFFFFFFFFL; e[0] = re(e[0], 7); ye(e) }
        repeat(8) { ye(e) }
        val r = LongArray(512) { ye(e); (e[0] xor e[2]) and 0xFFFFFFFFL }
        repeat(2) {
            for (s in 0 until 512) {
                val a = (r[s] and 511L).toInt()
                val c = (re((r[s] + r[a]) and 0xFFFFFFFFL, 13) xor ht(r[(s + 1) and 511], 2654435761L)) and 0xFFFFFFFFL
                r[s] = c; e[0] = (e[0] xor c) and 0xFFFFFFFFL; ye(e)
            }
        }
        return LongArray(8) { i ->
            ye(e); var sVal = e[0]; val a = i * 64
            for (c in 0 until 64) { val d = r[a + c]; sVal = (re((sVal + d) and 0xFFFFFFFFL, 5) xor ht(d, 2246822519L)) and 0xFFFFFFFFL }
            (sVal xor e[2]) and 0xFFFFFFFFL
        }
    }
    private fun wr(t: LongArray): Int {
        var e = 0
        for (n in t) { val nM = n and 0xFFFFFFFFL; if (nM == 0L) e += 32 else return e + java.lang.Integer.numberOfLeadingZeros(nM.toInt()) }
        return e
    }
    private fun solvePow(powToken: String?, powNonce: String?, difficulty: Int): String? {
        if (difficulty <= 0) return "0"
        for (baseKey in listOfNotNull(powNonce, powToken)) {
            var solution = 0L; val startTime = System.currentTimeMillis()
            while (true) {
                if (wr(gr("$baseKey:$solution".toByteArray(Charsets.UTF_8))) >= difficulty) return solution.toString()
                solution++
                if (solution % 2048 == 0L && (System.currentTimeMillis() - startTime) > 15000L) break
            }
        }
        return null
    }
    private fun b64url(b: ByteArray): String = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun b64urlDecode(s: String): ByteArray {
        var std = s.replace("-", "+").replace("_", "/")
        val pad = 4 - (std.length % 4)
        if (pad != 4) std += "=".repeat(pad)
        return Base64.decode(std, Base64.DEFAULT)
    }
    private fun derToRaw(der: ByteArray): ByteArray {
        var idx = 2; val rLen = der[idx + 1].toInt(); val rOff = idx + 2; idx += 2 + rLen
        val sLen = der[idx + 1].toInt(); val sOff = idx + 2
        val rStr = der.copyOfRange(rOff, rOff + rLen).dropWhile { it == 0.toByte() }.toByteArray()
        val sStr = der.copyOfRange(sOff, sOff + sLen).dropWhile { it == 0.toByte() }.toByteArray()
        val raw = ByteArray(64) { 0 }
        System.arraycopy(rStr, 0, raw, 32 - rStr.size, rStr.size)
        System.arraycopy(sStr, 0, raw, 64 - sStr.size, sStr.size)
        return raw
    }
    private fun labelToQuality(label: String): Int = when {
        label.contains("2160") || label.contains("4k", true) -> Qualities.P2160.value
        label.contains("1440") -> Qualities.P1440.value
        label.contains("1080") -> Qualities.P1080.value
        label.contains("720")  -> Qualities.P720.value
        label.contains("480")  -> Qualities.P480.value
        label.contains("360")  -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private suspend fun resolveCastDisplayLabel(
        rawLabel: String,
        srcUrl: String,
        mediaHeaders: Map<String, String>
    ): Pair<String, Int> {
        val playlistText = runCatching {
            val res = app.get(srcUrl, headers = mediaHeaders)
            if (res.isSuccessful) res.text else ""
        }.getOrDefault("")

        val detectedHeight = Regex("RESOLUTION=\\d+x(\\d+)")
            .findAll(playlistText)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .maxOrNull()

        val height = detectedHeight ?: when {
            rawLabel.contains("2160") || rawLabel.contains("4k", ignoreCase = true) -> 2160
            rawLabel.contains("1440") -> 1440
            rawLabel.contains("1080") -> 1080
            rawLabel.contains("720") -> 720
            rawLabel.contains("480") -> 480
            rawLabel.contains("360") -> 360
            else -> null
        }

        return if (height != null) {
            "${height}p" to labelToQuality("${height}p")
        } else {
            rawLabel to labelToQuality(rawLabel)
        }
    }

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        val playerUri = try { URI(url) } catch (_: Exception) { return }
        val playerOrigin = "${playerUri.scheme}://${playerUri.host}" + if (playerUri.port > 0) ":${playerUri.port}" else ""
        val videoId = playerUri.path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: return
        val commonHeaders = mapOf("User-Agent" to CAST_UA, "Origin" to playerOrigin, "Referer" to url, "X-Embed-Origin" to "videonode.de", "X-Embed-Parent" to url, "X-Embed-Referer" to "https://videonode.de/")
        try {
            app.get("$playerOrigin/api/videos/$videoId/embed/details", headers = commonHeaders)
            app.get("$playerOrigin/api/videos/$videoId/embed/settings", headers = commonHeaders)
            val chalJson = jsonMapper.readValue(app.post("$playerOrigin/api/videos/access/challenge", headers = commonHeaders).text, CastChalResp::class.java)
            val nonce = chalJson.nonce ?: return; val cid = chalJson.challenge_id ?: return
            val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val rawSig = derToRaw(Signature.getInstance("SHA256withECDSA").apply { initSign(kp.private); update(nonce.toByteArray(Charsets.UTF_8)) }.sign())
            val pub = kp.public as ECPublicKey
            val xBytes = pub.w.affineX.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
            val yBytes = pub.w.affineY.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
            val attestJson = jsonMapper.readValue(app.post("$playerOrigin/api/videos/access/attest", headers = commonHeaders, json = mapOf("viewer_id" to "", "device_id" to "", "challenge_id" to cid, "nonce" to nonce, "signature" to b64url(rawSig), "public_key" to mapOf("crv" to "P-256", "ext" to true, "key_ops" to listOf("verify"), "kty" to "EC", "x" to b64url(xBytes), "y" to b64url(yBytes)), "client" to mapOf("user_agent" to CAST_UA), "attributes" to mapOf("entropy" to "high"))).text, CastAttestResp::class.java)
            val fp = mapOf("token" to (attestJson.token ?: return), "viewer_id" to (attestJson.viewer_id ?: return), "device_id" to (attestJson.device_id ?: return), "confidence" to 0.9)
            val capJson = jsonMapper.readValue(app.post("$playerOrigin/api/videos/$videoId/embed/captcha", headers = commonHeaders, json = mapOf("fingerprint" to fp)).text, CastCaptchaResp::class.java)
            val powToken = capJson.pow_token ?: return
            val sol = solvePow(powToken, capJson.pow_nonce, capJson.pow_difficulty ?: 8) ?: return
            val verJson = jsonMapper.readValue(app.post("$playerOrigin/api/videos/$videoId/embed/captcha/verify", headers = commonHeaders, json = mapOf("pow_token" to powToken, "solution" to sol, "fingerprint" to fp)).text, CastVerifyResp::class.java)
            val capToken = verJson.captcha_token ?: verJson.token ?: return
            val pbResp = jsonMapper.readValue(app.post("$playerOrigin/api/videos/$videoId/embed/playback", headers = commonHeaders + mapOf("x-captcha-token" to capToken, "Cookie" to "byse_viewer_id=${fp["viewer_id"]}; byse_device_id=${fp["device_id"]}"), json = mapOf("fingerprint" to fp)).text, CastPbResp::class.java)?.playback ?: return
            val iv = b64urlDecode(pbResp.iv ?: return); val payload = b64urlDecode(pbResp.payload ?: return); val keyParts = pbResp.key_parts ?: return
            val keysToTest = mutableListOf<ByteArray>(); val chunks16 = mutableListOf<ByteArray>()
            for (p in keyParts) {
                if (p.length == 32) keysToTest.add(p.toByteArray(Charsets.UTF_8))
                runCatching { b64urlDecode(p) }.getOrNull()?.let { if (it.size == 32) keysToTest.add(it) else if (it.size == 16) chunks16.add(it) }
            }
            for (i in chunks16.indices) for (j in chunks16.indices) if (i != j) keysToTest.add(chunks16[i] + chunks16[j])
            var sources = emptyList<CastSource>()
            for (k in keysToTest) {
                runCatching {
                    val aes = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv)) }
                    jsonMapper.readValue(String(aes.doFinal(payload), Charsets.UTF_8), CastDecrypted::class.java)?.sources?.filter { !it.url.isNullOrBlank() }.orEmpty()
                }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { sources = it; break }
            }
            val mediaHeaders = mapOf("Referer" to "$playerOrigin/", "User-Agent" to CAST_MEDIA_UA)
            sources.distinctBy { it.url }.forEach { src ->
                val srcUrl = src.url!!
                val lbl = src.label ?: "HD"
                val (displayLabel, qualityValue) = resolveCastDisplayLabel(lbl, srcUrl, mediaHeaders)
                val castLinkName = "CAST"
                callback(
                    newExtractorLink(name, castLinkName, srcUrl, ExtractorLinkType.M3U8) {
                        this.referer = "$playerOrigin/"
                        this.quality = qualityValue
                        this.headers = mediaHeaders
                    }
                )
            }
        } catch (e: Exception) { Log.e(DEBUG_TAG, "extractor=Cast failed", e) }
    }
}
