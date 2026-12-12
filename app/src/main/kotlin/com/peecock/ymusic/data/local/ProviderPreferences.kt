package com.peecock.ymusic.data.local

import android.content.Context
import com.peecock.ymusic.data.model.ExtensionRepositoryConfig
import com.peecock.ymusic.data.model.ProviderIds
import com.peecock.ymusic.data.remote.MornyeRegistryClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class ProviderPreferences(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _enabledProviderIds = MutableStateFlow(loadEnabledProviders())
    val enabledProviderIds: StateFlow<Set<String>> = _enabledProviderIds.asStateFlow()

    private val _repositories = MutableStateFlow(loadRepositories())
    val repositories: StateFlow<List<ExtensionRepositoryConfig>> = _repositories.asStateFlow()

    private val _customHifiEndpoint = MutableStateFlow(
        runCatching { prefs.getString(KEY_HIFI_ENDPOINT, "") }.getOrNull().orEmpty()
    )
    val customHifiEndpoint: StateFlow<String> = _customHifiEndpoint.asStateFlow()

    private val _customQobuzEndpoint = MutableStateFlow(
        runCatching { prefs.getString(KEY_QOBUZ_ENDPOINT, "") }.getOrNull().orEmpty()
    )
    val customQobuzEndpoint: StateFlow<String> = _customQobuzEndpoint.asStateFlow()

    fun isProviderEnabled(providerId: String): Boolean =
        providerId in _enabledProviderIds.value

    fun setProviderEnabled(providerId: String, enabled: Boolean) {
        val current = _enabledProviderIds.value.toMutableSet()
        if (enabled) {
            current.add(providerId)
        } else {
            current.remove(providerId)
        }
        _enabledProviderIds.value = current
        runCatching {
            prefs.edit().putStringSet(KEY_ENABLED_PROVIDERS, current).apply()
        }
    }

    fun addRepository(rawInputUrl: String, customName: String? = null): ExtensionRepositoryConfig? {
        val normalized = MornyeRegistryClient.buildRepositoryConfig(rawInputUrl, customName) ?: return null
        val existing = _repositories.value
        if (existing.any { it.rawRegistryUrl.equals(normalized.rawRegistryUrl, ignoreCase = true) }) {
            return normalized
        }
        val updated = existing + normalized
        _repositories.value = updated
        persistCustomRepositories(updated)
        return normalized
    }

    fun removeRepository(repoId: String) {
        val updated = _repositories.value.filterNot { it.id == repoId && !it.isOfficialDefault }
        _repositories.value = updated
        persistCustomRepositories(updated)
    }

    fun saveCustomEndpoints(hifiUrl: String, qobuzUrl: String) {
        val cleanHifi = hifiUrl.trim()
        val cleanQobuz = qobuzUrl.trim()
        _customHifiEndpoint.value = cleanHifi
        _customQobuzEndpoint.value = cleanQobuz
        runCatching {
            prefs.edit()
                .putString(KEY_HIFI_ENDPOINT, cleanHifi)
                .putString(KEY_QOBUZ_ENDPOINT, cleanQobuz)
                .apply()
        }
    }

    fun resetToDefaults() {
        _enabledProviderIds.value = ProviderIds.defaultEnabledIds
        _repositories.value = listOf(MornyeRegistryClient.officialMornyeRepo)
        _customHifiEndpoint.value = ""
        _customQobuzEndpoint.value = ""
        runCatching {
            prefs.edit()
                .putStringSet(KEY_ENABLED_PROVIDERS, ProviderIds.defaultEnabledIds)
                .remove(KEY_CUSTOM_REPOS)
                .remove(KEY_HIFI_ENDPOINT)
                .remove(KEY_QOBUZ_ENDPOINT)
                .apply()
        }
    }

    private fun loadEnabledProviders(): Set<String> {
        val stored = runCatching { prefs.getStringSet(KEY_ENABLED_PROVIDERS, null) }.getOrNull()
        val known = runCatching { prefs.getStringSet(KEY_KNOWN_PROVIDERS, null) }.getOrNull()
        val defaults = ProviderIds.defaultEnabledIds
        if (stored == null) {
            runCatching { prefs.edit().putStringSet(KEY_KNOWN_PROVIDERS, defaults).apply() }
            return defaults
        }
        val merged = stored.toMutableSet()
        val newlyIntroduced = if (known == null) {
            setOf(
                ProviderIds.LIBRETUBE_PIPED,
                ProviderIds.INVIDIOUS_YT,
                ProviderIds.COBALT_YT,
                ProviderIds.HYPERPIPE,
                ProviderIds.ODYSEE_LBRY
            )
        } else {
            defaults - known
        }
        if (newlyIntroduced.isNotEmpty()) {
            merged.addAll(newlyIntroduced)
            runCatching {
                prefs.edit()
                    .putStringSet(KEY_ENABLED_PROVIDERS, merged)
                    .putStringSet(KEY_KNOWN_PROVIDERS, defaults)
                    .apply()
            }
        }
        return merged
    }

    private fun loadRepositories(): List<ExtensionRepositoryConfig> {
        val official = MornyeRegistryClient.officialMornyeRepo
        val storedRaw = runCatching { prefs.getStringSet(KEY_CUSTOM_REPOS, emptySet()) }
            .getOrNull()
            .orEmpty()
        val customRepos = storedRaw.mapNotNull { encoded ->
            val parts = encoded.split("|", limit = 2)
            val url = parts.getOrNull(0)?.trim().orEmpty()
            val name = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
            MornyeRegistryClient.buildRepositoryConfig(url, name)
        }.filterNot {
            it.rawRegistryUrl.equals(official.rawRegistryUrl, ignoreCase = true)
        }
        return listOf(official) + customRepos
    }

    private fun persistCustomRepositories(repos: List<ExtensionRepositoryConfig>) {
        val encoded = repos
            .filterNot { it.isOfficialDefault }
            .map { "${it.repoUrl}|${it.name}" }
            .toSet()
        runCatching {
            prefs.edit().putStringSet(KEY_CUSTOM_REPOS, encoded).apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "mornye_ymusic_prefs"
        private const val KEY_ENABLED_PROVIDERS = "enabled_media_providers"
        private const val KEY_KNOWN_PROVIDERS = "known_media_providers"
        private const val KEY_CUSTOM_REPOS = "custom_extension_repos"
        private const val KEY_HIFI_ENDPOINT = "custom_hifi_endpoint"
        private const val KEY_QOBUZ_ENDPOINT = "custom_qobuz_endpoint"
    }
}
