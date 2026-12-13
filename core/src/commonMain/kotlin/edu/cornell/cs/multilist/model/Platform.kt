package edu.cornell.cs.multilist.model

/**
 * Java's Serializable on the JVM, so that state saved by earlier Android versions can still be
 * read for migration, and an empty marker elsewhere.
 */
expect interface JavaSerializable

/** Whether assertions are enabled: on the JVM, with -ea; never elsewhere. */
internal expect val assertionsEnabled: Boolean

/** Return a new random UUID in canonical form. */
expect fun randomId(): String

/** Return the month and day of [millis], milliseconds since the Unix epoch, in local time, such as "March 14". */
internal expect fun monthAndDay(millis: Long): String

/** Throw AssertionError if assertions are enabled and [condition] is false. */
internal inline fun debugAssert(condition: () -> Boolean) {
    if (assertionsEnabled && !condition()) throw AssertionError("Assertion failed")
}

private val canonicalId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

/** Return whether [id] is a UUID in canonical form: lowercase hexadecimal digits in groups of 8, 4, 4, 4, and 12. */
fun isCanonicalId(id: String): Boolean = canonicalId.matches(id)

/** Return the current time in milliseconds since the Unix epoch. */
expect fun currentTimeMillis(): Long
