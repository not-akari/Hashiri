package com.notakari.hashiri.runtime

import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Reads a file the engine carries, such as the cheerio bundle.
internal expect fun readEngineFile(name: String): String

// The scripts every source runs before its own file, compiled once per app start.
internal object EngineFiles {
    class Compiled(val cheerio: ByteArray, val cryptoJs: ByteArray, val prelude: ByteArray)

    private val lock = Mutex()
    private var compiled: Compiled? = null

    suspend fun get(): Compiled = lock.withLock {
        compiled ?: compile().also { compiled = it }
    }

    private fun compile(): Compiled {
        val compiler = QuickJs.create(Dispatchers.Default)
        try {
            return Compiled(
                cheerio = compiler.compile(readEngineFile("cheerio.slim.js"), "cheerio.js"),
                cryptoJs = compiler.compile(readEngineFile("crypto-js.js"), "crypto-js.js"),
                prelude = compiler.compile(readEngineFile("prelude.js"), "prelude.js"),
            )
        } finally {
            compiler.close()
        }
    }
}
