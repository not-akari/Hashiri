package com.notakari.hashiri

// The wall clock in milliseconds.
public expect fun nowMillis(): Long

// The SHA-256 of some bytes as lower case hex.
public expect fun sha256Hex(bytes: ByteArray): String
