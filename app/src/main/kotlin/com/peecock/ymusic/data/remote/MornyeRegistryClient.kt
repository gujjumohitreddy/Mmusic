package com.peecock.ymusic.data.remote

import com.peecock.ymusic.data.model.ExtensionCategory
import com.peecock.ymusic.data.model.ExtensionRepositoryConfig
import com.peecock.ymusic.data.model.NativeMediaProvider
import com.peecock.ymusic.data.model.ProviderHealthStatus
import com.peecock.ymusic.data.model.ProviderIds
import com.peecock.ymusic.data.model.RegistryExtensionItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Play-Policy compliant Mornye Extension Registry client.
 *
 * Syncs read-only JSON catalog metadata from https://github.com/mornyeapp/Mornye-Extension
 * (and any user-added Mornye-compatible repository URLs) and maps entries to MohiMusic's
 * compiled native Kotlin engines. Zero external scripts or dynamic executable binaries are
 * downloaded or executed at runtime.
 */
class MornyeRegistryClient(
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    data class SyncResult(
        val items: List<RegistryExtensionItem>,
        val syncedFromNetwork: Boolean,
        val statusMessage: String
    )

    data class HealthCheckResult(
        val providerId: String,
        val status: ProviderHealthStatus,
        val latencyMs: Long?
    )

    suspend fun syncRepositories(
        repositories: List<ExtensionRepositoryConfig>
    ): SyncResult = withContext(Dispatchers.IO) {
        val fetched = mutableListOf<RegistryExtensionItem>()
        var networkSuccessCount = 0

        for (repo in repositories) {
            val candidateUrls = buildCandidateRegistryUrls(repo.rawRegistryUrl)
            var parsedForRepo: List<RegistryExtensionItem> = emptyList()
            for (url in candidateUrls) {
                val body = fetchText(url)
                if (!body.isNullOrBlank()) {
                    val items = parseRegistryJson(body, repo.name)
                    if (items.isNotEmpty()) {
                        parsedForRepo = items
                        networkSuccessCount++
                        break
                    }
                }
            }
            fetched.addAll(parsedForRepo)
        }

        val combined = if (fetched.isNotEmpty()) {
            (fetched + builtInCatalogItems).distinctBy { it.id.lowercase() }
        } else {
            builtInCatalogItems
        }

        val message = if (networkSuccessCount > 0) {
            "Synced ${combined.size} extensions from $networkSuccessCount live repository" +
                if (networkSuccessCount > 1) " sources" else " source"
        } else {
            "Using built-in Mornye extension catalog (${combined.size} verified providers)"
        }

        SyncResult(
            items = combined,
            syncedFromNetwork = networkSuccessCount > 0,
            statusMessage = message
        )
    }

    suspend fun checkAllProvidersHealth(
        customHifiUrl: String? = null
    ): Map<String, HealthCheckResult> = withContext(Dispatchers.IO) {
        val probes = listOf(
            ProviderIds.NEWPIPE_YT to "https://www.youtube.com/generate_204",
            ProviderIds.LIBRETUBE_PIPED to OpenYouTubeClients.PIPED_INSTANCES_REGISTRY_URL,
            ProviderIds.INVIDIOUS_YT to OpenYouTubeClients.INVIDIOUS_INSTANCES_REGISTRY_URL,
            ProviderIds.COBALT_YT to "https://cobalt-api.kwiatekmiki.com/",
            ProviderIds.HYPERPIPE to "https://hyperpipeapi.onrender.com/",
            ProviderIds.JIOSAAVN to "https://www.jiosaavn.com/api.php?__call=webapi.get&api_version=4&_format=json",
            ProviderIds.MORNYE_HIFI to (customHifiUrl?.trim()?.takeIf { it.startsWith("http") } ?: "https://api.monochrome.tf/"),
            ProviderIds.YOUTUBE_INNERTUBE to "https://music.youtube.com/generate_204",
            ProviderIds.DAILYMOTION to "https://api.dailymotion.com/videos?limit=1",
            ProviderIds.PEERTUBE to "https://sepiasearch.org/api/v1/search/videos?count=1&search=music",
            ProviderIds.ODYSEE_LBRY to "https://lighthouse.odysee.tv/search?s=music&size=1",
            ProviderIds.VIMEO to "https://vimeo.com/api/oembed.json?url=https://vimeo.com/76979871",
            ProviderIds.NEWPIPE_SC to "https://soundcloud.com/robots.txt",
            ProviderIds.NEWPIPE_BC to "https://bandcamp.com/robots.txt",
            ProviderIds.AUDIUS to "https://api.audius.co",
            ProviderIds.ARCHIVE_ORG to "https://archive.org/services/search/v1/scrape?count=1&q=mediatype:audio",
            ProviderIds.LRCLIB to "https://lrclib.net/api/search?q=melody"
        )

        coroutineScope {
            probes.chunked(4).flatMap { batch ->
                batch.map { (id, url) ->
                    async { probeProvider(id, url) }
                }.awaitAll()
            }.associateBy { it.providerId }
        }
    }

    private fun probeProvider(providerId: String, url: String): HealthCheckResult {
        val startMs = System.currentTimeMillis()
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Android 14; Mobile) MohiMusic/2.0")
                .get()
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val status = when {
                    resp.code in 200..399 -> {
                        if (elapsed > 2_200L) ProviderHealthStatus.DEGRADED else ProviderHealthStatus.ONLINE
                    }
                    resp.code == 403 || resp.code == 405 -> ProviderHealthStatus.ONLINE
                    else -> ProviderHealthStatus.OFFLINE
                }
                HealthCheckResult(providerId = providerId, status = status, latencyMs = elapsed)
            }
        } catch (_: Throwable) {
            HealthCheckResult(providerId = providerId, status = ProviderHealthStatus.OFFLINE, latencyMs = null)
        }
    }

    private fun fetchText(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "MohiMusic/2.0 (Mornye-Compatible)")
                .header("Accept", "application/json, text/plain, */*")
                .get()
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()?.take(512_000)
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun parseRegistryJson(rawJson: String, repoName: String): List<RegistryExtensionItem> {
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() ?: return emptyList()
        val array: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> {
                root["extensions"]?.let { it as? JsonArray }
                    ?: root["sources"]?.let { it as? JsonArray }
                    ?: root["plugins"]?.let { it as? JsonArray }
                    ?: root["items"]?.let { it as? JsonArray }
                    ?: root["registry"]?.let { it as? JsonArray }
                    ?: return emptyList()
            }
            else -> return emptyList()
        }

        return array.mapNotNull { elem ->
            val obj = runCatching { elem.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull
                ?: obj["slug"]?.jsonPrimitive?.contentOrNull
                ?: obj["name"]?.jsonPrimitive?.contentOrNull?.lowercase()?.replace(" ", "-")
                ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull
                ?: obj["title"]?.jsonPrimitive?.contentOrNull
                ?: id
            val version = obj["version"]?.jsonPrimitive?.contentOrNull ?: "1.0.0"
            val description = obj["description"]?.jsonPrimitive?.contentOrNull
                ?: obj["summary"]?.jsonPrimitive?.contentOrNull
                ?: "Mornye ecosystem media provider"
            val author = obj["author"]?.jsonPrimitive?.contentOrNull
                ?: obj["maintainer"]?.jsonPrimitive?.contentOrNull
                ?: "Mornye Community"
            val rawCat = obj["category"]?.jsonPrimitive?.contentOrNull
                ?: obj["type"]?.jsonPrimitive?.contentOrNull
                ?: ""

            val mappedProviderId = mapExtensionIdToNativeProvider(id, name)
            val category = when {
                rawCat.contains("lyric", ignoreCase = true) || id.contains("lyric", ignoreCase = true) || id.contains("lrclib", ignoreCase = true) ->
                    ExtensionCategory.LYRICS
                rawCat.contains("video", ignoreCase = true) ||
                    mappedProviderId in setOf(
                        ProviderIds.NEWPIPE_YT,
                        ProviderIds.LIBRETUBE_PIPED,
                        ProviderIds.INVIDIOUS_YT,
                        ProviderIds.COBALT_YT,
                        ProviderIds.DAILYMOTION,
                        ProviderIds.PEERTUBE,
                        ProviderIds.ODYSEE_LBRY,
                        ProviderIds.VIMEO
                    ) ->
                    ExtensionCategory.VIDEO
                else -> ExtensionCategory.STREAMING
            }

            RegistryExtensionItem(
                id = id,
                name = name,
                version = version,
                description = description,
                author = author,
                category = category,
                repoName = repoName,
                mappedProviderId = mappedProviderId
            )
        }
    }

    companion object {
        const val OFFICIAL_MORNYE_REPO_URL = "https://github.com/mornyeapp/Mornye-Extension"
        const val OFFICIAL_MORNYE_RAW_REGISTRY =
            "https://raw.githubusercontent.com/mornyeapp/Mornye-Extension/main/registry.json"

        val officialMornyeRepo = ExtensionRepositoryConfig(
            id = "mornye_official",
            name = "Mornye Official Extensions",
            repoUrl = OFFICIAL_MORNYE_REPO_URL,
            rawRegistryUrl = OFFICIAL_MORNYE_RAW_REGISTRY,
            isOfficialDefault = true
        )

        fun normalizeRepositoryUrlToRawRegistry(inputUrl: String): String? {
            val trimmed = inputUrl.trim().removeSuffix("/")
            if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) return null

            // Direct JSON URL
            if (trimmed.endsWith(".json", ignoreCase = true)) {
                return trimmed
            }

            // GitHub repository URL -> raw.githubusercontent.com/<owner>/<repo>/main/registry.json
            val ghMatch = Regex("""^https?://github\.com/([^/]+)/([^/]+)(?:/tree/([^/]+))?.*$""", RegexOption.IGNORE_CASE)
                .matchEntire(trimmed)
            if (ghMatch != null) {
                val owner = ghMatch.groupValues[1]
                val repo = ghMatch.groupValues[2].removeSuffix(".git")
                val branch = ghMatch.groupValues[3].ifBlank { "main" }
                return "https://raw.githubusercontent.com/$owner/$repo/$branch/registry.json"
            }

            return "$trimmed/registry.json"
        }

        fun buildRepositoryConfig(inputUrl: String, customName: String? = null): ExtensionRepositoryConfig? {
            val rawUrl = normalizeRepositoryUrlToRawRegistry(inputUrl) ?: return null
            val cleanUrl = inputUrl.trim().removeSuffix("/")
            val derivedName = customName?.trim()?.takeIf { it.isNotEmpty() } ?: run {
                val ghMatch = Regex("""github\.com/([^/]+)/([^/]+)""", RegexOption.IGNORE_CASE)
                    .find(cleanUrl)
                if (ghMatch != null) {
                    "${ghMatch.groupValues[1]}/${ghMatch.groupValues[2].removeSuffix(".git")}"
                } else {
                    cleanUrl.substringAfter("://").substringBefore("/")
                }
            }
            val id = "repo_${rawUrl.hashCode().toUInt()}"
            return ExtensionRepositoryConfig(
                id = id,
                name = derivedName,
                repoUrl = cleanUrl,
                rawRegistryUrl = rawUrl,
                isOfficialDefault = cleanUrl.equals(OFFICIAL_MORNYE_REPO_URL, ignoreCase = true)
            )
        }

        fun buildCandidateRegistryUrls(primaryRawUrl: String): List<String> {
            val urls = linkedSetOf(primaryRawUrl)
            if (primaryRawUrl.endsWith("/registry.json", ignoreCase = true)) {
                val base = primaryRawUrl.removeSuffix("/registry.json")
                urls.add("$base/registry-unified.json")
                if (base.endsWith("/main")) {
                    val masterBase = base.removeSuffix("/main") + "/master"
                    urls.add("$masterBase/registry.json")
                    urls.add("$masterBase/registry-unified.json")
                }
            }
            return urls.toList()
        }

        fun mapExtensionIdToNativeProvider(id: String, name: String): String? {
            val haystack = "$id $name".lowercase()
            return when {
                "cobalt" in haystack -> ProviderIds.COBALT_YT
                "hyperpipe" in haystack -> ProviderIds.HYPERPIPE
                "odysee" in haystack || "lbry" in haystack -> ProviderIds.ODYSEE_LBRY
                "libretube" in haystack || "piped" in haystack -> ProviderIds.LIBRETUBE_PIPED
                "invidious" in haystack || "freetube" in haystack -> ProviderIds.INVIDIOUS_YT
                "jiosaavn" in haystack || "saavn" in haystack -> ProviderIds.JIOSAAVN
                "tidal" in haystack || "monochrome" in haystack || "hifi" in haystack || "qobuz" in haystack -> ProviderIds.MORNYE_HIFI
                "youtube" in haystack || "ytmusic" in haystack || "innertube" in haystack || "newpipe" in haystack -> ProviderIds.NEWPIPE_YT
                "soundcloud" in haystack -> ProviderIds.NEWPIPE_SC
                "bandcamp" in haystack -> ProviderIds.NEWPIPE_BC
                "dailymotion" in haystack -> ProviderIds.DAILYMOTION
                "peertube" in haystack -> ProviderIds.PEERTUBE
                "vimeo" in haystack -> ProviderIds.VIMEO
                "audius" in haystack -> ProviderIds.AUDIUS
                "archive" in haystack -> ProviderIds.ARCHIVE_ORG
                "lrclib" in haystack || "lyric" in haystack -> ProviderIds.LRCLIB
                else -> null
            }
        }

        fun buildNativeProvidersList(
            enabledIds: Set<String>,
            healthMap: Map<String, HealthCheckResult> = emptyMap()
        ): List<NativeMediaProvider> {
            fun item(
                id: String,
                name: String,
                subtitle: String,
                category: ExtensionCategory,
                capabilities: List<String>
            ): NativeMediaProvider {
                val health = healthMap[id]
                return NativeMediaProvider(
                    id = id,
                    name = name,
                    subtitle = subtitle,
                    category = category,
                    capabilities = capabilities,
                    isEnabled = id in enabledIds,
                    healthStatus = health?.status ?: ProviderHealthStatus.IDLE,
                    latencyMs = health?.latencyMs
                )
            }

            return listOf(
                item(
                    id = ProviderIds.NEWPIPE_YT,
                    name = "NewPipe YouTube Engine",
                    subtitle = "TeamNewPipe native JS deobfuscation for exact audio & HD video",
                    category = ExtensionCategory.VIDEO,
                    capabilities = listOf("Audio", "HD Video", "Exact ID")
                ),
                item(
                    id = ProviderIds.LIBRETUBE_PIPED,
                    name = "LibreTube (Piped API)",
                    subtitle = "Open-source LibreTube/Piped multi-instance HD HLS & MP4 client",
                    category = ExtensionCategory.VIDEO,
                    capabilities = listOf("HD HLS", "Muxed MP4", "Exact ID")
                ),
                item(
                    id = ProviderIds.INVIDIOUS_YT,
                    name = "Invidious Video Client",
                    subtitle = "iv-org/invidious health-ranked YouTube proxy & direct HD streams",
                    category = ExtensionCategory.VIDEO,
                    capabilities = listOf("Proxy HD", "Exact ID", "Audio")
                ),
                item(
                    id = ProviderIds.COBALT_YT,
                    name = "Cobalt HD Extractor",
                    subtitle = "imputnet/cobalt multi-instance direct H.264 MP4 & MP3 resolver",
                    category = ExtensionCategory.VIDEO,
                    capabilities = listOf("Direct MP4", "Exact ID", "Audio")
                ),
                item(
                    id = ProviderIds.HYPERPIPE,
                    name = "Hyperpipe Music Client",
                    subtitle = "Open-source Hyperpipe/Piped Music audio streaming backend",
                    category = ExtensionCategory.STREAMING,
                    capabilities = listOf("Exact ID", "Music Audio")
                ),
                item(
                    id = ProviderIds.YOUTUBE_INNERTUBE,
                    name = "YouTube InnerTube Multi-Client",
                    subtitle = "Smart iOS / Android VR / TVHTML5 profile rotation",
                    category = ExtensionCategory.VIDEO,
                    capabilities = listOf("Audio", "HD Video", "Exact ID")
                ),
                item(
                    id = ProviderIds.JIOSAAVN,
                    name = "JioSaavn Audio Engine",
                    subtitle = "Ultra-fast 320 kbps AAC catalog with multi-mirror failover",
                    category = ExtensionCategory.STREAMING,
                    capabilities = listOf("320 kbps AAC", "Instant Start")
                ),
                item(
                    id = ProviderIds.MORNYE_HIFI,
                    name = "Mornye HiFi & Qobuz Engine",
                    subtitle = "Monochrome Tidal HiFi-API & custom Qobuz REST lossless audio",
                    category = ExtensionCategory.STREAMING,
                    capabilities = listOf("FLAC / Hi-Res", "Custom URL")
                ),
                item(
                    id = ProviderIds.DAILYMOTION,
                    name = "Dailymotion HD Video",
                    subtitle = "Full-length synchronized HLS music video fallback",
                    category = ExtensionCategory.VIDEO,
                    capabilities = listOf("HD HLS", "Full Video")
                ),
                item(
                    id = ProviderIds.PEERTUBE,
                    name = "PeerTube Federation",
                    subtitle = "Decentralized SepiaSearch & direct PeerTube HD video streams",
                    category = ExtensionCategory.VIDEO,
                    capabilities = listOf("HLS / MP4", "Decentralized")
                ),
                item(
                    id = ProviderIds.ODYSEE_LBRY,
                    name = "Odysee / LBRY Video",
                    subtitle = "OdyseeTeam decentralized CDN MP4 & HLS video/audio resolver",
                    category = ExtensionCategory.VIDEO,
                    capabilities = listOf("HD Video", "Decentralized")
                ),
                item(
                    id = ProviderIds.VIMEO,
                    name = "Vimeo Video Engine",
                    subtitle = "Official music video progressive & HLS playback",
                    category = ExtensionCategory.VIDEO,
                    capabilities = listOf("HD Video")
                ),
                item(
                    id = ProviderIds.NEWPIPE_SC,
                    name = "SoundCloud Native",
                    subtitle = "NewPipeExtractor SoundCloud track audio resolver",
                    category = ExtensionCategory.STREAMING,
                    capabilities = listOf("MP3 / Opus")
                ),
                item(
                    id = ProviderIds.NEWPIPE_BC,
                    name = "Bandcamp Native",
                    subtitle = "Independent artist & album stream resolver",
                    category = ExtensionCategory.STREAMING,
                    capabilities = listOf("Indie Audio")
                ),
                item(
                    id = ProviderIds.AUDIUS,
                    name = "Audius Open Network",
                    subtitle = "Decentralized 320 kbps MP3 discovery & streaming",
                    category = ExtensionCategory.STREAMING,
                    capabilities = listOf("320 kbps MP3")
                ),
                item(
                    id = ProviderIds.ARCHIVE_ORG,
                    name = "Internet Archive Audio",
                    subtitle = "Open live recordings & lossless archive catalog",
                    category = ExtensionCategory.STREAMING,
                    capabilities = listOf("Open Archive")
                ),
                item(
                    id = ProviderIds.LRCLIB,
                    name = "LRCLIB Synced Lyrics",
                    subtitle = "Time-synced karaoke lyrics & plain text fallback",
                    category = ExtensionCategory.LYRICS,
                    capabilities = listOf("Synced LRC")
                )
            )
        }

        val builtInCatalogItems: List<RegistryExtensionItem> = listOf(
            RegistryExtensionItem(
                id = "newpipe-extractor-native",
                name = "NewPipeExtractor (TeamNewPipe)",
                version = "0.26.0",
                description = "Exact track audio & synchronized HD music videos via compiled TeamNewPipe/NewPipeExtractor.",
                author = "TeamNewPipe / Mornye",
                category = ExtensionCategory.VIDEO,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.NEWPIPE_YT
            ),
            RegistryExtensionItem(
                id = "libretube-piped-client",
                name = "LibreTube (Piped API Client)",
                version = "2.0.0",
                description = "Auto-discovers healthy Piped API instances (LibreTube backend) for smooth HLS & MP4 video playback.",
                author = "LibreTube / TeamPiped",
                category = ExtensionCategory.VIDEO,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.LIBRETUBE_PIPED
            ),
            RegistryExtensionItem(
                id = "invidious-video-client",
                name = "Invidious YouTube Client",
                version = "2.1.0",
                description = "Health-ranked iv-org/invidious instances with automatic local-proxy HD video and audio failover.",
                author = "iv-org / Community",
                category = ExtensionCategory.VIDEO,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.INVIDIOUS_YT
            ),
            RegistryExtensionItem(
                id = "cobalt-direct-extractor",
                name = "Cobalt HD Video & Audio",
                version = "10.0.0",
                description = "Open-source imputnet/cobalt multi-instance direct H.264 MP4 video & MP3 audio streaming.",
                author = "imputnet / Community",
                category = ExtensionCategory.VIDEO,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.COBALT_YT
            ),
            RegistryExtensionItem(
                id = "hyperpipe-music-client",
                name = "Hyperpipe Music Backend",
                version = "1.5.0",
                description = "Open-source Hyperpipe/Piped YouTube Music audio stream resolver.",
                author = "Hyperpipe / Community",
                category = ExtensionCategory.STREAMING,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.HYPERPIPE
            ),
            RegistryExtensionItem(
                id = "odysee-lbry-video",
                name = "Odysee / LBRY Video Network",
                version = "1.2.0",
                description = "Decentralized OdyseeTeam LBRY Lighthouse & CDN MP4/HLS music video streams.",
                author = "OdyseeTeam / Community",
                category = ExtensionCategory.VIDEO,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.ODYSEE_LBRY
            ),
            RegistryExtensionItem(
                id = "jiosaavn-hifi",
                name = "JioSaavn 320k Audio",
                version = "2.1.0",
                description = "Fast, reliable 320/160 kbps AAC playback for Bollywood, Tollywood, Kollywood, Punjabi & global hits.",
                author = "Mornye Ecosystem",
                category = ExtensionCategory.STREAMING,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.JIOSAAVN
            ),
            RegistryExtensionItem(
                id = "tidal-monochrome-hifi",
                name = "Tidal / Monochrome HiFi-API",
                version = "1.8.0",
                description = "Lossless FLAC & high-bitrate AAC audio via Mornye-compatible HiFi-API endpoints.",
                author = "Mornye Ecosystem",
                category = ExtensionCategory.STREAMING,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.MORNYE_HIFI
            ),
            RegistryExtensionItem(
                id = "qobuz-rest-hifi",
                name = "Qobuz REST Hi-Res",
                version = "1.5.0",
                description = "Connect your custom Qobuz REST endpoint for studio-grade FLAC playback.",
                author = "Mornye Ecosystem",
                category = ExtensionCategory.STREAMING,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.MORNYE_HIFI
            ),
            RegistryExtensionItem(
                id = "dailymotion-hd-video",
                name = "Dailymotion HD Video",
                version = "1.4.0",
                description = "Full-length synchronized music video streams when primary video hosts throttle.",
                author = "Mornye Ecosystem",
                category = ExtensionCategory.VIDEO,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.DAILYMOTION
            ),
            RegistryExtensionItem(
                id = "soundcloud-native",
                name = "SoundCloud Extractor",
                version = "1.6.0",
                description = "Independent tracks, remixes, and live sets via native NewPipeExtractor.",
                author = "Mornye Ecosystem",
                category = ExtensionCategory.STREAMING,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.NEWPIPE_SC
            ),
            RegistryExtensionItem(
                id = "lrclib-synced-lyrics",
                name = "LRCLIB Synced Lyrics",
                version = "1.3.0",
                description = "Real-time scrolling lyrics synced to playback position.",
                author = "Mornye Ecosystem",
                category = ExtensionCategory.LYRICS,
                repoName = "Mornye Official Extensions",
                mappedProviderId = ProviderIds.LRCLIB
            )
        )
    }
}
