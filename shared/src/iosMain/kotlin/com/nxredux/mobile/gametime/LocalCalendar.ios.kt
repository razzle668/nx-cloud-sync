package com.nxredux.mobile.gametime

import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSDate
import platform.Foundation.NSDateComponents
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970

/** [LocalCalendar] on Foundation [NSCalendar] in the device's current time zone. */
class IosZoneCalendar : LocalCalendar {
    override fun dayStart(ms: Long, days: Int): Long {
        val cal = NSCalendar.currentCalendar
        val date = NSDate.dateWithTimeIntervalSince1970(ms.toDouble() / 1000.0)
        val start = cal.startOfDayForDate(date)
        val shifted = if (days == 0) {
            start
        } else {
            val delta = NSDateComponents().apply { day = days.toLong() }
            cal.dateByAddingComponents(delta, toDate = start, options = 0uL) ?: start
        }
        return (shifted.timeIntervalSince1970 * 1000.0).toLong()
    }

    override fun monthStart(ms: Long): Long {
        val cal = NSCalendar.currentCalendar
        val date = NSDate.dateWithTimeIntervalSince1970(ms.toDouble() / 1000.0)
        val comps = cal.components(NSCalendarUnitYear or NSCalendarUnitMonth, fromDate = date)
        comps.day = 1
        val start = cal.dateFromComponents(comps) ?: date
        return (start.timeIntervalSince1970 * 1000.0).toLong()
    }
}

actual fun systemLocalCalendar(): LocalCalendar = IosZoneCalendar()
