package com.peecock.ymusic.data.model

import androidx.compose.runtime.Immutable

object ProviderIds {
    const val NEWPIPE_YT = "NEWPIPE_YT"
    const val LIBRETUBE_PIPED = "LIBRETUBE_PIPED"
    const val INVIDIOUS_YT = "INVIDIOUS_YT"
    const val COBALT_YT = "COBALT_YT"
    const val HYPERPIPE = "HYPERPIPE"
    const val JIOSAAVN = "JIOSAAVN"
    const val MORNYE_HIFI = "MORNYE_HIFI"
    const val YOUTUBE_INNERTUBE = "YOUTUBE_INNERTUBE"
    const val DAILYMOTION = "DAILYMOTION"
    const val PEERTUBE = "PEERTUBE"
    const val ODYSEE_LBRY = "ODYSEE_LBRY"
    const val VIMEO = "VIMEO"
    const val NEWPIPE_SC = "NEWPIPE_SC"
    const val NEWPIPE_BC = "NEWPIPE_BC"
    const val AUDIUS = "AUDIUS"
    const val ARCHIVE_ORG = "ARCHIVE_ORG"
    const val LRCLIB = "LRCLIB"

    val defaultEnabledIds: Set<String> = setOf(
        NEWPIPE_YT,
        LIBRETUBE_PIPED,
        INVIDIOUS_YT,
        COBALT_YT,
        HYPERPIPE,
        JIOSAAVN,
        MORNYE_HIFI,
        YOUTUBE_INNERTUBE,
        DAILYMOTION,
        PEERTUBE,
        ODYSEE_LBRY,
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

@Immutable
data class ExtensionRepositoryConfig(
    val id: String,
    val name: String,
    val repoUrl: String,
    val rawRegistryUrl: String,
    val isOfficialDefault: Boolean = false
)

@Immutable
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

@Immutable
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

@Immutable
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
