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
        val playerUri = try {
            URI(url)
        } catch (e: Exception) {
            Log.e(DEBUG_TAG, "extractor=Cast invalidPlayerUrl url=$url", e)
            return
        }
        val playerOrigin = if (
            !playerUri.scheme.isNullOrBlank() && !playerUri.host.isNullOrBlank()
        ) {
            "${playerUri.scheme}://${playerUri.host}" +
                if (playerUri.port > 0) ":${playerUri.port}" else ""
        } else {
            Log.e(DEBUG_TAG, "extractor=Cast missingPlayerOrigin url=$url")
            return
        }
        val videoId = playerUri.path?.trimEnd('/')?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() } ?: return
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
            Log.d(DEBUG_TAG, "extractor=Cast called player=$url origin=$playerOrigin videoId=$videoId")
            val detailsRes = app.get("$playerOrigin/api/videos/$videoId/embed/details", headers = commonHeaders)
            val settingsRes = app.get("$playerOrigin/api/videos/$videoId/embed/settings", headers = commonHeaders)
            Log.d(DEBUG_TAG, "extractor=Cast detailsStatus=${detailsRes.code} settingsStatus=${settingsRes.code}")

            val chalRes  = app.post("$playerOrigin/api/videos/access/challenge", headers = commonHeaders)
            Log.d(DEBUG_TAG, "extractor=Cast challengeStatus=${chalRes.code}")
            val chalJson = jsonMapper.readValue(chalRes.text, CastChalResp::class.java)

            val nonce = chalJson.nonce ?: return
            val cid   = chalJson.challenge_id ?: return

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
                "viewer_id"   to "",
                "device_id"   to "",
                "challenge_id" to cid,
                "nonce"       to nonce,
                "signature"   to b64url(rawSignature),
                "public_key"  to mapOf(
                    "crv" to "P-256", "ext" to true, "key_ops" to listOf("verify"), "kty" to "EC",
                    "x" to b64url(xBytes), "y" to b64url(yBytes)
                ),
                "client"     to mapOf("user_agent" to commonHeaders["User-Agent"]!!),
                "attributes" to mapOf("entropy" to "high")
            )

            val attestRes  = app.post("$playerOrigin/api/videos/access/attest", headers = commonHeaders, json = attestPayload)
            Log.d(DEBUG_TAG, "extractor=Cast attestStatus=${attestRes.code}")
            val attestJson = jsonMapper.readValue(attestRes.text, CastAttestResp::class.java)
            val sViewerId  = attestJson.viewer_id ?: return
            val sDeviceId  = attestJson.device_id ?: return
            val token      = attestJson.token ?: return

            val fingerprintObj = mapOf(
                "token"      to token,
                "viewer_id"  to sViewerId,
                "device_id"  to sDeviceId,
                "confidence" to 0.9
            )

            val captchaPayload = mapOf("fingerprint" to fingerprintObj)
            val captchaRes     = app.post("$playerOrigin/api/videos/$videoId/embed/captcha", headers = commonHeaders, json = captchaPayload)
            Log.d(DEBUG_TAG, "extractor=Cast captchaStatus=${captchaRes.code}")
            val captchaJson    = jsonMapper.readValue(captchaRes.text, CastCaptchaResp::class.java)

            val powToken   = captchaJson.pow_token ?: return
            val powNonce   = captchaJson.pow_nonce
            val difficulty = captchaJson.pow_difficulty ?: 8

            val solution = solvePow(powToken, powNonce, difficulty) ?: return
            Log.d(DEBUG_TAG, "extractor=Cast powSolved=true difficulty=$difficulty")

            val verifyPayload = mapOf(
                "pow_token"   to powToken,
                "solution"    to solution,
                "fingerprint" to fingerprintObj
            )
            val verifyRes = app.post("$playerOrigin/api/videos/$videoId/embed/captcha/verify", headers = commonHeaders, json = verifyPayload)
            Log.d(DEBUG_TAG, "extractor=Cast captchaVerifyStatus=${verifyRes.code}")
            val verifyJson = jsonMapper.readValue(verifyRes.text, CastVerifyResp::class.java)
            val finalCaptchaToken = verifyJson.captcha_token ?: verifyJson.token ?: return

            val pbPayload = mapOf("fingerprint" to fingerprintObj)
            val playbackHeaders = commonHeaders.toMutableMap().apply {
                put("x-captcha-token", finalCaptchaToken)
                put("Cookie", "byse_viewer_id=$sViewerId; byse_device_id=$sDeviceId")
            }

            val pbRes     = app.post("$playerOrigin/api/videos/$videoId/embed/playback", headers = playbackHeaders, json = pbPayload)
            Log.d(DEBUG_TAG, "extractor=Cast playbackStatus=${pbRes.code}")
            val pbResp   = jsonMapper.readValue(pbRes.text, CastPbResp::class.java)?.playback ?: return
            val iv       = b64urlDecode(pbResp.iv ?: return)
            val payload  = b64urlDecode(pbResp.payload ?: return)
            val keyParts = pbResp.key_parts ?: return

            val keysToTest = mutableListOf<ByteArray>()
            val chunks16   = mutableListOf<ByteArray>()

            for (p in keyParts) {
                if (p.length == 32) keysToTest.add(p.toByteArray(Charsets.UTF_8))
                try {
                    val dec = b64urlDecode(p)
                    if (dec.size == 32) keysToTest.add(dec)
                    else if (dec.size == 16) chunks16.add(dec)
                } catch (e: Exception) {}
            }

            for (i in chunks16.indices) {
                for (j in chunks16.indices) {
                    if (i != j) keysToTest.add(chunks16[i] + chunks16[j])
                }
            }

            var castSources: List<CastSource> = emptyList()

            for (keyBytes in keysToTest) {
                try {
                    val aes     = Cipher.getInstance("AES/GCM/NoPadding")
                    val spec    = GCMParameterSpec(128, iv)
                    val secKey  = SecretKeySpec(keyBytes, "AES")
                    aes.init(Cipher.DECRYPT_MODE, secKey, spec)
                    val decrypted  = aes.doFinal(payload)
                    val jsonString = String(decrypted, Charsets.UTF_8)
                    val parsedData = jsonMapper.readValue(jsonString, CastDecrypted::class.java)

                    val validSources = parsedData?.sources
                        ?.filter { !it.url.isNullOrBlank() }
                        ?.distinctBy { it.url }
                        .orEmpty()
                    if (validSources.isNotEmpty()) {
                        castSources = validSources
                        break
                    }
                } catch (e: Exception) {}
            }

            if (castSources.isNotEmpty()) {
                Log.d(
                    DEBUG_TAG,
                    "extractor=Cast aesDecryptSuccess=true sourceCount=${castSources.size} " +
                        "labels=${castSources.joinToString(",") { it.label ?: "HD" }}"
                )

                val mediaHeaders = mapOf(
                    "Referer" to "$playerOrigin/",
                    "User-Agent" to CAST_MEDIA_UA
                )
                val collectedVariants = mutableListOf<Pair<String, String>>()

                castSources.forEach { src ->
                    val srcUrl = src.url?.takeIf { it.isNotBlank() } ?: return@forEach
                    val srcLabel = src.label?.takeIf { it.isNotBlank() } ?: "HD"
                    val normalVariants = mutableListOf<Pair<String, String>>()
                    var hlsMasterStatus = "FETCH_FAILED"
                    var iframeVariantCount = 0

                    try {
                        val masterRes = app.get(srcUrl, headers = mediaHeaders)
                        hlsMasterStatus = masterRes.code.toString()
                        val masterText = masterRes.text
                        val lines = masterText.lines().map { it.trim() }
                        val validMaster = masterRes.code in 200..299 &&
                            masterText.trimStart().startsWith("#EXTM3U")

                        iframeVariantCount = lines.count {
                            it.startsWith("#EXT-X-I-FRAME-STREAM-INF:")
                        }

                        if (validMaster) {
                            lines.forEachIndexed { index, line ->
                                if (!line.startsWith("#EXT-X-STREAM-INF:")) return@forEachIndexed

                                val childUri = lines.drop(index + 1).firstOrNull {
                                    it.isNotBlank() && !it.startsWith("#")
                                } ?: return@forEachIndexed
                                val absoluteChild = runCatching {
                                    URI(srcUrl).resolve(childUri).toString()
                                }.getOrNull() ?: return@forEachIndexed
                                val height = Regex("RESOLUTION=\\d+x(\\d+)")
                                    .find(line)?.groupValues?.getOrNull(1)
                                val variantLabel = height?.let { "${it}p" } ?: srcLabel
                                normalVariants.add(absoluteChild to variantLabel)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(DEBUG_TAG, "extractor=Cast hlsMasterParseFallback reason=${e.javaClass.simpleName}")
                    }

                    Log.d(
                        DEBUG_TAG,
                        "extractor=Cast sourceLabel=$srcLabel hlsMasterStatus=$hlsMasterStatus " +
                            "normalVariantCount=${normalVariants.size} iframeVariantCount=$iframeVariantCount"
                    )

                    if (normalVariants.isNotEmpty()) {
                        collectedVariants.addAll(normalVariants)
                    } else {
                        collectedVariants.add(srcUrl to srcLabel)
                    }
                }

                val playableVariants = collectedVariants
                    .distinctBy { it.first }
                    .sortedByDescending { castLabelToQuality(it.second) }

                playableVariants.forEach { (mediaUrl, variantLabel) ->
                    val selectedPath = runCatching {
                        URI(mediaUrl).let { "${it.host}${it.path}" }
                    }.getOrDefault("invalid")
                    Log.d(DEBUG_TAG, "extractor=Cast selectedNormalVariant=$selectedPath label=$variantLabel")
                    callback(
                        newExtractorLink(
                            source = "CAST HD",
                            name   = "CAST $variantLabel",
                            url    = mediaUrl,
                            type   = ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$playerOrigin/"
                            this.quality = castLabelToQuality(variantLabel)
                            this.headers = mediaHeaders
                        }
                    )
                    Log.d(
                        DEBUG_TAG,
                        "extractor=Cast callbackMedia=true referer=$playerOrigin/ label=$variantLabel"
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