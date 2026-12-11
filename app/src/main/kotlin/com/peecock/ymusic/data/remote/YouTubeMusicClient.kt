package com.peecock.ymusic.data.remote

import com.peecock.ymusic.data.model.AudioQuality
import com.peecock.ymusic.data.model.ContentCountries
import com.peecock.ymusic.data.model.ContentCountry
import com.peecock.ymusic.data.model.MusicSection
import com.peecock.ymusic.data.model.ResolvedMediaStream
import com.peecock.ymusic.data.model.SearchFilter
import com.peecock.ymusic.data.model.Track
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class YouTubeMusicClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(json)
        }
        engine {
            config {
                connectTimeout(10, TimeUnit.SECONDS)
                readTimeout(15, TimeUnit.SECONDS)
                followRedirects(true)
            }
        }
    }

    private val fastStreamClient = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(json)
        }
        engine {
            config {
                connectTimeout(3, TimeUnit.SECONDS)
                readTimeout(4, TimeUnit.SECONDS)
                followRedirects(true)
            }
        }
    }

    private data class CachedStream(
        val stream: ResolvedMediaStream,
        val expiresAtMs: Long
    )

    private val streamCache = ConcurrentHashMap<String, CachedStream>()

    @Volatile
    private var cachedVisitorData: String? = null

    @Volatile
    private var visitorDataFetchedAtMs: Long = 0L

    private val visitorMutex = Mutex()

    private val invidiousInstances = listOf(
        "https://inv.nadeko.net",
        "https://invidious.nerdvpn.de",
        "https://yewtu.be",
        "https://inv.perditum.com",
        "https://invidious.privacyredirect.com",
        "https://invidious.fdn.fr"
    )

    private val pipedInstances = listOf(
        "https://api.piped.private.coffee",
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de",
        "https://pipedapi.leptons.xyz",
        "https://pipedapi.drgns.space"
    )

    private data class InnerTubeClientProfile(
        val label: String,
        val clientNameId: String,
        val clientVersion: String,
        val userAgent: String,
        val origin: String = "https://www.youtube.com",
        val endpoint: String = "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false",
        val buildContext: (visitorData: String?) -> JsonObject
    )

    private val playerProfiles: List<InnerTubeClientProfile> by lazy {
        listOf(
            InnerTubeClientProfile(
                label = "ANDROID_VR",
                clientNameId = "28",
                clientVersion = "1.65.10",
                userAgent = ANDROID_VR_USER_AGENT,
                buildContext = { visitor -> androidVrContext("1.65.10", visitor) }
            ),
            InnerTubeClientProfile(
                label = "IOS",
                clientNameId = "5",
                clientVersion = "20.10.4",
                userAgent = IOS_USER_AGENT,
                buildContext = { visitor -> iosContext(visitor) }
            ),
            InnerTubeClientProfile(
                label = "ANDROID_VR_LEGACY",
                clientNameId = "28",
                clientVersion = "1.43.32",
                userAgent = ANDROID_VR_LEGACY_USER_AGENT,
                buildContext = { visitor -> androidVrContext("1.43.32", visitor) }
            ),
            InnerTubeClientProfile(
                label = "TV_EMBEDDED",
                clientNameId = "85",
                clientVersion = "2.0",
                userAgent = TV_USER_AGENT,
                buildContext = { visitor -> tvEmbeddedContext(visitor) }
            ),
            InnerTubeClientProfile(
                label = "ANDROID",
                clientNameId = "3",
                clientVersion = "20.10.38",
                userAgent = ANDROID_USER_AGENT,
                buildContext = { visitor -> androidContext(visitor) }
            ),
            InnerTubeClientProfile(
                label = "ANDROID_MUSIC",
                clientNameId = "21",
                clientVersion = "8.05.51",
                userAgent = ANDROID_MUSIC_USER_AGENT,
                origin = "https://music.youtube.com",
                endpoint = "https://music.youtube.com/youtubei/v1/player?prettyPrint=false",
                buildContext = { visitor -> androidMusicContext(visitor) }
            ),
            InnerTubeClientProfile(
                label = "WEB_EMBEDDED",
                clientNameId = "56",
                clientVersion = "1.20250310.01.00",
                userAgent = WEB_USER_AGENT,
                buildContext = { visitor -> webEmbeddedContext(visitor) }
            )
        )
    }

    fun invalidateStream(videoId: String) {
        streamCache.keys.removeAll { it.startsWith("${videoId}_") }
    }

    suspend fun loadHomeDiscovery(
        moodQuery: String?,
        preferVideo: Boolean = false,
        countries: List<ContentCountry> = ContentCountries.defaultSelection(),
        regionAwareMood: Boolean = true
    ): List<MusicSection> = withContext(Dispatchers.IO) {
        val activeCountries = countries.ifEmpty { ContentCountries.defaultSelection() }
        val primaryGl = activeCountries.first().code

        if (!moodQuery.isNullOrBlank()) {
            val filter = if (preferVideo) SearchFilter.VIDEOS else SearchFilter.SONGS
            if (preferVideo && activeCountries.size > 1) {
                val perCountry = coroutineScope {
                    activeCountries.take(4).map { country ->
                        async {
                            val tracks = runCatching {
                                search(country.videoQuery, SearchFilter.VIDEOS, country.code)
                            }.getOrDefault(emptyList()).map { it.copy(isVideo = true) }
                            if (tracks.isNotEmpty()) {
                                MusicSection(
                                    title = "${country.name} Music Videos",
                                    subtitle = country.subtitle,
                                    tracks = tracks.take(12)
                                )
                            } else null
                        }
                    }.awaitAll().filterNotNull()
                }
                if (perCountry.isNotEmpty()) return@withContext perCountry
            }

            val effectiveQuery = when {
                preferVideo -> activeCountries.first().videoQuery
                regionAwareMood -> "${activeCountries.first().name} $moodQuery"
                else -> moodQuery
            }
            val moodTracks = search(effectiveQuery, filter, primaryGl).map {
                if (preferVideo) it.copy(isVideo = true) else it
            }
            return@withContext if (moodTracks.isNotEmpty()) {
                listOf(
                    MusicSection(
                        title = if (preferVideo) "${activeCountries.first().name} Music Videos" else "Curated Mix",
                        subtitle = if (preferVideo) "Watch & listen in HD" else activeCountries.joinToString(" • ") { it.name },
                        tracks = moodTracks.take(18)
                    )
                )
            } else {
                emptyList()
            }
        }

        // Parallel region-curated Home discovery (India default + any added countries)
        val sections = coroutineScope {
            val isIndiaOnly = activeCountries.size == 1 && activeCountries.first().code == ContentCountries.DEFAULT_CODE
            if (isIndiaOnly) {
                listOf(
                    async {
                        val tracks = runCatching {
                            search("Bollywood trending hit songs 2025 Arijit Singh Pritam", SearchFilter.SONGS, "IN")
                        }.getOrDefault(emptyList())
                        if (tracks.isNotEmpty()) {
                            MusicSection(
                                title = "Trending in India",
                                subtitle = "Top Hindi & Bollywood hits",
                                tracks = tracks.take(14)
                            )
                        } else null
                    },
                    async {
                        val videos = runCatching {
                            search("new Indian Bollywood Telugu Tamil official music video 2025", SearchFilter.VIDEOS, "IN")
                        }.getOrDefault(emptyList()).map { it.copy(isVideo = true) }
                        if (videos.isNotEmpty()) {
                            MusicSection(
                                title = "Indian Music Videos",
                                subtitle = "Watch & listen in HD",
                                tracks = videos.take(12)
                            )
                        } else null
                    },
                    async {
                        val south = runCatching {
                            search("Telugu Tamil trending hit songs 2025 Anirudh DSP", SearchFilter.SONGS, "IN")
                        }.getOrDefault(emptyList())
                        if (south.isNotEmpty()) {
                            MusicSection(
                                title = "Telugu & Tamil Hits",
                                subtitle = "Tollywood & Kollywood chartbusters",
                                tracks = south.take(12)
                            )
                        } else null
                    },
                    async {
                        val punjabi = runCatching {
                            search("Punjabi hit songs 2025 Diljit Dosanjh Karan Aujla", SearchFilter.SONGS, "IN")
                        }.getOrDefault(emptyList())
                        if (punjabi.isNotEmpty()) {
                            MusicSection(
                                title = "Punjabi & Desi Beats",
                                subtitle = "Top Punjabi & Indie tracks",
                                tracks = punjabi.take(12)
                            )
                        } else null
                    }
                ).awaitAll().filterNotNull()
            } else {
                val jobs = mutableListOf<kotlinx.coroutines.Deferred<MusicSection?>>()
                activeCountries.take(5).forEachIndexed { idx, country ->
                    jobs += async {
                        val tracks = runCatching {
                            search(country.musicQuery, SearchFilter.SONGS, country.code)
                        }.getOrDefault(emptyList())
                        if (tracks.isNotEmpty()) {
                            MusicSection(
                                title = "Trending in ${country.name}",
                                subtitle = country.subtitle,
                                tracks = tracks.take(14)
                            )
                        } else null
                    }
                    if (idx == 0 || activeCountries.size <= 2) {
                        jobs += async {
                            val videos = runCatching {
                                search(country.videoQuery, SearchFilter.VIDEOS, country.code)
                            }.getOrDefault(emptyList()).map { it.copy(isVideo = true) }
                            if (videos.isNotEmpty()) {
                                MusicSection(
                                    title = "${country.name} Music Videos",
                                    subtitle = "Watch & listen in HD",
                                    tracks = videos.take(10)
                                )
                            } else null
                        }
                    }
                }
                jobs.awaitAll().filterNotNull()
            }
        }.toMutableList()

        if (sections.isEmpty()) {
            val browseFallback = runCatching { fetchBrowseSections("FEmusic_home", primaryGl) }.getOrNull().orEmpty()
            sections.addAll(browseFallback)
        }

        sections
    }

    suspend fun search(
        query: String,
        filter: SearchFilter = SearchFilter.SONGS,
        regionCode: String = ContentCountries.DEFAULT_CODE
    ): List<Track> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        val extractedVideoId = extractYouTubeVideoId(trimmed)
        if (extractedVideoId != null) {
            val single = fetchTrackMetadata(extractedVideoId)
            if (single != null) return@withContext listOf(single)
        }

        val innertubeResults = runCatching {
            withTimeoutOrNull(6_000L) { searchInnerTube(trimmed, filter, regionCode) }
        }.getOrNull().orEmpty()

        if (innertubeResults.isNotEmpty()) {
            return@withContext innertubeResults
        }

        for (instance in pipedInstances.take(1)) {
            val pipedResults = runCatching {
                withTimeoutOrNull(3_000L) { searchPiped(instance, trimmed, filter) }
            }.getOrNull()
            if (!pipedResults.isNullOrEmpty()) {
                return@withContext pipedResults
            }
        }

        for (instance in invidiousInstances.take(1)) {
            val invResults = runCatching {
                withTimeoutOrNull(3_000L) { searchInvidious(instance, trimmed, filter) }
            }.getOrNull()
            if (!invResults.isNullOrEmpty()) {
                return@withContext invResults
            }
        }

        emptyList()
    }

    suspend fun fetchRelatedTracks(videoId: String): List<Track> = withContext(Dispatchers.IO) {
        val visitor = getOrFetchVisitorData()
        val body = buildJsonObject {
            put("context", webRemixContext(visitor))
            put("videoId", videoId)
            put("playlistId", "RDAMVM$videoId")
            put("isAudioOnly", true)
        }
        runCatching {
            val responseText = client.post("https://music.youtube.com/youtubei/v1/next?prettyPrint=false") {
                applyWebRemixHeaders(visitor)
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }.bodyAsText()
            val root = json.parseToJsonElement(responseText)
            val tracks = mutableListOf<Track>()
            collectPlaylistPanelTracks(root, tracks)
            tracks.filter { it.id != videoId }.distinctBy { it.id }.take(20)
        }.getOrDefault(emptyList())
    }

    suspend fun fetchTrackMetadata(videoId: String): Track? = withContext(Dispatchers.IO) {
        val visitor = getOrFetchVisitorData()
        val profile = playerProfiles.first()
        val body = buildJsonObject {
            put("context", profile.buildContext(visitor))
            put("videoId", videoId)
        }
        runCatching {
            val text = client.post(profile.endpoint) {
                applyPlayerHeaders(profile, visitor)
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }.bodyAsText()
            val root = json.parseToJsonElement(text).jsonObject
            val details = root["videoDetails"]?.jsonObject ?: return@runCatching null
            val title = details["title"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val author = details["author"]?.jsonPrimitive?.contentOrNull
                ?.removeSuffix(" - Topic")
                ?: "Unknown Artist"
            val lengthSec = details["lengthSeconds"]?.jsonPrimitive?.longOrNull ?: 0L
            Track(
                id = videoId,
                title = title,
                artist = author,
                durationText = if (lengthSec > 0) formatDurationSeconds(lengthSec) else null,
                durationMs = lengthSec * 1000L,
                thumbnailUrl = Track.defaultThumbnailUrl(videoId)
            )
        }.getOrNull()
    }

    suspend fun findAlternateVideoIds(
        title: String,
        artist: String,
        excludeIds: Set<String>
    ): List<String> = withContext(Dispatchers.IO) {
        val queries = listOf(
            "$title $artist lyrics",
            "$title $artist audio"
        )
        val collected = mutableListOf<String>()
        for (q in queries) {
            val results = runCatching {
                withTimeoutOrNull(4_000L) { searchInnerTube(q, SearchFilter.VIDEOS) }
            }.getOrNull().orEmpty()
            results.forEach { track ->
                if (track.id !in excludeIds && track.id !in collected) {
                    collected.add(track.id)
                }
            }
            if (collected.size >= 4) break
        }
        collected
    }

    suspend fun resolveMediaStream(
        videoId: String,
        quality: AudioQuality = AudioQuality.AUTO,
        skipClients: Set<String> = emptySet(),
        maxVideoHeight: Int? = null
    ): Result<ResolvedMediaStream> = withContext(Dispatchers.IO) {
        val cacheKey = "${videoId}_${quality.name}_${maxVideoHeight ?: 0}"
        if (skipClients.isEmpty()) {
            val cached = streamCache[cacheKey]
            if (cached != null && System.currentTimeMillis() < cached.expiresAtMs) {
                return@withContext Result.success(cached.stream)
            }
        }

        val visitor = withTimeoutOrNull(2_000L) { getOrFetchVisitorData() }

        // Fast bounded parallel direct-stream check (~3.8s max) so playback starts immediately
        // via ExoPlayer when available, or hands off cleanly to fallback engines.
        val resolved = withTimeoutOrNull(3_800L) {
            coroutineScope {
                val activeProfiles = playerProfiles
                    .filter { it.label !in skipClients }
                    .take(4)

                val invTasks = if ("INVIDIOUS" !in skipClients) {
                    invidiousInstances.take(3).map { instance ->
                        async {
                            runCatching {
                                resolveViaInvidious(instance, videoId, quality, maxVideoHeight)
                            }.getOrNull()
                        }
                    }
                } else {
                    emptyList()
                }

                val pipedTasks = if ("PIPED" !in skipClients) {
                    pipedInstances.take(3).map { instance ->
                        async {
                            runCatching {
                                resolveViaPiped(instance, videoId, quality, maxVideoHeight)
                            }.getOrNull()
                        }
                    }
                } else {
                    emptyList()
                }

                val tasks = activeProfiles.map { profile ->
                    async {
                        runCatching {
                            resolveViaInnerTubeProfile(videoId, profile, visitor, quality, maxVideoHeight)
                        }.getOrNull()
                    }
                } + invTasks + pipedTasks

                val candidates = tasks.awaitAll().filterNotNull()
                candidates.firstOrNull { it.hasFullVideo } ?: candidates.firstOrNull()
            }
        }

        if (resolved != null) {
            cacheStream(cacheKey, resolved)
            return@withContext Result.success(resolved)
        }

        Result.failure(IllegalStateException("Direct stream unavailable"))
    }

    private fun cacheStream(key: String, stream: ResolvedMediaStream) {
        streamCache[key] = CachedStream(
            stream = stream,
            expiresAtMs = System.currentTimeMillis() + 25L * 60L * 1000L
        )
    }

    private suspend fun getOrFetchVisitorData(): String? {
        val now = System.currentTimeMillis()
        val existing = cachedVisitorData
        if (!existing.isNullOrBlank() && now - visitorDataFetchedAtMs < 4L * 60L * 60L * 1000L) {
            return existing
        }

        return visitorMutex.withLock {
            val currentTime = System.currentTimeMillis()
            val cached = cachedVisitorData
            if (!cached.isNullOrBlank() && currentTime - visitorDataFetchedAtMs < 4L * 60L * 60L * 1000L) {
                return@withLock cached
            }

            // Attempt 1: YouTube Music visitor_id endpoint
            val fromMusic = runCatching {
                val payload = buildJsonObject {
                    put("context", webRemixContext(null))
                }
                val text = fastStreamClient.post("https://music.youtube.com/youtubei/v1/visitor_id?prettyPrint=false") {
                    applyWebRemixHeaders(null)
                    contentType(ContentType.Application.Json)
                    setBody(payload.toString())
                }.bodyAsText()
                val root = json.parseToJsonElement(text).jsonObject
                root["responseContext"]?.jsonObject?.get("visitorData")?.jsonPrimitive?.contentOrNull
            }.getOrNull()

            if (!fromMusic.isNullOrBlank()) {
                cachedVisitorData = fromMusic
                visitorDataFetchedAtMs = currentTime
                return@withLock fromMusic
            }

            // Attempt 2: YouTube sw.js_data endpoint
            val fromSw = runCatching {
                val raw = fastStreamClient.get("https://www.youtube.com/sw.js_data") {
                    header("User-Agent", WEB_USER_AGENT)
                }.bodyAsText()
                val cleaned = raw.removePrefix(")]}'")
                val match = Regex("\"(Cg[a-zA-Z0-9_%\\-]{16,})\"").find(cleaned)
                match?.groupValues?.getOrNull(1)
            }.getOrNull()

            if (!fromSw.isNullOrBlank()) {
                cachedVisitorData = fromSw
                visitorDataFetchedAtMs = currentTime
                return@withLock fromSw
            }

            cachedVisitorData
        }
    }

    private suspend fun resolveViaInnerTubeProfile(
        videoId: String,
        profile: InnerTubeClientProfile,
        visitorData: String?,
        quality: AudioQuality,
        maxVideoHeight: Int? = null
    ): ResolvedMediaStream? {
        val payload = buildJsonObject {
            put("context", profile.buildContext(visitorData))
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }
        val response = fastStreamClient.post(profile.endpoint) {
            applyPlayerHeaders(profile, visitorData)
            contentType(ContentType.Application.Json)
            setBody(payload.toString())
        }
        if (!response.status.isSuccess()) return null

        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val playability = root["playabilityStatus"]?.jsonObject
        val status = playability?.get("status")?.jsonPrimitive?.contentOrNull
        if (status != null && status != "OK" && status != "LIVE_STREAM_OFFLINE") {
            return null
        }

        val streamingData = root["streamingData"]?.jsonObject ?: return null
        return parseStreamingDataObject(
            streamingData = streamingData,
            quality = quality,
            userAgent = profile.userAgent,
            sourceClient = profile.label,
            maxVideoHeight = maxVideoHeight
        )
    }

    private fun parseStreamingDataObject(
        streamingData: JsonObject,
        quality: AudioQuality,
        userAgent: String?,
        sourceClient: String,
        maxVideoHeight: Int? = null
    ): ResolvedMediaStream? {
        val adaptiveFormats = streamingData["adaptiveFormats"]?.jsonArray.orEmpty()
        val progressiveFormats = streamingData["formats"]?.jsonArray.orEmpty()
        val hlsManifestUrl = streamingData["hlsManifestUrl"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.startsWith("http") }

        val audioCandidates = adaptiveFormats.mapNotNull { elem ->
            val obj = elem.jsonObject
            val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (!mime.startsWith("audio/")) return@mapNotNull null
            val url = obj["url"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull
                ?: obj["averageBitrate"]?.jsonPrimitive?.intOrNull
                ?: 128_000
            val codec = when {
                mime.contains("opus", ignoreCase = true) -> "OPUS"
                mime.contains("mp4a", ignoreCase = true) || mime.contains("mp4", ignoreCase = true) -> "AAC"
                else -> "AUDIO"
            }
            val preferBoost = if (mime.contains("mp4", ignoreCase = true)) 1 else 0
            AudioCandidate(url = url, bitrate = bitrate, codec = codec, preferBoost = preferBoost)
        }

        val videoCandidates = adaptiveFormats.mapNotNull { elem ->
            val obj = elem.jsonObject
            val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (!mime.startsWith("video/")) return@mapNotNull null
            val url = obj["url"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            val height = obj["height"]?.jsonPrimitive?.intOrNull ?: 0
            val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: 0
            val isAvc = mime.contains("avc1", ignoreCase = true) || mime.contains("mp4", ignoreCase = true)
            VideoCandidate(
                url = url,
                height = height,
                bitrate = bitrate,
                isAvc = isAvc
            )
        }

        val muxedCandidates = progressiveFormats.mapNotNull { elem ->
            val obj = elem.jsonObject
            val url = obj["url"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            val height = obj["height"]?.jsonPrimitive?.intOrNull ?: 360
            val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: 500_000
            VideoCandidate(url = url, height = height, bitrate = bitrate, isAvc = true)
        }

        val bestAudio = if (audioCandidates.isNotEmpty()) pickBestAudio(audioCandidates, quality) else null
        val bestAdaptiveVideo = if (videoCandidates.isNotEmpty()) pickBestVideo(videoCandidates, quality, maxVideoHeight) else null
        val bestMuxedVideo = if (muxedCandidates.isNotEmpty()) pickBestVideo(muxedCandidates, quality, maxVideoHeight) else null

        val primaryAudioUrl = bestAudio?.url
            ?: bestMuxedVideo?.url
            ?: hlsManifestUrl
            ?: return null

        val bitrateKbps = ((bestAudio?.bitrate ?: 128_000) / 1000).coerceAtLeast(64)
        val codecLabel = when {
            bestAudio != null -> "${bestAudio.codec} • $bitrateKbps kbps"
            hlsManifestUrl != null && bestMuxedVideo == null -> "HLS • Adaptive"
            else -> "MP4 • ${bestMuxedVideo?.height ?: 360}p"
        }

        val videoResLabel = when {
            bestAdaptiveVideo != null && bestAdaptiveVideo.height > 0 -> "${bestAdaptiveVideo.height}p"
            bestMuxedVideo != null && bestMuxedVideo.height > 0 -> "${bestMuxedVideo.height}p"
            hlsManifestUrl != null -> "HD HLS"
            else -> null
        }

        return ResolvedMediaStream(
            audioUrl = primaryAudioUrl,
            videoUrl = bestAdaptiveVideo?.url,
            muxedVideoUrl = bestMuxedVideo?.url,
            hlsManifestUrl = hlsManifestUrl,
            audioCodecLabel = codecLabel,
            audioBitrateKbps = bitrateKbps,
            videoResolutionLabel = videoResLabel,
            userAgent = userAgent,
            sourceClient = sourceClient
        )
    }

    private suspend fun resolveViaInvidious(
        instance: String,
        videoId: String,
        quality: AudioQuality,
        maxVideoHeight: Int? = null
    ): ResolvedMediaStream? {
        val response = fastStreamClient.get("$instance/api/v1/videos/$videoId") {
            parameter("local", "true")
            header("User-Agent", WEB_USER_AGENT)
        }
        if (!response.status.isSuccess()) return null
        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject

        fun normalizeUrl(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            return when {
                raw.startsWith("http://") || raw.startsWith("https://") -> raw
                raw.startsWith("/") -> "$instance$raw"
                else -> null
            }
        }

        val adaptive = root["adaptiveFormats"]?.jsonArray.orEmpty()
        val formatStreams = root["formatStreams"]?.jsonArray.orEmpty()
        val hlsUrl = normalizeUrl(root["hlsUrl"]?.jsonPrimitive?.contentOrNull)

        val audioCandidates = adaptive.mapNotNull { elem ->
            val obj = elem.jsonObject
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (!type.startsWith("audio/")) return@mapNotNull null
            val url = normalizeUrl(obj["url"]?.jsonPrimitive?.contentOrNull) ?: return@mapNotNull null
            val bitrate = obj["bitrate"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                ?: obj["bitrate"]?.jsonPrimitive?.intOrNull
                ?: 128_000
            val codec = if (type.contains("opus", true)) "OPUS" else "AAC"
            AudioCandidate(url = url, bitrate = bitrate, codec = codec, preferBoost = if (type.contains("mp4", true)) 1 else 0)
        }

        val videoCandidates = adaptive.mapNotNull { elem ->
            val obj = elem.jsonObject
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (!type.startsWith("video/")) return@mapNotNull null
            val url = normalizeUrl(obj["url"]?.jsonPrimitive?.contentOrNull) ?: return@mapNotNull null
            val resText = obj["resolution"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val height = resText.removeSuffix("p").toIntOrNull() ?: 0
            val bitrate = obj["bitrate"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            VideoCandidate(url = url, height = height, bitrate = bitrate, isAvc = type.contains("mp4", true))
        }

        val muxedCandidates = formatStreams.mapNotNull { elem ->
            val obj = elem.jsonObject
            val url = normalizeUrl(obj["url"]?.jsonPrimitive?.contentOrNull) ?: return@mapNotNull null
            val resText = obj["resolution"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val height = resText.removeSuffix("p").toIntOrNull() ?: 360
            VideoCandidate(url = url, height = height, bitrate = 500_000, isAvc = true)
        }

        val bestAudio = if (audioCandidates.isNotEmpty()) pickBestAudio(audioCandidates, quality) else null
        val bestVideo = if (videoCandidates.isNotEmpty()) pickBestVideo(videoCandidates, quality, maxVideoHeight) else null
        val bestMuxed = if (muxedCandidates.isNotEmpty()) pickBestVideo(muxedCandidates, quality, maxVideoHeight) else null

        val primaryAudio = bestAudio?.url ?: bestMuxed?.url ?: hlsUrl ?: return null
        val kbps = ((bestAudio?.bitrate ?: 128_000) / 1000).coerceAtLeast(64)
        return ResolvedMediaStream(
            audioUrl = primaryAudio,
            videoUrl = bestVideo?.url,
            muxedVideoUrl = bestMuxed?.url,
            hlsManifestUrl = hlsUrl,
            audioCodecLabel = "${bestAudio?.codec ?: "AAC"} • $kbps kbps",
            audioBitrateKbps = kbps,
            videoResolutionLabel = (bestVideo?.height ?: bestMuxed?.height)?.takeIf { it > 0 }?.let { "${it}p" },
            userAgent = WEB_USER_AGENT,
            sourceClient = "INVIDIOUS"
        )
    }

    private suspend fun resolveViaPiped(
        instance: String,
        videoId: String,
        quality: AudioQuality,
        maxVideoHeight: Int? = null
    ): ResolvedMediaStream? {
        val response = fastStreamClient.get("$instance/streams/$videoId") {
            header("User-Agent", WEB_USER_AGENT)
        }
        if (!response.status.isSuccess()) return null
        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val hlsUrl = root["hls"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }

        val audioCandidates = root["audioStreams"]?.jsonArray.orEmpty().mapNotNull { elem ->
            val obj = elem.jsonObject
            val url = obj["url"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: 128_000
            val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val codec = if (mime.contains("opus", true)) "OPUS" else "AAC"
            AudioCandidate(url = url, bitrate = bitrate, codec = codec, preferBoost = if (mime.contains("mp4", true)) 1 else 0)
        }

        val allVideos = root["videoStreams"]?.jsonArray.orEmpty().mapNotNull { elem ->
            val obj = elem.jsonObject
            val url = obj["url"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            val height = obj["height"]?.jsonPrimitive?.intOrNull
                ?: obj["quality"]?.jsonPrimitive?.contentOrNull?.removeSuffix("p")?.toIntOrNull()
                ?: 360
            val bitrate = obj["bitrate"]?.jsonPrimitive?.intOrNull ?: 0
            val videoOnly = obj["videoOnly"]?.jsonPrimitive?.contentOrNull == "true"
            val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
            Triple(VideoCandidate(url = url, height = height, bitrate = bitrate, isAvc = mime.contains("mp4", true)), videoOnly, mime)
        }

        val adaptiveVideos = allVideos.filter { it.second }.map { it.first }
        val muxedVideos = allVideos.filterNot { it.second }.map { it.first }

        val bestAudio = if (audioCandidates.isNotEmpty()) pickBestAudio(audioCandidates, quality) else null
        val bestVideo = if (adaptiveVideos.isNotEmpty()) pickBestVideo(adaptiveVideos, quality, maxVideoHeight) else null
        val bestMuxed = if (muxedVideos.isNotEmpty()) pickBestVideo(muxedVideos, quality, maxVideoHeight) else null

        val primaryAudio = bestAudio?.url ?: bestMuxed?.url ?: hlsUrl ?: return null
        val kbps = ((bestAudio?.bitrate ?: 128_000) / 1000).coerceAtLeast(64)
        return ResolvedMediaStream(
            audioUrl = primaryAudio,
            videoUrl = bestVideo?.url,
            muxedVideoUrl = bestMuxed?.url,
            hlsManifestUrl = hlsUrl,
            audioCodecLabel = "${bestAudio?.codec ?: "AAC"} • $kbps kbps",
            audioBitrateKbps = kbps,
            videoResolutionLabel = (bestVideo?.height ?: bestMuxed?.height)?.takeIf { it > 0 }?.let { "${it}p" },
            userAgent = WEB_USER_AGENT,
            sourceClient = "PIPED"
        )
    }

    private data class AudioCandidate(
        val url: String,
        val bitrate: Int,
        val codec: String,
        val preferBoost: Int
    )

    private data class VideoCandidate(
        val url: String,
        val height: Int,
        val bitrate: Int,
        val isAvc: Boolean
    )

    private fun pickBestAudio(
        candidates: List<AudioCandidate>,
        quality: AudioQuality
    ): AudioCandidate {
        return when (quality) {
            AudioQuality.HIGH -> candidates.maxWith(
                compareBy<AudioCandidate> { it.bitrate }.thenBy { it.preferBoost }
            )
            AudioQuality.LOW -> candidates.minWith(
                compareBy<AudioCandidate> { it.bitrate }.thenByDescending { it.preferBoost }
            )
            AudioQuality.AUTO -> candidates.minBy { candidate ->
                kotlin.math.abs(candidate.bitrate - 140_000) - (candidate.preferBoost * 15_000)
            }
        }
    }

    private fun pickBestVideo(
        candidates: List<VideoCandidate>,
        quality: AudioQuality,
        maxHeightOverride: Int? = null
    ): VideoCandidate {
        val avcPool = candidates.filter { it.isAvc }.ifEmpty { candidates }
        val maxHeight = maxHeightOverride ?: when (quality) {
            AudioQuality.HIGH -> 2160
            AudioQuality.AUTO -> 1080
            AudioQuality.LOW -> 480
        }
        val preferAnyCodecForUhd = maxHeight > 1080
        val basePool = if (preferAnyCodecForUhd) candidates else avcPool
        val withinCap = basePool.filter { it.height in 1..maxHeight }
        val pool = withinCap.ifEmpty { basePool }
        return pool.maxWith(compareBy<VideoCandidate> { it.height }.thenBy { it.bitrate })
    }

    private suspend fun fetchBrowseSections(
        browseId: String,
        regionCode: String = ContentCountries.DEFAULT_CODE
    ): List<MusicSection> {
        val visitor = getOrFetchVisitorData()
        val body = buildJsonObject {
            put("context", webRemixContext(visitor, regionCode))
            put("browseId", browseId)
        }
        val responseText = client.post("https://music.youtube.com/youtubei/v1/browse?prettyPrint=false") {
            applyWebRemixHeaders(visitor)
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }.bodyAsText()

        val root = json.parseToJsonElement(responseText)
        val sections = mutableListOf<MusicSection>()
        collectShelves(root, sections)
        return sections.filter { it.tracks.isNotEmpty() }.take(6)
    }

    private suspend fun searchInnerTube(
        query: String,
        filter: SearchFilter,
        regionCode: String = ContentCountries.DEFAULT_CODE
    ): List<Track> {
        val visitor = getOrFetchVisitorData()
        val filtered = executeInnerTubeSearch(query, filter.params, regionCode, visitor)
        val rawTracks = if (filtered.isNotEmpty() || filter.params.isEmpty()) {
            filtered
        } else {
            // Automatic unfiltered retry if YouTube rejects or empties a filter param
            executeInnerTubeSearch(query, "", regionCode, visitor)
        }
        return rawTracks
            .map { if (filter == SearchFilter.VIDEOS) it.copy(isVideo = true) else it }
            .distinctBy { it.id }
            .take(30)
    }

    private suspend fun executeInnerTubeSearch(
        query: String,
        params: String,
        regionCode: String,
        visitor: String?
    ): List<Track> {
        val body = buildJsonObject {
            put("context", webRemixContext(visitor, regionCode))
            put("query", query)
            if (params.isNotEmpty()) {
                put("params", params)
            }
        }
        val response = client.post("https://music.youtube.com/youtubei/v1/search?prettyPrint=false") {
            applyWebRemixHeaders(visitor)
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        if (!response.status.isSuccess()) return emptyList()

        val root = json.parseToJsonElement(response.bodyAsText())
        val tracks = mutableListOf<Track>()
        collectResponsiveTrackItems(root, tracks)
        return tracks
    }

    private suspend fun searchPiped(instance: String, query: String, filter: SearchFilter): List<Track> {
        val pipedFilter = if (filter == SearchFilter.VIDEOS) "music_videos" else "music_songs"
        val text = fastStreamClient.get("$instance/search") {
            parameter("q", query)
            parameter("filter", pipedFilter)
            header("User-Agent", WEB_USER_AGENT)
        }.bodyAsText()
        val root = json.parseToJsonElement(text).jsonObject
        val items = root["items"]?.jsonArray.orEmpty()
        return items.mapNotNull { elem ->
            val obj = elem.jsonObject
            val urlPath = obj["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val id = urlPath.substringAfter("v=", "").substringBefore("&").ifBlank { return@mapNotNull null }
            val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val artist = obj["uploaderName"]?.jsonPrimitive?.contentOrNull
                ?.removeSuffix(" - Topic")
                ?: "Unknown Artist"
            val durationSec = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L
            val thumb = obj["thumbnail"]?.jsonPrimitive?.contentOrNull ?: Track.defaultThumbnailUrl(id)
            Track(
                id = id,
                title = title,
                artist = artist,
                durationText = if (durationSec > 0) formatDurationSeconds(durationSec) else null,
                durationMs = durationSec * 1000L,
                thumbnailUrl = thumb,
                isVideo = filter == SearchFilter.VIDEOS
            )
        }
    }

    private suspend fun searchInvidious(instance: String, query: String, filter: SearchFilter): List<Track> {
        val text = fastStreamClient.get("$instance/api/v1/search") {
            parameter("q", query)
            parameter("type", "video")
            header("User-Agent", WEB_USER_AGENT)
        }.bodyAsText()
        val items = json.parseToJsonElement(text).jsonArray
        return items.mapNotNull { elem ->
            val obj = elem.jsonObject
            val id = obj["videoId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val artist = obj["author"]?.jsonPrimitive?.contentOrNull?.removeSuffix(" - Topic") ?: "Unknown Artist"
            val durationSec = obj["lengthSeconds"]?.jsonPrimitive?.longOrNull ?: 0L
            Track(
                id = id,
                title = title,
                artist = artist,
                durationText = if (durationSec > 0) formatDurationSeconds(durationSec) else null,
                durationMs = durationSec * 1000L,
                thumbnailUrl = Track.defaultThumbnailUrl(id),
                isVideo = filter == SearchFilter.VIDEOS
            )
        }.take(25)
    }

    private fun collectShelves(element: JsonElement, out: MutableList<MusicSection>) {
        when (element) {
            is JsonObject -> {
                val carousel = element["musicCarouselShelfRenderer"]?.jsonObject
                if (carousel != null) {
                    val headerTitle = carousel["header"]?.jsonObject
                        ?.get("musicCarouselShelfBasicHeaderRenderer")?.jsonObject
                        ?.get("title")?.let(::extractRunsText)
                        ?: "Featured"
                    val subtitle = carousel["header"]?.jsonObject
                        ?.get("musicCarouselShelfBasicHeaderRenderer")?.jsonObject
                        ?.get("strapline")?.let(::extractRunsText)
                    val tracks = mutableListOf<Track>()
                    carousel["contents"]?.let {
                        collectResponsiveTrackItems(it, tracks)
                        collectTwoRowTrackItems(it, tracks)
                    }
                    val unique = tracks.distinctBy { it.id }
                    if (unique.isNotEmpty()) {
                        out.add(MusicSection(title = headerTitle, subtitle = subtitle, tracks = unique.take(16)))
                    }
                    return
                }
                val shelf = element["musicShelfRenderer"]?.jsonObject
                if (shelf != null) {
                    val title = shelf["title"]?.let(::extractRunsText) ?: "Quick Picks"
                    val tracks = mutableListOf<Track>()
                    shelf["contents"]?.let { collectResponsiveTrackItems(it, tracks) }
                    val unique = tracks.distinctBy { it.id }
                    if (unique.isNotEmpty()) {
                        out.add(MusicSection(title = title, tracks = unique.take(16)))
                    }
                    return
                }
                element.values.forEach { collectShelves(it, out) }
            }
            is JsonArray -> element.forEach { collectShelves(it, out) }
            else -> Unit
        }
    }

    private fun collectResponsiveTrackItems(element: JsonElement, out: MutableList<Track>) {
        when (element) {
            is JsonObject -> {
                val item = element["musicResponsiveListItemRenderer"]?.jsonObject
                if (item != null) {
                    parseResponsiveItem(item)?.let(out::add)
                    return
                }
                element.values.forEach { collectResponsiveTrackItems(it, out) }
            }
            is JsonArray -> element.forEach { collectResponsiveTrackItems(it, out) }
            else -> Unit
        }
    }

    private fun collectTwoRowTrackItems(element: JsonElement, out: MutableList<Track>) {
        when (element) {
            is JsonObject -> {
                val item = element["musicTwoRowItemRenderer"]?.jsonObject
                if (item != null) {
                    parseTwoRowItem(item)?.let(out::add)
                    return
                }
                element.values.forEach { collectTwoRowTrackItems(it, out) }
            }
            is JsonArray -> element.forEach { collectTwoRowTrackItems(it, out) }
            else -> Unit
        }
    }

    private fun collectPlaylistPanelTracks(element: JsonElement, out: MutableList<Track>) {
        when (element) {
            is JsonObject -> {
                val renderer = element["playlistPanelVideoRenderer"]?.jsonObject
                if (renderer != null) {
                    val videoId = renderer["videoId"]?.jsonPrimitive?.contentOrNull
                    val title = renderer["title"]?.let(::extractRunsText)
                    if (!videoId.isNullOrBlank() && !title.isNullOrBlank()) {
                        val artist = renderer["shortBylineText"]?.let(::extractRunsText)
                            ?: renderer["longBylineText"]?.let(::extractRunsText)
                            ?: "Unknown Artist"
                        val durationText = renderer["lengthText"]?.let(::extractRunsText)
                        val thumb = extractBestThumbnail(renderer["thumbnail"])
                            ?: Track.defaultThumbnailUrl(videoId)
                        out.add(
                            Track(
                                id = videoId,
                                title = title,
                                artist = artist.substringBefore(" • ").trim(),
                                durationText = durationText,
                                durationMs = parseDurationMs(durationText),
                                thumbnailUrl = thumb
                            )
                        )
                    }
                    return
                }
                element.values.forEach { collectPlaylistPanelTracks(it, out) }
            }
            is JsonArray -> element.forEach { collectPlaylistPanelTracks(it, out) }
            else -> Unit
        }
    }

    private fun parseResponsiveItem(item: JsonObject): Track? {
        val videoId = item["playlistItemData"]?.jsonObject?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: findFirstVideoId(item)
            ?: return null

        val flexColumns = item["flexColumns"]?.jsonArray.orEmpty()
        val title = flexColumns.getOrNull(0)?.jsonObject
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
            ?.get("text")?.let(::extractRunsText)
            ?: return null

        val secondColRuns = flexColumns.getOrNull(1)?.jsonObject
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
            ?.get("text")?.jsonObject
            ?.get("runs")?.jsonArray.orEmpty()
            .mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull?.trim() }
            .filter { it.isNotEmpty() && it != "•" && it != "·" }

        val isVideoItem = secondColRuns.any {
            it.equals("Video", ignoreCase = true) || it.contains("views", ignoreCase = true)
        }

        val durationRegex = Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$")
        val durationText = secondColRuns.lastOrNull { durationRegex.matches(it) }
            ?: item["fixedColumns"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("musicResponsiveListItemFixedColumnRenderer")?.jsonObject
                ?.get("text")?.let(::extractRunsText)

        val cleanedMeta = secondColRuns.filterNot {
            durationRegex.matches(it) ||
                it.equals("Song", ignoreCase = true) ||
                it.equals("Video", ignoreCase = true) ||
                it.contains("plays", ignoreCase = true) ||
                it.contains("views", ignoreCase = true)
        }
        val artist = cleanedMeta.firstOrNull() ?: "Unknown Artist"
        val album = cleanedMeta.getOrNull(1)
        val thumb = extractBestThumbnail(
            item["thumbnail"]?.jsonObject?.get("musicThumbnailRenderer")?.jsonObject?.get("thumbnail")
        ) ?: Track.defaultThumbnailUrl(videoId)

        return Track(
            id = videoId,
            title = title,
            artist = artist,
            album = album,
            durationText = durationText,
            durationMs = parseDurationMs(durationText),
            thumbnailUrl = thumb,
            isVideo = isVideoItem
        )
    }

    private fun parseTwoRowItem(item: JsonObject): Track? {
        val videoId = item["navigationEndpoint"]?.jsonObject
            ?.get("watchEndpoint")?.jsonObject
            ?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: return null

        val title = item["title"]?.let(::extractRunsText) ?: return null
        val subtitleRaw = item["subtitle"]?.let(::extractRunsText).orEmpty()
        val isVideoItem = subtitleRaw.contains("views", ignoreCase = true) ||
            subtitleRaw.startsWith("Video", ignoreCase = true)
        val subtitle = subtitleRaw
            .split("•", "·")
            .map { it.trim() }
            .firstOrNull {
                it.isNotEmpty() &&
                    !it.equals("Song", ignoreCase = true) &&
                    !it.equals("Video", ignoreCase = true) &&
                    !it.contains("views", ignoreCase = true)
            }
            ?: "Unknown Artist"

        val thumb = extractBestThumbnail(
            item["thumbnailRenderer"]?.jsonObject?.get("musicThumbnailRenderer")?.jsonObject?.get("thumbnail")
        ) ?: Track.defaultThumbnailUrl(videoId)

        return Track(
            id = videoId,
            title = title,
            artist = subtitle,
            thumbnailUrl = thumb,
            isVideo = isVideoItem
        )
    }

    private fun findFirstVideoId(element: JsonElement): String? {
        return when (element) {
            is JsonObject -> {
                val direct = element["videoId"]?.jsonPrimitive?.contentOrNull
                if (!direct.isNullOrBlank() && direct.length == 11) return direct
                element.values.firstNotNullOfOrNull(::findFirstVideoId)
            }
            is JsonArray -> element.firstNotNullOfOrNull(::findFirstVideoId)
            else -> null
        }
    }

    private fun extractRunsText(element: JsonElement): String? {
        val obj = element as? JsonObject ?: return null
        val simple = obj["simpleText"]?.jsonPrimitive?.contentOrNull
        if (!simple.isNullOrBlank()) return simple
        val runs = obj["runs"] as? JsonArray ?: return null
        val joined = runs.mapNotNull { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull }
            .joinToString("")
            .trim()
        return joined.ifEmpty { null }
    }

    private fun extractBestThumbnail(element: JsonElement?): String? {
        val thumbnails = (element as? JsonObject)?.get("thumbnails") as? JsonArray ?: return null
        val raw = thumbnails.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
            ?: return null
        return raw.replace(Regex("=w\\d+-h\\d+"), "=w544-h544")
    }

    private fun HttpRequestBuilder.applyPlayerHeaders(
        profile: InnerTubeClientProfile,
        visitorData: String?
    ) {
        header("User-Agent", profile.userAgent)
        header("Origin", profile.origin)
        header("Referer", "${profile.origin}/")
        header("X-YouTube-Client-Name", profile.clientNameId)
        header("X-YouTube-Client-Version", profile.clientVersion)
        if (!visitorData.isNullOrBlank()) {
            header("X-Goog-Visitor-Id", visitorData)
        }
    }

    private fun HttpRequestBuilder.applyWebRemixHeaders(visitorData: String?) {
        header("User-Agent", WEB_USER_AGENT)
        header("Origin", "https://music.youtube.com")
        header("Referer", "https://music.youtube.com/")
        header("X-YouTube-Client-Name", "67")
        header("X-YouTube-Client-Version", "1.20250310.01.00")
        if (!visitorData.isNullOrBlank()) {
            header("X-Goog-Visitor-Id", visitorData)
        }
    }

    private fun webRemixContext(
        visitorData: String?,
        regionCode: String = ContentCountries.DEFAULT_CODE
    ): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "WEB_REMIX")
            put("clientVersion", "1.20250310.01.00")
            put("hl", "en")
            put("gl", regionCode)
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
    }

    private fun androidVrContext(version: String, visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "ANDROID_VR")
            put("clientVersion", version)
            put("deviceMake", "Oculus")
            put("deviceModel", "Quest 3")
            put("osName", "Android")
            put("osVersion", "12L")
            put("androidSdkVersion", 32)
            put("hl", "en")
            put("gl", ContentCountries.DEFAULT_CODE)
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
    }

    private fun iosContext(visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "IOS")
            put("clientVersion", "20.10.4")
            put("deviceMake", "Apple")
            put("deviceModel", "iPhone16,2")
            put("osName", "iPhone")
            put("osVersion", "18.3.2.22D82")
            put("hl", "en")
            put("gl", ContentCountries.DEFAULT_CODE)
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
    }

    private fun tvEmbeddedContext(visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "TVHTML5_SIMPLY_EMBEDDED_PLAYER")
            put("clientVersion", "2.0")
            put("hl", "en")
            put("gl", "US")
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
        putJsonObject("thirdParty") {
            put("embedUrl", "https://www.youtube.com/")
        }
    }

    private fun androidContext(visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "ANDROID")
            put("clientVersion", "20.10.38")
            put("deviceMake", "Google")
            put("deviceModel", "Pixel 8 Pro")
            put("osName", "Android")
            put("osVersion", "14")
            put("androidSdkVersion", 34)
            put("hl", "en")
            put("gl", "US")
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
    }

    private fun androidMusicContext(visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "ANDROID_MUSIC")
            put("clientVersion", "8.05.51")
            put("deviceMake", "Google")
            put("deviceModel", "Pixel 8 Pro")
            put("osName", "Android")
            put("osVersion", "14")
            put("androidSdkVersion", 34)
            put("hl", "en")
            put("gl", "US")
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
    }

    private fun webEmbeddedContext(visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "WEB_EMBEDDED_PLAYER")
            put("clientVersion", "1.20250310.01.00")
            put("hl", "en")
            put("gl", "US")
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
        putJsonObject("thirdParty") {
            put("embedUrl", "https://www.youtube.com/")
        }
    }

    companion object {
        const val WEB_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
        const val ANDROID_VR_USER_AGENT =
            "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        const val ANDROID_VR_LEGACY_USER_AGENT =
            "com.google.android.apps.youtube.vr.oculus/1.43.32 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        const val IOS_USER_AGENT =
            "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        const val ANDROID_USER_AGENT =
            "com.google.android.youtube/20.10.38 (Linux; U; Android 14; en_US; Pixel 8 Pro Build/UQ1A.240205.004) gzip"
        const val ANDROID_MUSIC_USER_AGENT =
            "com.google.android.apps.youtube.music/8.05.51 (Linux; U; Android 14; en_US; Pixel 8 Pro Build/UQ1A.240205.004) gzip"
        const val TV_USER_AGENT =
            "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version"

        fun extractYouTubeVideoId(input: String): String? {
            val patterns = listOf(
                Regex("(?:youtube\\.com/watch\\?v=|music\\.youtube\\.com/watch\\?v=)([a-zA-Z0-9_-]{11})"),
                Regex("youtu\\.be/([a-zA-Z0-9_-]{11})"),
                Regex("youtube\\.com/shorts/([a-zA-Z0-9_-]{11})")
            )
            for (pattern in patterns) {
                val match = pattern.find(input)
                if (match != null) return match.groupValues[1]
            }
            return null
        }

        fun parseDurationMs(text: String?): Long {
            if (text.isNullOrBlank()) return 0L
            val parts = text.split(":").mapNotNull { it.toLongOrNull() }
            return when (parts.size) {
                2 -> (parts[0] * 60L + parts[1]) * 1000L
                3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1000L
                else -> 0L
            }
        }

        fun formatDurationSeconds(totalSeconds: Long): String {
            val safe = totalSeconds.coerceAtLeast(0L)
            val hours = safe / 3600
            val minutes = (safe % 3600) / 60
            val seconds = safe % 60
            return if (hours > 0) {
                "%d:%02d:%02d".format(hours, minutes, seconds)
            } else {
                "%d:%02d".format(minutes, seconds)
            }
        }
    }
}
