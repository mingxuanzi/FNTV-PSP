package com.qiaokes.fntv.spatial.data.cache

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class CacheByteRange(
    val start: Long,
    val endInclusive: Long,
    val partial: Boolean,
)

internal data class ContentRangeInfo(
    val start: Long,
    val endInclusive: Long,
    val totalLength: Long,
)

/** Stable HLS resource identity: ignores expiring query signatures. */
internal fun canonicalCacheResource(url: String): String {
    val parsed = url.toHttpUrlOrNull()
    if (parsed != null) {
        return "${parsed.host}${parsed.encodedPath}"
    }
    return url.substringBefore('?')
}

/**
 * Parses one HTTP Range header. Returns null for unsupported/multi-range or
 * out-of-bounds requests so the caller can relay them upstream unchanged.
 */
internal fun parseCacheByteRange(rangeHeader: String?, totalLength: Long): CacheByteRange? {
    if (totalLength <= 0L) return null
    if (rangeHeader.isNullOrBlank()) {
        return CacheByteRange(0L, totalLength - 1L, partial = false)
    }
    val trimmed = rangeHeader.trim()
    if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
    val spec = trimmed.substringAfter('=').trim()
    if (spec.isEmpty() || spec.contains(',')) return null
    val dash = spec.indexOf('-')
    if (dash < 0) return null
    val startPart = spec.substring(0, dash).trim()
    val endPart = spec.substring(dash + 1).trim()
    if (startPart.isEmpty()) {
        val suffix = endPart.toLongOrNull() ?: return null
        if (suffix <= 0L) return null
        val start = (totalLength - suffix).coerceAtLeast(0L)
        return CacheByteRange(start, totalLength - 1L, partial = true)
    }
    val start = startPart.toLongOrNull() ?: return null
    if (start < 0L || start >= totalLength) return null
    val requestedEnd = if (endPart.isEmpty()) totalLength - 1L else {
        endPart.toLongOrNull() ?: return null
    }
    val end = requestedEnd.coerceAtMost(totalLength - 1L)
    if (end < start) return null
    return CacheByteRange(start, end, partial = true)
}

/** End offset of an explicitly bounded `bytes=start-end` request. */
internal fun boundedRangeEnd(rangeHeader: String?, totalLength: Long): Long? {
    if (rangeHeader.isNullOrBlank() || totalLength <= 0L) return null
    val trimmed = rangeHeader.trim()
    if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
    val spec = trimmed.substringAfter('=').trim()
    if (spec.isEmpty() || spec.contains(',')) return null
    val dash = spec.indexOf('-')
    if (dash <= 0 || dash >= spec.lastIndex) return null
    val start = spec.substring(0, dash).trim().toLongOrNull() ?: return null
    val end = spec.substring(dash + 1).trim().toLongOrNull() ?: return null
    if (start < 0L || end < start) return null
    return end.coerceAtMost(totalLength - 1L)
}

internal fun parseContentRangeInfo(header: String?): ContentRangeInfo? {
    if (header.isNullOrBlank()) return null
    val value = header.trim()
    if (!value.startsWith("bytes ", ignoreCase = true)) return null
    val span = value.substringAfter(' ').trim()
    val dash = span.indexOf('-')
    val slash = span.lastIndexOf('/')
    if (dash <= 0 || slash <= dash) return null
    val start = span.substring(0, dash).trim().toLongOrNull() ?: return null
    val end = span.substring(dash + 1, slash).trim().toLongOrNull() ?: return null
    if (start < 0L || end < start) return null
    val total = span.substring(slash + 1).trim().toLongOrNull()?.takeIf { it > 0L } ?: -1L
    return ContentRangeInfo(start, end, total)
}

internal fun guessCachedContentType(urlOrPath: String): String {
    val path = urlOrPath.substringBefore('?').substringBefore('#').lowercase()
    return when {
        path.endsWith(".ts") -> "video/mp2t"
        path.endsWith(".m4s") || path.endsWith(".mp4") || path.endsWith(".m4v") -> "video/mp4"
        path.endsWith(".m4a") || path.endsWith(".aac") -> "audio/mp4"
        path.endsWith(".vtt") -> "text/vtt"
        path.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
        else -> "application/octet-stream"
    }
}
