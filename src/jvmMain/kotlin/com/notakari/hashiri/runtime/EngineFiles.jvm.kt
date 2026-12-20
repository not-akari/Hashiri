package com.notakari.hashiri.runtime

internal actual fun readEngineFile(name: String): String {
    val stream = EngineFiles::class.java.getResourceAsStream("/hashiri/$name")
        ?: error("The engine file $name is missing from the build")
    return stream.use { it.readBytes().decodeToString() }
}
