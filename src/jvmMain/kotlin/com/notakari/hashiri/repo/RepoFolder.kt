package com.notakari.hashiri.repo

import com.notakari.hashiri.sha256Hex
import java.io.File

// A source found on disk: its entry, its file, its category and whether the file matches the listed hash.
public data class LocalSource(val entry: SourceEntry, val file: File?, val category: String? = entry.category) {
    public val code: String? get() = file?.takeIf { it.isFile }?.readText()

    public val folder: File? get() = file?.parentFile

    public fun hashMatches(): Boolean? {
        val want = entry.sha256 ?: return null
        val bytes = file?.takeIf { it.isFile }?.readBytes() ?: return null
        return sha256Hex(bytes).equals(want, ignoreCase = true)
    }
}

// A repository folder with versioning.json at its root and one folder per source, at any depth up to three.
public class RepoFolder(public val root: File) {
    public val indexFile: File get() = File(root, "versioning.json")

    public val index: RepoIndex = RepoIndex.parse(indexFile.readText())

    private val files: Map<String, File> by lazy {
        root.walkTopDown()
            .maxDepth(3)
            .onEnter { it.name != "node_modules" && !it.name.startsWith(".") }
            .filter { it.isFile && it.name == "index.js" && it.parentFile != root }
            .associateBy { it.parentFile.name }
    }

    public val sources: List<LocalSource> by lazy {
        index.sources.map { entry ->
            val file = files[entry.id]
            val folder = file?.parentFile?.parentFile?.takeIf { it != root }?.name
            LocalSource(entry, file, entry.category ?: folder)
        }
    }

    public fun source(id: String): LocalSource? = sources.firstOrNull { it.entry.id == id }

    public companion object {
        public fun isRepo(folder: File): Boolean = File(folder, "versioning.json").isFile
    }
}
