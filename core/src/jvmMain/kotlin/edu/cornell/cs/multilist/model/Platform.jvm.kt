package edu.cornell.cs.multilist.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.UUID

actual typealias JavaSerializable = java.io.Serializable

internal actual val assertionsEnabled: Boolean = Item::class.java.desiredAssertionStatus()

actual fun randomId(): String = UUID.randomUUID().toString()

internal actual fun monthAndDay(millis: Long): String = SimpleDateFormat("MMMM d").format(Date(millis))

actual fun currentTimeMillis(): Long = System.currentTimeMillis()
