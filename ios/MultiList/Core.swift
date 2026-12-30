// Names for the shared Kotlin core's classes (MultiListCore, built from core/), some of which
// would otherwise clash with SwiftUI's, and conversions from Kotlin's arrays and boxed numbers.

import MultiListCore

typealias CoreApp = MultiListCore.MultiListApp
typealias CoreView = MultiListCore.View
typealias CoreRow = MultiListCore.Row
typealias CoreRequest = MultiListCore.Request
typealias CoreOutcome = MultiListCore.Outcome
typealias CoreStarted = MultiListCore.Started
typealias CoreAccountStart = MultiListCore.AccountStart
typealias CoreAccountResult = MultiListCore.AccountResult
typealias CoreDueNote = MultiListCore.DueNote
typealias CoreAnnotation = MultiListCore.Annotation

/// Return the elements of a Kotlin array.
func elements<T>(_ array: KotlinArray<T>) -> [T] {
    (0..<array.size).compactMap { array.get(index: $0) }
}

/// Return the elements of a Kotlin IntArray.
func elements(_ array: KotlinIntArray) -> [Int] {
    (0..<array.size).map { Int(array.get(index: $0)) }
}

/// Return a Kotlin IntArray of the [values].
func kotlinIntArray(_ values: [Int]) -> KotlinIntArray {
    let array = KotlinIntArray(size: Int32(values.count))
    for (index, value) in values.enumerated() { array.set(index: Int32(index), value: Int32(value)) }
    return array
}

/// Return a time in milliseconds since the Unix epoch as a Kotlin Double, as the core takes due dates.
func kotlinMillis(_ date: Date?) -> KotlinDouble? {
    date.map { KotlinDouble(value: ($0.timeIntervalSince1970 * 1000).rounded()) }
}

/// Return the Date of a time in milliseconds since the Unix epoch, as the core gives due dates.
func date(_ millis: KotlinDouble?) -> Date? {
    millis.map { Date(timeIntervalSince1970: $0.doubleValue / 1000) }
}

/// Return the message of an error from the core, which is the Kotlin exception's message.
func messageOf(_ error: Error) -> String {
    (error as NSError).localizedDescription
}
