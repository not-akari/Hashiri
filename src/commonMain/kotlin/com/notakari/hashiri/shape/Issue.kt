package com.notakari.hashiri.shape

// How bad a problem in a result is: a failure breaks the app, a warning shows wrong or empty.
public enum class Severity { Fail, Warn, Info }

// One problem found in what a source returned, with where it is.
public data class Issue(val severity: Severity, val path: String, val message: String)

internal class IssueList {
    val items = mutableListOf<Issue>()

    fun fail(path: String, message: String) {
        items += Issue(Severity.Fail, path, message)
    }

    fun warn(path: String, message: String) {
        items += Issue(Severity.Warn, path, message)
    }

    fun info(path: String, message: String) {
        items += Issue(Severity.Info, path, message)
    }
}
