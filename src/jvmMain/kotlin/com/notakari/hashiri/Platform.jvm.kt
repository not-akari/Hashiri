package com.notakari.hashiri

import java.security.MessageDigest

public actual fun nowMillis(): Long = System.currentTimeMillis()

public actual fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
