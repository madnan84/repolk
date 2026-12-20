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