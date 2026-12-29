package marin.cloudrip.util

import marin.cloudrip.ui.g

import java.util.Locale

fun formatSize(bytes: Long): String {
    if (bytes < 0) return g("未知大小", "Unknown size")
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = bytes / 1024.0
    var i = 0
    while (v >= 1024.0 && i < units.size - 1) {
        v /= 1024.0
        i++
    }
    return if (v >= 100) String.format(Locale.US, "%.0f %s", v, units[i])
    else String.format(Locale.US, "%.1f %s", v, units[i])
}

fun formatSpeed(bps: Long): String = if (bps <= 0) "" else formatSize(bps) + "/s"