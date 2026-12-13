package edu.cornell.cs.multilist.model

import java.io.Serializable
import java.text.SimpleDateFormat
import java.util.Date

/** A due date stored in milliseconds since the Unix epoch. */
class MilliDate(m: Long) : ItemDate, Serializable {
    internal var millis: Long = m

    override fun isBefore(d: ItemDate): Boolean = millis < (d as MilliDate).millis

    override fun isAfter(d: ItemDate): Boolean = millis > (d as MilliDate).millis

    override fun compareTo(d: ItemDate): Int = millis.compareTo((d as MilliDate).millis)

    override fun plusDays(days: Int): ItemDate = MilliDate(millis + days * 86400L * 1000L)

    /** Return the month and day, such as "March 14". */
    override fun toString(): String = SimpleDateFormat("MMMM d").format(Date(millis))

    override fun getTimeMillis(): Long = millis

    private companion object {
        private const val serialVersionUID = -6412064705166329629L
    }
}
