package com.nxredux.mobile.ui

import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.currentLocale
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970

private fun formatEpoch(epochMillis: Long, pattern: String): String {
    val formatter = NSDateFormatter().apply {
        locale = NSLocale.currentLocale
        dateFormat = pattern
    }
    val date = NSDate.dateWithTimeIntervalSince1970(epochMillis.toDouble() / 1000.0)
    return formatter.stringFromDate(date)
}

actual fun formatInstallDate(epochMillis: Long): String = formatEpoch(epochMillis, "d MMM yyyy")

actual fun formatDateTime(epochMillis: Long): String = formatEpoch(epochMillis, "yyyy-MM-dd HH:mm")

actual fun formatUnlockTime(epochMillis: Long): String = formatEpoch(epochMillis, "MMMM d yyyy, hh:mma")

actual fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000.0).toLong()
