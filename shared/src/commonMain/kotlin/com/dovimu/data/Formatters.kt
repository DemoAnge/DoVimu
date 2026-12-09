package com.dovimu.data

private val urlRegex = Regex("""https?://[^\s]+""", RegexOption.IGNORE_CASE)

fun extractUrl(raw: String): String {
    val trimmed = raw.trim()
    return urlRegex.find(trimmed)?.value?.trimEnd(')', ']', '.', ',', '"', '\'') ?: trimmed
}

fun looksLikeUrl(raw: String): Boolean = urlRegex.containsMatchIn(raw)

fun isBrowsableUrl(raw: String): Boolean {
    val lower = raw.trim().lowercase()
    if (lower.isEmpty()) return false
    if (lower.startsWith("about:") || lower.startsWith("data:") ||
        lower.startsWith("blob:") || lower.startsWith("chrome") ||
        lower.startsWith("javascript:")
    ) {
        return false
    }
    return looksLikeUrl(raw)
}

private val youtubeIdRegex = Regex(
    """(?:youtu\.be/|(?:www\.|m\.)?(?:youtube(?:-nocookie)?\.com|music\.youtube\.com)/(?:watch\?(?:.*&)?v=|embed/|shorts/|live/|v/))([A-Za-z0-9_-]{11})""",
    RegexOption.IGNORE_CASE,
)

fun youtubeVideoId(raw: String): String? {
    val url = extractUrl(raw)
    return youtubeIdRegex.find(url)?.groupValues?.getOrNull(1)
}

fun canonicalizeMediaUrl(raw: String): String {
    return runCatching {
        val url = extractUrl(raw)
        youtubeVideoId(url)?.let { return@runCatching "https://www.youtube.com/watch?v=$it" }
        val lower = url.lowercase()
        if ("tiktok.com" in lower && "/video/" in lower) {
            return@runCatching url.substringBefore('?').substringBefore('#')
        }
        url
    }.getOrElse { extractUrl(raw) }
}

private val facebookPathIdRegex = Regex(
    """/(?:reel|videos|watch|video)/(\d{5,})""",
    RegexOption.IGNORE_CASE,
)
private val facebookShareIdRegex = Regex(
    """/(?:share)/(?:v|r)/([A-Za-z0-9_-]+)""",
    RegexOption.IGNORE_CASE,
)
private val facebookWatchHostIdRegex = Regex(
    """fb\.watch/([A-Za-z0-9_-]+)""",
    RegexOption.IGNORE_CASE,
)
private val tiktokVideoIdRegex = Regex("""/video/(\d+)""", RegexOption.IGNORE_CASE)
private val instagramMediaIdRegex = Regex(
    """/(?:reel|p|tv)/([A-Za-z0-9_-]+)""",
    RegexOption.IGNORE_CASE,
)

/** Host of an http(s) URL, without port. */
fun hostOf(raw: String): String? {
    val url = extractUrl(raw)
    val withoutScheme = url.substringAfter("://", missingDelimiterValue = "")
    if (withoutScheme.isEmpty()) return null
    return withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':').lowercase()
}

/** Site key used to compare YouTube, Facebook, TikTok and similar hosts. */
fun mediaSiteKey(raw: String): String {
    val host = hostOf(raw) ?: return ""
    return when {
        host == "youtu.be" || host.endsWith("youtube.com") || host.endsWith("youtube-nocookie.com") -> "youtube"
        host == "fb.watch" || host.endsWith("facebook.com") || host.endsWith("fb.com") -> "facebook"
        host.endsWith("tiktok.com") -> "tiktok"
        host.endsWith("instagram.com") -> "instagram"
        host == "x.com" || host.endsWith("twitter.com") -> "x"
        host.endsWith("soundcloud.com") -> "soundcloud"
        host.endsWith("vimeo.com") -> "vimeo"
        host.endsWith("dailymotion.com") -> "dailymotion"
        else -> host.removePrefix("www.").removePrefix("m.")
    }
}

/** True when both URLs belong to the same media site. */
fun sameMediaSite(first: String, second: String): Boolean {
    val left = mediaSiteKey(first)
    val right = mediaSiteKey(second)
    return left.isNotBlank() && left == right
}

/** Query value for [name], or null. */
fun queryParam(url: String, name: String): String? {
    val query = url.substringAfter('?', "").substringBefore('#')
    if (query.isEmpty()) return null
    return query.split('&').firstNotNullOfOrNull { part ->
        val key = part.substringBefore('=')
        val value = part.substringAfter('=', "")
        if (key.equals(name, ignoreCase = true) && value.isNotBlank()) value else null
    }
}

/** Facebook video id from watch, reel, videos or share URLs. */
fun facebookVideoId(raw: String): String? {
    val url = extractUrl(raw)
    val site = mediaSiteKey(url)
    if (site != "facebook") return null
    val fromQuery = queryParam(url, "v")
    if (!fromQuery.isNullOrBlank() && fromQuery.all { it.isDigit() } && fromQuery.length >= 5) {
        return fromQuery
    }
    facebookPathIdRegex.find(url)?.groupValues?.getOrNull(1)?.let { return it }
    facebookShareIdRegex.find(url)?.groupValues?.getOrNull(1)?.let { return it }
    facebookWatchHostIdRegex.find(url)?.groupValues?.getOrNull(1)?.let { return it }
    return null
}

/** TikTok numeric video id. */
fun tiktokVideoId(raw: String): String? {
    val url = extractUrl(raw)
    if (mediaSiteKey(url) != "tiktok") return null
    return tiktokVideoIdRegex.find(url)?.groupValues?.getOrNull(1)
}

/** Instagram reel, post or TV short code. */
fun instagramMediaId(raw: String): String? {
    val url = extractUrl(raw)
    if (mediaSiteKey(url) != "instagram") return null
    return instagramMediaIdRegex.find(url)?.groupValues?.getOrNull(1)
}

/** Stable video identity for a URL, or null when the page is not a specific video. */
fun videoIdentity(raw: String): String? {
    val url = extractUrl(raw)
    youtubeVideoId(url)?.let { return "youtube:$it" }
    facebookVideoId(url)?.let { return "facebook:$it" }
    instagramMediaId(url)?.let { return "instagram:$it" }
    tiktokVideoId(url)?.let { return "tiktok:$it" }
    return null
}

/** True when both URLs point to the same video. */
fun sameMediaIdentity(first: String, second: String): Boolean {
    val left = videoIdentity(first)
    val right = videoIdentity(second)
    if (left != null && right != null) return left == right
    if (left == null && right == null) {
        val a = canonicalizeMediaUrl(first)
        val b = canonicalizeMediaUrl(second)
        return a.isNotBlank() && a == b
    }
    return false
}

/**
 * True when a WebView callback still reports the previous site or video
 * after the user pasted or typed a new link.
 */
fun isStaleBrowserUpdate(
    requestedUrl: String,
    incomingUrl: String,
    waitingForNavigation: Boolean,
): Boolean {
    if (!waitingForNavigation) return false
    if (!looksLikeUrl(requestedUrl) || !looksLikeUrl(incomingUrl)) return false
    if (sameMediaIdentity(requestedUrl, incomingUrl)) return false
    if (!sameMediaSite(requestedUrl, incomingUrl)) return true
    val requestedId = videoIdentity(requestedUrl)
    if (requestedId == null) return false
    val incomingId = videoIdentity(incomingUrl)
    if (incomingId == null) return false
    return incomingId != requestedId
}

/** URL that inspect and download must send to the API. */
fun preferredDownloadUrl(
    requestedUrl: String,
    browserCurrentUrl: String,
    inspectedUrl: String,
    typedUrl: String,
    waitingForNavigation: Boolean,
): String {
    val requested = canonicalizeMediaUrl(requestedUrl).ifBlank { requestedUrl.trim() }
    val live = canonicalizeMediaUrl(browserCurrentUrl).ifBlank { browserCurrentUrl.trim() }
    val inspected = canonicalizeMediaUrl(inspectedUrl).ifBlank { inspectedUrl.trim() }
    val typed = canonicalizeMediaUrl(typedUrl).ifBlank { typedUrl.trim() }
    if (waitingForNavigation && looksLikeUrl(requested)) return requested
    if (looksLikeUrl(inspected)) return inspected
    if (looksLikeUrl(live) && videoIdentity(live) != null) return live
    if (looksLikeUrl(requested)) return requested
    if (looksLikeUrl(typed)) return typed
    if (looksLikeUrl(live)) return live
    return listOf(requested, live, inspected, typed).firstOrNull { it.isNotBlank() }.orEmpty()
}

fun isPlaylistUrl(url: String): Boolean {
    val lower = url.lowercase()
    return "list=" in lower || "/playlist" in lower
}

fun prettySpeed(bytesPerSecond: Double?): String? {
    if (bytesPerSecond == null || bytesPerSecond <= 0) return null
    var size = bytesPerSecond
    val units = arrayOf("B/s", "KB/s", "MB/s", "GB/s")
    var index = 0
    while (size >= 1024 && index < units.lastIndex) {
        size /= 1024
        index++
    }
    val label = if (index == 0) "${size.toInt()}" else ((size * 10).toInt() / 10.0).toString()
    return "$label ${units[index]}"
}

fun statusLabel(status: String): String = when (status) {
    "queued" -> "En cola"
    "downloading" -> "Descargando"
    "processing" -> "Procesando"
    "ready" -> "Listo en el servidor"
    "saving" -> "Guardando en el teléfono"
    "saved" -> "Guardado"
    "failed" -> "Error"
    "save_failed" -> "No se pudo guardar"
    "cancelled" -> "Cancelado"
    else -> status
}

fun sourceLabel(source: String): String = source.replaceFirstChar { it.uppercase() }
