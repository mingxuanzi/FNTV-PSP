package com.qiaokes.fntv.spatial.ui.common

import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs

fun formatDuration(seconds: Int): String {
    if (seconds <= 0) return "00:00"
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val secs = seconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, secs)
    }
}

fun formatPosition(ms: Long): String = formatDuration((ms / 1000).toInt())

fun formatDurationLong(seconds: Int): String {
    if (seconds <= 0) return ""
    if (seconds < 60) return "${seconds} 秒"
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    return when {
        hours > 0 -> "${hours} 小时 ${minutes} 分"
        else -> "${minutes} 分钟"
    }
}

fun formatRating(value: String): String {
    val number = value.toFloatOrNull() ?: return ""
    if (number <= 0f) return ""
    return String.format(Locale.US, "%.1f", number)
}

fun formatYear(date: String): String {
    if (date.length >= 4) return date.substring(0, 4)
    return ""
}

fun progressFraction(positionMs: Long, durationMs: Long): Float {
    if (durationMs <= 0L) return 0f
    return (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
}

fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    val tb = gb * 1024.0
    return when {
        bytes >= tb -> String.format(Locale.US, "%.2f TB", bytes / tb)
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

fun formatBitrate(bps: Long): String {
    if (bps <= 0L) return ""
    val mbps = bps / 1_000_000.0
    return if (mbps >= 1.0) {
        String.format(Locale.US, "%.1f Mbps", mbps)
    } else {
        "${(bps / 1_000L).coerceAtLeast(1L)} Kbps"
    }
}

fun relativeTime(timestampSec: Int): String {
    if (timestampSec <= 0) return ""
    val now = System.currentTimeMillis() / 1000
    val delta = abs(now - timestampSec)
    return when {
        delta < 60 -> "刚刚"
        delta < 3600 -> "${delta / 60} 分钟前"
        delta < 86400 -> "${delta / 3600} 小时前"
        delta < 86400 * 7 -> "${delta / 86400} 天前"
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(timestampSec * 1000L)
    }
}
