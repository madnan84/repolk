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
    // Hydrax menyimpan URL final untuk tiap resolusi di properti bernama "fristDatas".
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
// MESIN SERVER PROXY LOKAL (OBAT ANTI-CRONET & BYPASS LIMIT 512MB HYDRAX)
// =========================================================================
object HydraxProxy {
    var port: Int = 0
    @Volatile private var isRunning = false
    private var serverSocket: ServerSocket? = null

    private data class PartMap(
        val virtualTotalSize: Long,
        val maxRangeSize: Long
    )

    private val partMapCache = ConcurrentHashMap<String, PartMap>()

    private fun safeUrlForProxyLog(value: String): String = try {
        val uri = URI(value)
        "${uri.host ?: "unknown-host"}${uri.path.orEmpty().take(500)}"
    } catch (_: Exception) { "INVALID_URL" }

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

    /**
     * Hydrax fristDatas mengembalikan satu URL final untuk satu resolusi.
     * partSize dipakai sebagai batas byte per request Range, bukan sebagai
     * petunjuk untuk menambahkan nomor segmen ke URL.
     */
    private fun discoverPartMap(
        realUrl: String,
        expectedVirtualSize: Long?,
        maxRangeSize: Long,
        sourceId: String
    ): PartMap? {
        val probe = Request.Builder()
            .url(realUrl)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
            .header("Referer", "https://abyssplayer.com/")
            .header("Origin", "https://abyssplayer.com")
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=0-0")
            .build()

        val discoveredSize = try {
            proxyClient.newCall(probe).execute().use { response ->
                if (response.code !in 200..299) {
                    Log.e("HydraxProxy", "sourceProbeFailed sourceId=$sourceId status=${response.code}")
                    return null
                }
                val contentRange = response.header("Content-Range").orEmpty()
                Log.i(
                    "HydraxProxy",
                    "sourceProbe sourceId=$sourceId status=${response.code} " +
                        "host=${response.request.url.host} path=${response.request.url.encodedPath} " +
                        "contentRange=$contentRange contentLength=${response.header("Content-Length") ?: "UNKNOWN"} " +
                        "acceptRanges=${response.header("Accept-Ranges") ?: "UNKNOWN"}"
                )
                Regex("(?i)^bytes\\s+\\d+-\\d+/(\\d+)$")
                    .find(contentRange)?.groupValues?.getOrNull(1)?.toLongOrNull()
                    ?: response.header("Content-Length")?.toLongOrNull()
            }
        } catch (e: Exception) {
            Log.e("HydraxProxy", "sourceProbeFailed sourceId=$sourceId error=${e.javaClass.simpleName}")
            return null
        }

        val totalSize = expectedVirtualSize ?: discoveredSize
        if (totalSize == null || totalSize <= 0L) {
            Log.e("HydraxProxy", "sourceMapFailed sourceId=$sourceId reason=total_size_missing")
            return null
        }
        if (discoveredSize != null && expectedVirtualSize != null &&
            discoveredSize != expectedVirtualSize && discoveredSize > 1L
        ) {
            Log.w(
                "HydraxProxy",
                "sourceSizeMismatch sourceId=$sourceId metadata=$expectedVirtualSize probe=$discoveredSize"
            )
        }

        val map = PartMap(totalSize, maxRangeSize.coerceAtLeast(1L))
        Log.i(
            "HydraxProxy",
            "sourceMap sourceId=$sourceId mode=single_url_range " +
                "virtualTotal=${map.virtualTotalSize} maxRange=${map.maxRangeSize}"
        )
        return map
    }

    private fun getPartMap(
        realUrl: String,
        expectedVirtualSize: Long?,
        maxRangeSize: Long,
        sourceId: String
    ): PartMap? {
        partMapCache[realUrl]?.let { return it }
        return synchronized(partMapCache) {
            partMapCache[realUrl] ?: discoverPartMap(
                realUrl,
                expectedVirtualSize,
                maxRangeSize,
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
        Log.i("HydraxProxy", "H3_SINGLE_URL_RANGE_BUILD=20261220_V2")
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
        try { serverSocket?.close() } catch (e: Exception) {}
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
            val maxRangeSize = params["chunk"]?.toLongOrNull()?.takeIf { it > 0L } ?: (8L * 1024L * 1024L)
            val sourceId = params["sid"]?.takeIf { it.matches(Regex("[a-fA-F0-9]{12}")) }
                ?: HydraxProxy.sourceId(realUrl)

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
            Log.i("HydraxProxy", "[$clientId] [->] EXO MINTA RANGE :${rangeHeader ?: "FULL (bytes=0-)"}")

            val partMap = getPartMap(realUrl, expectedVirtualSize, maxRangeSize, sourceId)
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
                Log.w(
                    "HydraxProxy",
                    "[$clientId] invalidGlobalRange sourceId=$sourceId globalStart=$reqStart " +
                        "virtualTotal=${partMap.virtualTotalSize}"
                )
                writeRangeNotSatisfiable(output, partMap.virtualTotalSize)
                return
            }

            // Seluruh file berada di satu URL final. Batasi panjang request Range
            // agar CDN tidak diminta mengirim satu respons multi-gigabyte.
            val localOffset = reqStart
            val requestedEnd = reqEnd ?: (reqStart + partMap.maxRangeSize - 1L)
            val localEnd = minOf(
                partMap.virtualTotalSize - 1L,
                requestedEnd,
                reqStart + partMap.maxRangeSize - 1L
            )
            val targetUrl = realUrl
            val serverRangeHeader = "bytes=$localOffset-$localEnd"
            Log.i(
                "HydraxProxy",
                "[$clientId] H3_RANGE sourceId=$sourceId urlMode=single " +
                    "globalStart=$reqStart globalEnd=${reqEnd ?: "OPEN"} localStart=$localOffset localEnd=$localEnd " +
                    "range=$serverRangeHeader virtualTotal=${partMap.virtualTotalSize} " +
                    "maxRange=${partMap.maxRangeSize} target=${safeUrlForProxyLog(targetUrl)}"
            )

            val request = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                .header("Referer", "https://abyssplayer.com/")
                .header("Origin", "https://abyssplayer.com")
                .header("Accept-Encoding", "identity")
                .header("Range", serverRangeHeader)
                .build()

            val startTime = System.currentTimeMillis()
            Log.d(
                "HydraxProxy",
                "[$clientId] upstreamRequest sourceId=$sourceId physicalRange=$serverRangeHeader"
            )

            response = proxyClient.newCall(request).execute()
            val timeTaken = System.currentTimeMillis() - startTime

            val upstreamCode = response.code
            val upstreamContentRange = response.header("Content-Range").orEmpty()
            val upstreamContentLength = response.header("Content-Length")?.toLongOrNull()
            val upstreamBody = response.body.byteStream()

            // Beberapa CDN mengabaikan Range dan mengirim 200 + file penuh.
            // Untuk seek, buang byte sebelum reqStart lalu ubah respons lokal
            // menjadi 206 agar ExoPlayer menerima posisi byte yang benar.
            val synthesizePartial = upstreamCode == 200
            if (upstreamCode !in setOf(200, 206)) {
                Log.w(
                    "HydraxProxy",
                    "[$clientId] upstreamRejected sourceId=$sourceId status=$upstreamCode " +
                        "range=$serverRangeHeader"
                )
            }

            var effectiveEnd = localEnd
            var upstreamTotalSize = partMap.virtualTotalSize

            if (upstreamCode == 206) {
                val match = Regex("(?i)^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$")
                    .find(upstreamContentRange)
                val actualStart = match?.groupValues?.getOrNull(1)?.toLongOrNull()
                val actualEnd = match?.groupValues?.getOrNull(2)?.toLongOrNull()
                val parsedTotal = match?.groupValues?.getOrNull(3)?.toLongOrNull()

                if (actualStart == null || actualEnd == null || actualStart != reqStart || actualEnd < reqStart) {
                    Log.e(
                        "HydraxProxy",
                        "[$clientId] invalidUpstreamRange sourceId=$sourceId " +
                            "requested=$serverRangeHeader received=$upstreamContentRange"
                    )
                    output.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    output.flush()
                    return
                }
                effectiveEnd = actualEnd
                if (parsedTotal != null && parsedTotal > 0L) {
                    upstreamTotalSize = parsedTotal
                }
            } else if (upstreamCode == 200) {
                var remainingToSkip = reqStart
                while (remainingToSkip > 0L) {
                    val skipped = upstreamBody.skip(remainingToSkip)
                    if (skipped > 0L) {
                        remainingToSkip -= skipped
                    } else {
                        val one = upstreamBody.read()
                        if (one == -1) break
                        remainingToSkip--
                    }
                }
                if (remainingToSkip != 0L) {
                    Log.e(
                        "HydraxProxy",
                        "[$clientId] upstreamTooShort sourceId=$sourceId " +
                            "cannotSkip=$remainingToSkip requestedOffset=$reqStart"
                    )
                    output.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    output.flush()
                    return
                }
            }

            val actualBodyLength = effectiveEnd - reqStart + 1L
            val clientCode = if (synthesizePartial) 206 else upstreamCode
            val clientMessage = if (synthesizePartial) "Partial Content" else response.message
            val translatedContentRange = when {
                synthesizePartial -> "bytes $reqStart-$effectiveEnd/$upstreamTotalSize"
                upstreamCode == 206 -> "bytes $reqStart-$effectiveEnd/$upstreamTotalSize"
                else -> null
            }
            val clientContentLength = when {
                synthesizePartial -> actualBodyLength
                upstreamCode == 206 -> actualBodyLength
                else -> upstreamContentLength
            }

            Log.i(
                "HydraxProxy",
                "[$clientId] upstreamStatus=$upstreamCode clientStatus=$clientCode " +
                    "physicalRange=$upstreamContentRange virtualRange=${translatedContentRange ?: "NONE"} " +
                    "virtualTotal=$upstreamTotalSize timeMs=$timeTaken " +
                    "contentLength=${upstreamContentLength ?: "UNKNOWN"}"
            )

            output.write("HTTP/1.1 $clientCode$clientMessage\r\n".toByteArray())
            for ((key, value) in response.headers) {
                if (key.equals("transfer-encoding", true) ||
                    key.equals("content-encoding", true) ||
                    key.equals("connection", true) ||
                    key.equals("content-range", true) ||
                    key.equals("content-length", true)) continue
                output.write("$key:$value\r\n".toByteArray())
            }
            if (translatedContentRange != null) {
                output.write("Content-Range: $translatedContentRange\r\n".toByteArray())
                output.write("Accept-Ranges: bytes\r\n".toByteArray())
            }
            if (clientContentLength != null) {
                output.write("Content-Length: $clientContentLength\r\n".toByteArray())
            }
            output.write("Connection: close\r\n\r\n".toByteArray())
            output.flush()

            if (upstreamCode !in setOf(200, 206)) {
                Log.w("HydraxProxy", "[$clientId] Hydrax HTTP$upstreamCode; body tidak diteruskan.")
                return
            }

            val inputStream = upstreamBody

            val keyBytes = keyHex.toByteArray(Charsets.UTF_8)
            val secretKey = SecretKeySpec(keyBytes, "AES")
            val ivSpec = IvParameterSpec(keyBytes.copyOfRange(0, 16))
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, ivSpec)

            if (reqStart > 0 && reqStart < 65536) {
                cipher.update(ByteArray(reqStart.toInt()))
                Log.d("HydraxProxy", "[$clientId] [+] Cipher dimajukan sebanyak$reqStart byte")
            } else if (reqStart >= 65536) {
                Log.d("HydraxProxy", "[$clientId] [+] Bypass dekripsi karena offset >= 64KB ($reqStart)")
            }

            var offset = reqStart
            var totalSent = 0L
            var remainingToSend = if (synthesizePartial || upstreamCode == 206) {
                actualBodyLength
            } else {
                Long.MAX_VALUE
            }
            val buffer = ByteArray(32768)
            while (remainingToSend > 0L) {
                val wanted = minOf(buffer.size.toLong(), remainingToSend).toInt()
                val bytesRead = inputStream.read(buffer, 0, wanted)
                if (bytesRead == -1) break

                if (offset < 65536L) {
                    val decryptLength = minOf(bytesRead.toLong(), 65536L - offset).toInt()
                    if (decryptLength > 0) {
                        val decrypted = cipher.update(buffer, 0, decryptLength)
                        if (decrypted != null) output.write(decrypted)
                    }
                    if (decryptLength < bytesRead) {
                        output.write(buffer, decryptLength, bytesRead - decryptLength)
                    }
                } else {
                    output.write(buffer, 0, bytesRead)
                }
                offset += bytesRead
                totalSent += bytesRead
                remainingToSend -= bytesRead
                output.flush()
            }
            if (remainingToSend > 0L && remainingToSend != Long.MAX_VALUE) {
                Log.e(
                    "HydraxProxy",
                    "[$clientId] upstreamBodyTruncated sourceId=$sourceId " +
                        "sent=$totalSent expected=$actualBodyLength missing=$remainingToSend"
                )
            }
            val finalTime = (System.currentTimeMillis() - startTime - timeTaken) / 1000.0
            val kbps = if (finalTime > 0) (totalSent / 1024.0) / finalTime else 0.0

            Log.i("HydraxProxy", "[$clientId] [OK] Streaming Selesai. Total: $totalSent bytes | Speed:${String.format("%.2f", kbps)} KB/s")

        } catch (e: SocketException) {
            Log.w("HydraxProxy", "[$clientId] [X] ExoPlayer memutus koneksi/Seek/Cancel:${e.message ?: "Broken Pipe/Connection Reset"}")
        } catch (e: Exception) {
            Log.e("HydraxProxy", "[$clientId] [!] Error Stream putus di tengah jalan:${e.message}")
        } finally {
            try { response?.close() } catch (e: Exception) {}
            try { client.close() } catch (e: Exception) {}
            Log.d("HydraxProxy", "[$clientId] [-] Socket ditutup & Memori dibersihkan.")
        }
    }
}

// =========================================================================
// EXTRACTOR 1: ABYSS / HYDRAX (TRANSPARENT LOCAL PROXY) -> 100% UTUH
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
            Log.d("HydraxProxy", "H3_OUTER_JSON received chars=${decodedDatas.length} (payload omitted)")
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
            Log.d("HydraxProxy", "H3_DECRYPTED_JSON received chars=${decryptedText.length} (payload omitted)")
            val mediaJson = jsonMapper.readValue(decryptedText, HydraxMedia::class.java)

            val mp4 = mediaJson.mp4
            val mp4Sources = mp4?.sources.orEmpty()
            val firstDataByResolution = mp4?.firstDatas.orEmpty()
                .mapNotNull { item -> item.resId?.let { it to item } }
                .toMap()
            Log.i(
                "HydraxProxy",
                "H3_SOURCE_LIST count=${mp4Sources.size} labels=${mp4Sources.joinToString { it.label.orEmpty() }} " +
                    "firstDatas=${firstDataByResolution.size} domains=${mp4?.domains?.toString()?.take(1200) ?: "NONE"}"
            )

            mp4Sources.forEach { src ->
                val label = src.label ?: "Unknown"
                val firstData = src.resId?.let { firstDataByResolution[it] }
                val path = src.path.orEmpty()
                val baseUrl = src.url.orEmpty()
                val fdUrl = firstData?.url.orEmpty()
                val safeFd = safeUrlForLog(fdUrl)
                val safeBase = safeUrlForLog(baseUrl)
                Log.i(
                    "HydraxProxy",
                    "H3_SOURCE_META label=$label resId=${src.resId} size=${src.size} " +
                        "sourcePartSize=${src.partSize} path=${src.path.orEmpty().take(500)} " +
                        "base=${safeBase} subPresent=${!src.sub.isNullOrBlank()} " +
                        "firstSize=${firstData?.size} firstPartSize=${firstData?.partSize} " +
                        "firstUrl=${safeFd}"
                )
                // Pada respons Hydrax terbaru, sources hanya berisi metadata resolusi;
                // URL stream lengkap berada di mp4.fristDatas dan dipasangkan lewat res_id.
                val srcUrl = firstData?.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: when {
                        path.startsWith("https://") || path.startsWith("http://") -> path
                        baseUrl.startsWith("https://") || baseUrl.startsWith("http://") ->
                            if (path.isNotBlank()) "${baseUrl.trimEnd('/')}/${path.trimStart('/')}" else baseUrl
                        else -> ""
                    }

                if (srcUrl.isNotBlank() && src.status != false) {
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
                    val sizeParam = (firstData?.size ?: src.size)?.takeIf { it > 0L }?.toString().orEmpty()
                    val chunkParam = firstData?.partSize?.takeIf { it > 0L }?.toString()
                        ?: (8L * 1024L * 1024L).toString()
                    val localProxyUrl =
                        "http://127.0.0.1:${HydraxProxy.port}/?url=$encodedUrl" +
                            "&key=$fnKeyHex&size=$sizeParam&chunk=$chunkParam&sid=$sourceId"
                    Log.i(
                        "HydraxProxy",
                        "H3_SOURCE_REGISTER label=$label resId=${src.resId} codec=${firstData?.codec ?: src.codec.orEmpty()} " +
                            "virtualTotal=${firstData?.size ?: src.size ?: "UNKNOWN"} " +
                            "firstPartSize=${firstData?.partSize ?: "UNKNOWN"} sourcePartSize=${src.partSize ?: "UNKNOWN"} " +
                            "streamUrl=${safeUrlForLog(srcUrl)} sourceId=$sourceId"
                    )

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

    private fun safeUrlForLog(value: String): String {
        if (value.isBlank()) return "EMPTY"
        return try {
            val uri = URI(value)
            val host = uri.host ?: "unknown-host"
            val path = uri.path.orEmpty().take(500)
            "$host$path" // query/fragment sengaja tidak dicatat karena dapat berisi token.
        } catch (_: Exception) {
            "INVALID_URL"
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
// EXTRACTOR 2: TURBO VIP -> 100% UTUH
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