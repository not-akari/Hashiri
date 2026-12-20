package com.notakari.hashiri.repo

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

// One choice of a select or multi select setting.
@Serializable
public data class SettingOption(val value: String, val label: String = value)

// One entry of settingsSchema; a section has only a label.
@Serializable
public data class SettingField(
    val type: String,
    val key: String? = null,
    val label: String = "",
    val default: JsonElement? = null,
    val options: List<SettingOption> = emptyList(),
    val placeholder: String? = null,
    val secure: Boolean = false,
)

// One source as versioning.json lists it.
@Serializable
public data class SourceEntry(
    val id: String,
    val name: String = id,
    val version: String = "",
    val medium: String = "comics",
    val website: String? = null,
    val iconUrl: String? = null,
    val description: String? = null,
    val capabilities: List<String> = emptyList(),
    val language: String? = null,
    val contentRating: String? = null,
    val settingsSchema: List<SettingField> = emptyList(),
    val sha256: String? = null,
    val hosts: List<String>? = null,
    val hostsNote: String? = null,
    val tags: List<String> = emptyList(),
    val status: String? = null,
    val statusNote: String? = null,
    val author: String? = null,
    val authorUrl: String? = null,
    val category: String? = null,
) {
    public val isVideo: Boolean get() = medium == "anime" || "videos" in capabilities
    public val isProse: Boolean get() = medium == "novel"
}

// The versioning.json at the root of a repository.
@Serializable
public data class RepoIndex(
    val repositoryName: String = "",
    val repositoryDescription: String? = null,
    val buildTime: String? = null,
    @SerialName("sources") val sources: List<SourceEntry> = emptyList(),
) {
    public companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        public fun parse(text: String): RepoIndex = json.decodeFromString(serializer(), text)
    }
}
