package com.peecock.ymusic.data.model

object ProviderIds {
    const val NEWPIPE_YT = "NEWPIPE_YT"
    const val JIOSAAVN = "JIOSAAVN"
    const val MORNYE_HIFI = "MORNYE_HIFI"
    const val YOUTUBE_INNERTUBE = "YOUTUBE_INNERTUBE"
    const val DAILYMOTION = "DAILYMOTION"
    const val PEERTUBE = "PEERTUBE"
    const val VIMEO = "VIMEO"
    const val NEWPIPE_SC = "NEWPIPE_SC"
    const val NEWPIPE_BC = "NEWPIPE_BC"
    const val AUDIUS = "AUDIUS"
    const val ARCHIVE_ORG = "ARCHIVE_ORG"
    const val LRCLIB = "LRCLIB"

    val defaultEnabledIds: Set<String> = setOf(
        NEWPIPE_YT,
        JIOSAAVN,
        MORNYE_HIFI,
        YOUTUBE_INNERTUBE,
        DAILYMOTION,
        PEERTUBE,
        VIMEO,
        NEWPIPE_SC,
        NEWPIPE_BC,
        AUDIUS,
        ARCHIVE_ORG,
        LRCLIB
    )
}

enum class ExtensionCategory(val label: String) {
    ALL("All"),
    STREAMING("Audio"),
    VIDEO("Video"),
    LYRICS("Lyrics")
}

enum class ProviderHealthStatus(val label: String) {
    IDLE("Ready"),
    CHECKING("Testing..."),
    ONLINE("Online"),
    DEGRADED("Slow"),
    OFFLINE("Unreachable")
}

data class ExtensionRepositoryConfig(
    val id: String,
    val name: String,
    val repoUrl: String,
    val rawRegistryUrl: String,
    val isOfficialDefault: Boolean = false
)

data class NativeMediaProvider(
    val id: String,
    val name: String,
    val subtitle: String,
    val category: ExtensionCategory,
    val capabilities: List<String>,
    val isEnabled: Boolean = true,
    val healthStatus: ProviderHealthStatus = ProviderHealthStatus.IDLE,
    val latencyMs: Long? = null
)

data class RegistryExtensionItem(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val author: String,
    val category: ExtensionCategory,
    val repoName: String,
    val mappedProviderId: String? = null
)

data class ExtensionsUiState(
    val repositories: List<ExtensionRepositoryConfig> = emptyList(),
    val providers: List<NativeMediaProvider> = emptyList(),
    val catalogItems: List<RegistryExtensionItem> = emptyList(),
    val selectedCategory: ExtensionCategory = ExtensionCategory.ALL,
    val isSyncingRegistry: Boolean = false,
    val isCheckingHealth: Boolean = false,
    val lastSyncedAtMs: Long? = null,
    val syncStatusMessage: String? = null
)
