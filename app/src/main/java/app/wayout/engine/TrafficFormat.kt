// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 the WayOut project
package app.wayout.engine

import java.util.Locale

/**
 * Byte and rate formatting for the foreground notification's speeds
 * line, ported from ZedSecure's ui/format/Format.kt (the Aether
 * author's own client): binary units; a rate is an integer in B/s
 * below 1 KB/s, one decimal in KB/s under 10 and an integer above,
 * one decimal in MB/s, two decimals in GB/s; byte totals climb the
 * same unit ladder. Digits stay Latin (ZedSecure formats and then
 * maps localized digits back; formatting with Locale.US pins them
 * directly), and a composed line is wrapped in a unicode LTR isolate
 * (ZedSecure's BidiText.ltr / ltrIsolate) so the arrows and numbers
 * never reorder in an RTL notification shade.
 *
 * Contract: pure formatting, no state. Negative input reads as
 * zero, units are binary while their labels say KB, MB and so
 * on, and a value that would round to 1024 of its unit climbs
 * to the next unit instead. [formatRate] returns the number and
 * unit separately so the notification can style them apart;
 * [formatBytes] returns one string. Callers wrap a composed
 * line in [ltrIsolate] once, never each fragment.
 */
fun formatRate(bytesPerSecond: Long): Pair<String, String> = when {
    bytesPerSecond <= 0 -> "0" to "B/s"
    bytesPerSecond < 1_024 -> String.format(Locale.US, "%d", bytesPerSecond) to "B/s"
    bytesPerSecond < 1_048_576 -> {
        val kb = bytesPerSecond / 1024.0
        (if (kb < 10) String.format(Locale.US, "%.1f", kb) else String.format(Locale.US, "%d", kb.toInt())) to "KB/s"
    }
    // Named adaptation of the ZedSecure ladder: a value that
    // rounds up to 1024.0 of its unit is shown as 1.00 of the
    // next, and the ladder gains TB so a huge total never reads
    // as thousands of GB.
    bytesPerSecond < 1_073_741_824 ->
        if (bytesPerSecond / 1_048_576.0 >= 1023.95) "1.00" to "GB/s"
        else String.format(Locale.US, "%.1f", bytesPerSecond / 1_048_576.0) to "MB/s"
    bytesPerSecond < 1_099_511_627_776 ->
        if (bytesPerSecond / 1_073_741_824.0 >= 1023.995) "1.00" to "TB/s"
        else String.format(Locale.US, "%.2f", bytesPerSecond / 1_073_741_824.0) to "GB/s"
    else -> String.format(Locale.US, "%.2f", bytesPerSecond / 1_099_511_627_776.0) to "TB/s"
}

fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "0 B"
    bytes < 1_024 -> String.format(Locale.US, "%d B", bytes)
    bytes < 1_048_576 ->
        if (bytes / 1024.0 >= 1023.95) "1.0 MB"
        else String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    bytes < 1_073_741_824 ->
        if (bytes / 1_048_576.0 >= 1023.95) "1.00 GB"
        else String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes < 1_099_511_627_776 ->
        if (bytes / 1_073_741_824.0 >= 1023.995) "1.00 TB"
        else String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
    else -> String.format(Locale.US, "%.2f TB", bytes / 1_099_511_627_776.0)
}

private const val LRI = '\u2066'
private const val PDI = '\u2069'

/** ZedSecure's ltrIsolate: wraps a string in a left-to-right isolate. */
fun ltrIsolate(text: String): String = if (text.isEmpty()) text else "$LRI$text$PDI"
