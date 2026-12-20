package com.notakari.hashiri.runtime

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Where a file stops being valid JavaScript.
public data class SyntaxProblem(val line: Int?, val column: Int?, val message: String)

// Parses a source file without running it, to show syntax errors while it is being written.
public object SyntaxCheck {
    private val lock = Mutex()
    private var compiler: QuickJs? = null

    public suspend fun javascript(code: String, fileName: String = "index.js"): SyntaxProblem? = lock.withLock {
        val js = compiler ?: QuickJs.create(Dispatchers.Default).also { compiler = it }
        try {
            js.compile(code, fileName)
            null
        } catch (error: QuickJsException) {
            val text = listOfNotNull(error.message, error.stack).joinToString("\n")
            val place = Regex(Regex.escape(fileName) + ":(\\d+)(?::(\\d+))?").find(text)
            SyntaxProblem(place?.groupValues?.get(1)?.toIntOrNull(), place?.groupValues?.get(2)?.toIntOrNull(), error.message?.lines()?.first() ?: "Syntax error")
        }
    }
}
