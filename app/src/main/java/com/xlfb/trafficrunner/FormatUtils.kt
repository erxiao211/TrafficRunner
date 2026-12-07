package com.xlfb.trafficrunner

import java.util.Locale

object FormatUtils {
    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.2f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatSpeed(bytesPerSecond: Long): String {
        val mbpsBytes = bytesPerSecond / (1024.0 * 1024.0)
        val mbpsBits = (bytesPerSecond * 8.0) / 1_000_000.0
        return if (mbpsBytes >= 1.0) {
            String.format(Locale.US, "%.2f MB/s (%.1f Mbps)", mbpsBytes, mbpsBits)
        } else {
            val kbps = bytesPerSecond / 1024.0
            String.format(Locale.US, "%.1f KB/s (%.1f Mbps)", kbps, mbpsBits)
        }
    }

    fun formatDuration(seconds: Long): String {
        val hrs = seconds / 3600
        val mins = (seconds % 3600) / 60
        val secs = seconds % 60
        return String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
    }
}
