package edu.cornell.cs.multilist.model

/** A due date stored in milliseconds since the Unix epoch. */
class MilliDate(m: Long) : ItemDate, JavaSerializable {
    internal var millis: Long = m

    override fun isBefore(d: ItemDate): Boolean = millis < (d as MilliDate).millis

    override fun isAfter(d: ItemDate): Boolean = millis > (d as MilliDate).millis

    override fun compareTo(d: ItemDate): Int = millis.compareTo((d as MilliDate).millis)

    override fun plusDays(days: Int): ItemDate = MilliDate(millis + days * 86400L * 1000L)

    /** Return the month and day, such as "March 14". */
    override fun toString(): String = monthAndDay(millis)

    override fun getTimeMillis(): Long = millis

    private companion object {
        private const val serialVersionUID = -6412064705166329629L
    }
}
