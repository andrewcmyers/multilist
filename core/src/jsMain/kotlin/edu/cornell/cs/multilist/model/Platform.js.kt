package edu.cornell.cs.multilist.model

actual interface JavaSerializable

internal actual val assertionsEnabled: Boolean = false

/** Return a version 4 UUID. Unlike crypto.randomUUID, crypto.getRandomValues also works on plain HTTP pages. */
actual fun randomId(): String {
    val bytes = js("crypto.getRandomValues(new Uint8Array(16))")
    val hex = StringBuilder()
    for (i in 0 until 16) {
        var byte = (bytes[i] as Number).toInt()
        if (i == 6) byte = (byte and 0x0f) or 0x40 // Version 4.
        if (i == 8) byte = (byte and 0x3f) or 0x80 // The RFC 4122 variant.
        if (i == 4 || i == 6 || i == 8 || i == 10) hex.append('-')
        hex.append("0123456789abcdef"[byte shr 4]).append("0123456789abcdef"[byte and 0x0f])
    }
    return hex.toString()
}

internal actual fun monthAndDay(millis: Long): String {
    val time = millis.toDouble()
    return js("new Date(time).toLocaleDateString(undefined, { month: 'long', day: 'numeric' })") as String
}

actual fun currentTimeMillis(): Long = (js("Date.now()") as Double).toLong()
