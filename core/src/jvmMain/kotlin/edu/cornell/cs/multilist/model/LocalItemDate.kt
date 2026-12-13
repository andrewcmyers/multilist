package edu.cornell.cs.multilist.model

import java.io.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** A due date stored as a calendar date. Older checklist files use this class. */
class LocalItemDate internal constructor(private var date: LocalDate) : ItemDate, Serializable {
    /** The calendar date containing [millis], in the zone offset that was current when this class loaded. */
    internal constructor(millis: Long) :
        this(LocalDateTime.from(Instant.ofEpochMilli(millis).atOffset(zone_offset)).toLocalDate())

    override fun isBefore(d: ItemDate): Boolean = compareTo(d) < 0

    override fun isAfter(d: ItemDate): Boolean = compareTo(d) > 0

    override fun plusDays(days: Int): ItemDate = LocalItemDate(localDate().plusDays(days.toLong()))

    /** Compare with another [LocalItemDate]. Every date of another class counts as later than this one. */
    override fun compareTo(d: ItemDate): Int =
        if (d is LocalItemDate) localDate().compareTo(d.localDate()) else -1

    /** Return the month and day, such as "March 14". */
    override fun toString(): String = date.format(date_format)

    /** Return the calendar date. */
    fun localDate(): LocalDate = date

    /** Return 23:59 on this date in the system's current time zone, in milliseconds since the Unix epoch. */
    override fun getTimeMillis(): Long =
        LocalDateTime.of(date, LocalTime.of(23, 59)).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    companion object {
        private const val serialVersionUID = -1520291420027734223L

        /** The system's zone offset when this class loaded. */
        @JvmField
        var zone_offset: ZoneOffset = LocalDateTime.now().atZone(ZoneId.systemDefault()).offset

        internal val date_format: DateTimeFormatter = DateTimeFormatter.ofPattern("MMMM d")
    }
}
