package edu.cornell.cs.multilist.model

import java.text.SimpleDateFormat
import java.util.Date
import java.security.SecureRandom

actual typealias JavaSerializable = java.io.Serializable

internal actual val assertionsEnabled: Boolean = Item::class.java.desiredAssertionStatus()

private val random = SecureRandom()

internal actual fun secureRandomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

internal actual fun monthAndDay(millis: Long): String = SimpleDateFormat("MMMM d").format(Date(millis))

actual fun currentTimeMillis(): Long = System.currentTimeMillis()
