package edu.cornell.cs.multilist.model

/** An item's due date. Dates are compared only with dates of the same class. */
interface ItemDate {
    /** Return whether this date is earlier than [d]. */
    fun isBefore(d: ItemDate): Boolean

    /** Return whether this date is later than [d]. */
    fun isAfter(d: ItemDate): Boolean

    /** Return a negative number, zero, or a positive number as this date is earlier than, equal to, or later than [d]. */
    fun compareTo(d: ItemDate): Int

    /** Return the date [days] days later. */
    fun plusDays(days: Int): ItemDate

    /** Return this date in milliseconds since the Unix epoch. */
    fun getTimeMillis(): Long
}
