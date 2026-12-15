package edu.cornell.cs.multilist.model

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.timeIntervalSince1970
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecSuccess
import platform.Security.kSecRandomDefault

actual interface JavaSerializable

internal actual val assertionsEnabled: Boolean = false

@OptIn(ExperimentalForeignApi::class)
internal actual fun secureRandomBytes(count: Int): ByteArray {
    val bytes = ByteArray(count)
    if (count == 0) return bytes
    val status = bytes.usePinned { SecRandomCopyBytes(kSecRandomDefault, count.toULong(), it.addressOf(0)) }
    check(status == errSecSuccess) { "The system could not generate random bytes." }
    return bytes
}

/** Formats a month and day in the user's language and order, such as "March 14" or "14 March". */
private val monthDay = NSDateFormatter().apply { setLocalizedDateFormatFromTemplate("MMMMd") }

internal actual fun monthAndDay(millis: Long): String =
    monthDay.stringFromDate(NSDate.dateWithTimeIntervalSince1970(millis / 1000.0))

actual fun currentTimeMillis(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()
