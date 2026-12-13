package edu.cornell.cs.multilist.model

/**
 * Return whether [value] is null. Use this for fields declared non-null that deserialization can
 * leave null, such as fields absent from older saved data, since the compiler may drop a direct
 * null comparison on a non-null type.
 */
internal fun missing(value: Any?): Boolean = value == null
