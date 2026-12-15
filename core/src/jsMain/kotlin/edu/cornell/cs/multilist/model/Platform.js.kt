package edu.cornell.cs.multilist.model

actual interface JavaSerializable

internal actual val assertionsEnabled: Boolean = false

/** Unlike crypto.randomUUID, crypto.getRandomValues also works on plain HTTP pages. */
internal actual fun secureRandomBytes(count: Int): ByteArray {
    val values = js("crypto.getRandomValues(new Uint8Array(count))")
    return ByteArray(count) { (values[it] as Number).toInt().toByte() }
}

internal actual fun monthAndDay(millis: Long): String {
    val time = millis.toDouble()
    return js("new Date(time).toLocaleDateString(undefined, { month: 'long', day: 'numeric' })") as String
}

actual fun currentTimeMillis(): Long = (js("Date.now()") as Double).toLong()
