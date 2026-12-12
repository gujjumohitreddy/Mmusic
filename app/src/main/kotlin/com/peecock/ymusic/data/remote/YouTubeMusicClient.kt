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
import io.ktor.client.request.head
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
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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
import okhttp3.ConnectionPool
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class YouTubeMusicClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val sharedPool = ConnectionPool(16, 5, TimeUnit.MINUTES)

    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(json)
        }
        engine {
            config {
                connectionPool(sharedPool)
                retryOnConnectionFailure(true)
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
                connectionPool(sharedPool)
                retryOnConnectionFailure(true)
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

    private val sourceCooldownUntilMs = ConcurrentHashMap<String, Long>()

    private fun isSourceHealthy(key: String): Boolean {
        val until = sourceCooldownUntilMs[key] ?: return true
        return System.currentTimeMillis() >= until
    }

    private fun markSourceFailed(key: String) {
        sourceCooldownUntilMs[key] = System.currentTimeMillis() + 180_000L
    }

    private fun markSourceSucceeded(key: String) {
        sourceCooldownUntilMs.remove(key)
    }

    private val invidiousInstances = listOf(
        "https://inv.nadeko.net",
        "https://invidious.nerdvpn.de",
        "https://yewtu.be",
        "https://inv.perditum.com",
        "https://invidious.privacyredirect.com",
        "https://invidious.fdn.fr",
        "https://inv.tux.pizza",
        "https://iv.datura.network",
        "https://invidious.protokolla.fi"
    )

    private val pipedInstances = listOf(
        "https://api.piped.private.coffee",
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de",
        "https://pipedapi.leptons.xyz",
        "https://pipedapi.drgns.space",
        "https://pipedapi.r4fo.com",
        "https://pipedapi.in.projectsegfau.lt",
        "https://pipedapi.us.projectsegfau.lt"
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
                label = "TV_EMBEDDED",
                clientNameId = "85",
                clientVersion = "2.0",
                userAgent = TV_USER_AGENT,
                buildContext = { visitor -> tvEmbeddedContext(visitor) }
            ),
            InnerTubeClientProfile(
                label = "ANDROID_VR_LEGACY",
                clientNameId = "28",
                clientVersion = "1.43.32",
                userAgent = ANDROID_VR_LEGACY_USER_AGENT,
                buildContext = { visitor -> androidVrContext("1.43.32", visitor) }
            ),
            InnerTubeClientProfile(
                label = "IOS",
                clientNameId = "5",
                clientVersion = "20.10.4",
                userAgent = IOS_USER_AGENT,
                buildContext = { visitor -> iosContext(visitor) }
            ),
            InnerTubeClientProfile(
                label = "TVHTML5",
                clientNameId = "7",
                clientVersion = "7.20250310.12.00",
                userAgent = TV_USER_AGENT,
                buildContext = { visitor -> tvHtml5Context(visitor) }
            ),
            InnerTubeClientProfile(
                label = "IOS_MUSIC",
                clientNameId = "26",
                clientVersion = "8.05.2",
                userAgent = IOS_MUSIC_USER_AGENT,
                origin = "https://music.youtube.com",
                endpoint = "https://music.youtube.com/youtubei/v1/player?prettyPrint=false",
                buildContext = { visitor -> iosMusicContext(visitor) }
            ),
            InnerTubeClientProfile(
                label = "ANDROID_TESTSUITE",
                clientNameId = "30",
                clientVersion = "1.9",
                userAgent = ANDROID_TESTSUITE_USER_AGENT,
                buildContext = { visitor -> androidTestsuiteContext(visitor) }
            ),
            InnerTubeClientProfile(
                label = "WEB_CREATOR",
                clientNameId = "62",
                clientVersion = "1.20250310.01.00",
                userAgent = WEB_USER_AGENT,
                buildContext = { visitor -> webCreatorContext(visitor) }
            ),
            InnerTubeClientProfile(
                label = "MWEB",
                clientNameId = "2",
                clientVersion = "2.20250310.01.00",
                userAgent = MWEB_USER_AGENT,
                origin = "https://m.youtube.com",
                buildContext = { visitor -> mwebContext(visitor) }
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
            val moodSections = coroutineScope {
                val primaryJob = async {
                    runCatching {
                        search(effectiveQuery, filter, primaryGl)
                    }.getOrDefault(emptyList()).map { if (preferVideo) it.copy(isVideo = true) else it }
                }
                val videoJob = async {
                    val vQuery = if (preferVideo) "$effectiveQuery official video" else "$effectiveQuery official music video"
                    runCatching {
                        search(vQuery, SearchFilter.VIDEOS, primaryGl)
                    }.getOrDefault(emptyList()).map { it.copy(isVideo = true) }
                }
                val primaryTracks = primaryJob.await().distinctBy { it.id }
                val videoTracks = videoJob.await().distinctBy { it.id }
                buildList {
                    if (primaryTracks.isNotEmpty()) {
                        add(
                            MusicSection(
                                title = if (preferVideo) "${activeCountries.first().name} Music Videos" else "Top Picks",
                                subtitle = if (preferVideo) "Watch & listen in HD" else activeCountries.joinToString(" • ") { it.name },
                                tracks = primaryTracks.take(18)
                            )
                        )
                    }
                    val uniqueVideos = videoTracks.filterNot { v -> primaryTracks.take(18).any { it.id == v.id } }
                    if (uniqueVideos.isNotEmpty()) {
                        add(
                            MusicSection(
                                title = if (preferVideo) "More Official Videos" else "Official Music Videos",
                                subtitle = "Full-length HD videos & audio",
                                tracks = uniqueVideos.take(16)
                            )
                        )
                    }
                }
            }
            return@withContext moodSections
        }

        // Parallel region-curated Home discovery (India default + any added countries)
        val sections = coroutineScope {
            val isIndiaOnly = activeCountries.size == 1 && activeCountries.first().code == ContentCountries.DEFAULT_CODE
            if (isIndiaOnly) {
                listOf(
                    async {
                        val tracks = runCatching {
                            search("Bollywood latest trending Hindi hit songs", SearchFilter.SONGS, "IN")
                        }.getOrDefault(emptyList())
                        if (tracks.isNotEmpty()) {
                            MusicSection(
                                title = "Trending in India",
                                subtitle = "Top Hindi & Bollywood hits",
                                tracks = tracks.take(18)
                            )
                        } else null
                    },
                    async {
                        val videos = runCatching {
                            search("Indian Bollywood Telugu Tamil latest official music video", SearchFilter.VIDEOS, "IN")
                        }.getOrDefault(emptyList()).map { it.copy(isVideo = true) }
                        if (videos.isNotEmpty()) {
                            MusicSection(
                                title = "Indian Music Videos",
                                subtitle = "Watch & listen in HD",
                                tracks = videos.take(16)
                            )
                        } else null
                    },
                    async {
                        val south = runCatching {
                            search("Telugu Tamil latest trending hit songs", SearchFilter.SONGS, "IN")
                        }.getOrDefault(emptyList())
                        if (south.isNotEmpty()) {
                            MusicSection(
                                title = "Telugu & Tamil Hits",
                                subtitle = "Tollywood & Kollywood chartbusters",
                                tracks = south.take(18)
                            )
                        } else null
                    },
                    async {
                        val punjabi = runCatching {
                            search("Punjabi latest trending hit songs", SearchFilter.SONGS, "IN")
                        }.getOrDefault(emptyList())
                        if (punjabi.isNotEmpty()) {
                            MusicSection(
                                title = "Punjabi & Desi Beats",
                                subtitle = "Top Punjabi & Indie tracks",
                                tracks = punjabi.take(16)
                            )
                        } else null
                    },
                    async {
                        val romantic = runCatching {
                            search("Indian romantic melodic love hit songs", SearchFilter.SONGS, "IN")
                        }.getOrDefault(emptyList())
                        if (romantic.isNotEmpty()) {
                            MusicSection(
                                title = "Romantic & Melodic",
                                subtitle = "Timeless acoustic & film melodies",
                                tracks = romantic.take(16)
                            )
                        } else null
                    },
                    async {
                        val global = runCatching {
                            search("Global top pop trending hit songs", SearchFilter.SONGS, "IN")
                        }.getOrDefault(emptyList())
                        if (global.isNotEmpty()) {
                            MusicSection(
                                title = "Global Chartbusters",
                                subtitle = "International hits & viral tracks",
                                tracks = global.take(16)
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
                                tracks = tracks.take(18)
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
                                    tracks = videos.take(16)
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
        regionCode: String = ContentCountries.DEFAULT_CODE,
        strictRelevance: Boolean = false
    ): List<Track> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()

        val extractedVideoId = extractYouTubeVideoId(trimmed)
        if (extractedVideoId != null) {
            val single = fetchTrackMetadata(extractedVideoId)
            if (single != null) return@withContext listOf(single)
        }

        val innertubeResults = runCatching {
            withTimeoutOrNull(6_000L) {
                searchInnerTube(trimmed, filter, regionCode, strictRelevance)
            }
        }.getOrNull().orEmpty()

        if (innertubeResults.isNotEmpty()) {
            return@withContext innertubeResults
        }

        for (instance in pipedInstances.take(1)) {
            val pipedResults = runCatching {
                withTimeoutOrNull(3_000L) { searchPiped(instance, trimmed, filter) }
            }.getOrNull()
            if (!pipedResults.isNullOrEmpty()) {
                return@withContext if (strictRelevance) {
                    rankAndFilterSearchResults(trimmed, pipedResults, filter)
                } else {
                    pipedResults
                }
            }
        }

        for (instance in invidiousInstances.take(1)) {
            val invResults = runCatching {
                withTimeoutOrNull(3_000L) { searchInvidious(instance, trimmed, filter) }
            }.getOrNull()
            if (!invResults.isNullOrEmpty()) {
                return@withContext if (strictRelevance) {
                    rankAndFilterSearchResults(trimmed, invResults, filter)
                } else {
                    invResults
                }
            }
        }

        emptyList()
    }

    /**
     * Fetches fast live YouTube search autocomplete suggestions while the user types.
     */
    suspend fun fetchSearchSuggestions(
        query: String,
        regionCode: String = ContentCountries.DEFAULT_CODE
    ): List<String> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@withContext emptyList()
        runCatching {
            withTimeoutOrNull(1_600L) {
                val text = fastStreamClient.get("https://suggestqueries-clients6.google.com/complete/search") {
                    parameter("client", "firefox")
                    parameter("ds", "yt")
                    parameter("hl", "en")
                    parameter("gl", regionCode)
                    parameter("q", trimmed)
                    header("User-Agent", WEB_USER_AGENT)
                }.bodyAsText()
                val root = json.parseToJsonElement(text).jsonArray
                val arr = root.getOrNull(1)?.jsonArray ?: return@withTimeoutOrNull emptyList()
                arr.mapNotNull { elem ->
                    elem.jsonPrimitive.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                }.distinct().take(8)
            }
        }.getOrNull().orEmpty()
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
        maxVideoHeight: Int? = null,
        preferFullVideo: Boolean = false
    ): Result<ResolvedMediaStream> = withContext(Dispatchers.IO) {
        val cacheKey = "${videoId}_${quality.name}_${maxVideoHeight ?: 0}"
        if (skipClients.isEmpty()) {
            val cached = streamCache[cacheKey]
            if (cached != null && System.currentTimeMillis() < cached.expiresAtMs) {
                if (!preferFullVideo || cached.stream.hasFullVideo) {
                    return@withContext Result.success(cached.stream)
                }
            }
        }

        // Fast non-blocking visitor lookup (<= 750ms) so cold starts never stall playback
        val visitor = withTimeoutOrNull(750L) { getOrFetchVisitorData() }

        // Wave 1: Race top 4 healthy InnerTube profiles (ANDROID_VR, TV_EMBEDDED, ANDROID_VR_LEGACY, IOS)
        val wave1: ResolvedMediaStream? = withTimeoutOrNull(3_800L) {
            coroutineScope {
                val eligibleProfiles = playerProfiles.filter { it.label !in skipClients }
                val activeProfiles = (eligibleProfiles.filter { isSourceHealthy(it.label) }
                    .ifEmpty { eligibleProfiles })
                    .take(4)
                if (activeProfiles.isEmpty()) return@coroutineScope null

                val results = Channel<Pair<Boolean, ResolvedMediaStream?>>(Channel.UNLIMITED)
                activeProfiles.forEach { profile ->
                    launch {
                        val stream = withTimeoutOrNull(3_200L) {
                            runCatching {
                                resolveViaInnerTubeProfile(videoId, profile, visitor, quality, maxVideoHeight)
                            }.getOrNull()?.let { sanitizePlayableStream(it, preferFullVideo) }
                        }
                        if (stream != null) markSourceSucceeded(profile.label) else markSourceFailed(profile.label)
                        results.trySend(true to stream)
                    }
                }

                var bestAudioOnly: ResolvedMediaStream? = null
                var received = 0
                while (received < activeProfiles.size) {
                    val entry = withTimeoutOrNull(3_300L) { results.receive() } ?: break
                    received++
                    val next = entry.second
                    if (next != null) {
                        if (!preferFullVideo || next.hasFullVideo) {
                            coroutineContext.cancelChildren()
                            return@coroutineScope next
                        }
                        if (bestAudioOnly == null) bestAudioOnly = next
                    }
                }
                coroutineContext.cancelChildren()
                bestAudioOnly
            }
        }

        if (wave1 != null && (!preferFullVideo || wave1.hasFullVideo)) {
            cacheStream(cacheKey, wave1)
            return@withContext Result.success(wave1)
        }

        // Wave 2: Only if Wave 1 failed (or lacked video), probe top 2 healthy Invidious + 2 Piped mirrors
        val wave2: ResolvedMediaStream? = withTimeoutOrNull(3_800L) {
            coroutineScope {
                val invList = if ("INVIDIOUS" !in skipClients) {
                    (invidiousInstances.filter { isSourceHealthy(it) }.ifEmpty { invidiousInstances }).take(2)
                } else emptyList()

                val pipedList = if ("PIPED" !in skipClients) {
                    (pipedInstances.filter { isSourceHealthy(it) }.ifEmpty { pipedInstances }).take(2)
                } else emptyList()

                val totalTasks = invList.size + pipedList.size
                if (totalTasks == 0) return@coroutineScope null

                val results = Channel<Pair<Boolean, ResolvedMediaStream?>>(Channel.UNLIMITED)
                invList.forEach { instance ->
                    launch {
                        val stream = withTimeoutOrNull(3_400L) {
                            runCatching {
                                resolveViaInvidious(instance, videoId, quality, maxVideoHeight)
                            }.getOrNull()?.let { sanitizePlayableStream(it, preferFullVideo) }
                        }
                        if (stream != null) markSourceSucceeded(instance) else markSourceFailed(instance)
                        results.trySend(true to stream)
                    }
                }
                pipedList.forEach { instance ->
                    launch {
                        val stream = withTimeoutOrNull(3_400L) {
                            runCatching {
                                resolveViaPiped(instance, videoId, quality, maxVideoHeight)
                            }.getOrNull()?.let { sanitizePlayableStream(it, preferFullVideo) }
                        }
                        if (stream != null) markSourceSucceeded(instance) else markSourceFailed(instance)
                        results.trySend(true to stream)
                    }
                }

                var bestAudioOnly: ResolvedMediaStream? = null
                var received = 0
                while (received < totalTasks) {
                    val entry = withTimeoutOrNull(3_500L) { results.receive() } ?: break
                    received++
                    val next = entry.second
                    if (next != null) {
                        if (!preferFullVideo || next.hasFullVideo) {
                            coroutineContext.cancelChildren()
                            return@coroutineScope next
                        }
                        if (bestAudioOnly == null) bestAudioOnly = next
                    }
                }
                coroutineContext.cancelChildren()
                bestAudioOnly
            }
        }

        val resolved = wave2 ?: wave1
        if (resolved != null && (!preferFullVideo || resolved.hasFullVideo)) {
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

    /**
     * Parallel HTTP 200/206 verification & sanitization:
     * Probes HLS, muxed MP4, audio, and video URLs concurrently so if adaptive DASH video returns
     * HTTP 403 (PO-token block) while HLS or progressive MP4 returns 200 OK, the working stream
     * is preserved and handed cleanly to ExoPlayer with zero stall.
     */
    private suspend fun sanitizePlayableStream(
        stream: ResolvedMediaStream,
        preferFullVideo: Boolean
    ): ResolvedMediaStream? = coroutineScope {
        val ua = stream.userAgent ?: ANDROID_VR_USER_AGENT
        if (!preferFullVideo) {
            val audioOk = probeUrlPlayable(stream.audioUrl, ua)
            if (audioOk) return@coroutineScope stream
            val fallbackUrl = stream.hlsManifestUrl ?: stream.muxedVideoUrl
            if (fallbackUrl != null && fallbackUrl != stream.audioUrl && probeUrlPlayable(fallbackUrl, ua)) {
                return@coroutineScope stream.copy(audioUrl = fallbackUrl)
            }
            return@coroutineScope null
        }

        val hlsDeferred = stream.hlsManifestUrl?.let { url -> async { probeUrlPlayable(url, ua) } }
        val muxedDeferred = stream.muxedVideoUrl?.let { url -> async { probeUrlPlayable(url, ua) } }
        val audioDeferred = async { probeUrlPlayable(stream.audioUrl, ua) }
        val videoDeferred = stream.videoUrl?.let { url -> async { probeUrlPlayable(url, ua) } }

        val hlsOk = hlsDeferred?.await() == true
        val muxedOk = muxedDeferred?.await() == true
        val audioOk = audioDeferred.await()
        val videoOk = videoDeferred?.await() == true

        val validHls = if (hlsOk) stream.hlsManifestUrl else null
        val validMuxed = if (muxedOk) stream.muxedVideoUrl else null
        val validVideo = if (videoOk && audioOk) stream.videoUrl else null
        val validAudio = when {
            audioOk -> stream.audioUrl
            validMuxed != null -> validMuxed
            validHls != null -> validHls
            else -> return@coroutineScope null
        }

        if (validHls == null && validMuxed == null && validVideo == null) {
            // Still return audio-only candidate in case caller wants fallback
            return@coroutineScope stream.copy(
                audioUrl = validAudio,
                videoUrl = null,
                muxedVideoUrl = null,
                hlsManifestUrl = null
            )
        }

        stream.copy(
            audioUrl = validAudio,
            videoUrl = validVideo,
            muxedVideoUrl = validMuxed,
            hlsManifestUrl = validHls
        )
    }

    private suspend fun probeUrlPlayable(url: String, userAgent: String, depth: Int = 0): Boolean {
        if (!url.startsWith("http") || depth > 2) return false
        return runCatching {
            withTimeoutOrNull(2_200L) {
                val isHls = url.contains(".m3u8", ignoreCase = true) ||
                    url.contains("/manifest/hls", ignoreCase = true)
                if (isHls) {
                    val resp = fastStreamClient.get(url) {
                        header("User-Agent", userAgent)
                    }
                    if (resp.status.value !in 200..299) return@withTimeoutOrNull false
                    val body = resp.bodyAsText()
                    if (!MediaUrlValidator.isPlayableHlsManifest(resp.headers["Content-Type"], body)) {
                        return@withTimeoutOrNull false
                    }
                    val firstEntry = NewPipeStreamClient.extractFirstHlsEntryUrl(url, body)
                        ?: return@withTimeoutOrNull false
                    if ((firstEntry.contains(".m3u8", ignoreCase = true) || firstEntry.contains("/manifest/hls", ignoreCase = true)) && depth < 2) {
                        probeUrlPlayable(firstEntry, userAgent, depth + 1)
                    } else {
                        probeDirectByteRange(firstEntry, userAgent)
                    }
                } else {
                    probeDirectByteRange(url, userAgent)
                }
            }
        }.getOrNull() == true
    }

    private suspend fun probeDirectByteRange(url: String, userAgent: String): Boolean {
        val rangeResp = fastStreamClient.get(url) {
            header("User-Agent", userAgent)
            header("Range", "bytes=0-1")
        }
        return if (rangeResp.status.value in 200..299) {
            MediaUrlValidator.isPlayableMediaContentType(rangeResp.headers["Content-Type"])
        } else if (rangeResp.status.value == 416 || rangeResp.status.value == 405) {
            val headResp = fastStreamClient.head(url) {
                header("User-Agent", userAgent)
            }
            headResp.status.value in 200..299 &&
                MediaUrlValidator.isPlayableMediaContentType(headResp.headers["Content-Type"])
        } else {
            false
        }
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
            val resolved = when {
                raw.startsWith("http://") || raw.startsWith("https://") -> raw
                raw.startsWith("/") -> "$instance$raw"
                else -> return null
            }
            return if (resolved.startsWith(instance) && !resolved.contains("local=true")) {
                val sep = if (resolved.contains("?")) "&" else "?"
                "${resolved}${sep}local=true"
            } else {
                resolved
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
            val localBoost = if (url.startsWith(instance)) 2 else 0
            AudioCandidate(
                url = url,
                bitrate = bitrate,
                codec = codec,
                preferBoost = localBoost + if (type.contains("mp4", true)) 1 else 0
            )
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

        // IP-independent Invidious local proxy fallback endpoints when direct googlevideo URLs are missing
        val proxiedAudioFallback = "$instance/latest_version?id=$videoId&itag=140&local=true"
        val proxiedMuxedFallback = "$instance/latest_version?id=$videoId&itag=18&local=true"

        val primaryAudio = bestAudio?.url ?: bestMuxed?.url ?: hlsUrl ?: proxiedAudioFallback
        val resolvedMuxed = bestMuxed?.url ?: proxiedMuxedFallback
        val kbps = ((bestAudio?.bitrate ?: 128_000) / 1000).coerceAtLeast(64)
        return ResolvedMediaStream(
            audioUrl = primaryAudio,
            videoUrl = bestVideo?.url,
            muxedVideoUrl = resolvedMuxed,
            hlsManifestUrl = hlsUrl,
            audioCodecLabel = "${bestAudio?.codec ?: "AAC"} • $kbps kbps",
            audioBitrateKbps = kbps,
            videoResolutionLabel = (bestVideo?.height ?: bestMuxed?.height)?.takeIf { it > 0 }?.let { "${it}p" } ?: "360p",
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
            AudioQuality.HIGH -> 1080
            AudioQuality.AUTO -> 720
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
        regionCode: String = ContentCountries.DEFAULT_CODE,
        strictRelevance: Boolean = false
    ): List<Track> = coroutineScope {
        val visitor = withTimeoutOrNull(900L) { getOrFetchVisitorData() }
        val lowerQ = query.lowercase()
        val hasMusicCue = MUSIC_QUERY_CUES.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(lowerQ) }

        if (strictRelevance) {
            val ytMusicDeferred = async {
                runCatching {
                    val primary = executeInnerTubeSearch(query, filter.params, regionCode, visitor)
                    if (primary.isNotEmpty() || filter.params.isEmpty()) {
                        primary
                    } else {
                        executeInnerTubeSearch(query, "", regionCode, visitor)
                    }
                }.getOrDefault(emptyList())
            }
            val webQuery = when {
                filter == SearchFilter.VIDEOS -> if (hasMusicCue) query else "$query official video song"
                hasMusicCue -> query
                else -> "$query song"
            }
            val ytWebDeferred = async {
                runCatching {
                    withTimeoutOrNull(3_200L) { searchYouTubeWeb(webQuery, regionCode, visitor) }
                }.getOrNull().orEmpty()
            }

            val wantsLong = LONG_MIX_QUERY_TERMS.any { lowerQ.contains(it) }
            val ytMusicTracks = ytMusicDeferred.await()
                .map { if (filter == SearchFilter.VIDEOS) it.copy(isVideo = true) else it }
            val ytWebTracks = ytWebDeferred.await()
                .filter { track ->
                    val dur = track.durationMs
                    dur == 0L || (dur >= 35_000L && (wantsLong || dur <= 15L * 60L * 1000L))
                }
                .map { if (filter == SearchFilter.VIDEOS) it.copy(isVideo = true) else it }

            val combined = (ytMusicTracks + ytWebTracks).distinctBy { it.id }
            return@coroutineScope rankAndFilterSearchResults(query, combined, filter).take(30)
        }

        val filtered = executeInnerTubeSearch(query, filter.params, regionCode, visitor)
        val rawTracks = if (filtered.isNotEmpty() || filter.params.isEmpty()) {
            filtered
        } else {
            executeInnerTubeSearch(query, "", regionCode, visitor)
        }

        rawTracks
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
        collectSearchTrackItems(root, tracks)
        return tracks
    }

    private suspend fun searchYouTubeWeb(
        query: String,
        regionCode: String,
        visitor: String?
    ): List<Track> {
        val body = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB")
                    put("clientVersion", "2.20260115.01.00")
                    put("hl", "en")
                    put("gl", regionCode)
                    if (!visitor.isNullOrBlank()) put("visitorData", visitor)
                }
            }
            put("query", query)
        }
        val response = fastStreamClient.post("https://www.youtube.com/youtubei/v1/search?prettyPrint=false") {
            header("User-Agent", WEB_USER_AGENT)
            header("Origin", "https://www.youtube.com")
            header("Referer", "https://www.youtube.com/")
            header("X-YouTube-Client-Name", "1")
            header("X-YouTube-Client-Version", "2.20260115.01.00")
            if (!visitor.isNullOrBlank()) header("X-Goog-Visitor-Id", visitor)
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        if (!response.status.isSuccess()) return emptyList()
        val root = json.parseToJsonElement(response.bodyAsText())
        val tracks = mutableListOf<Track>()
        collectYouTubeWebVideos(root, tracks)
        return tracks.distinctBy { it.id }.take(25)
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

    private fun collectSearchTrackItems(element: JsonElement, out: MutableList<Track>) {
        when (element) {
            is JsonObject -> {
                val card = element["musicCardShelfRenderer"]?.jsonObject
                if (card != null) {
                    parseMusicCardShelf(card)?.let(out::add)
                    card["contents"]?.let { collectSearchResponsiveItems(it, out) }
                    return
                }
                val shelf = element["musicShelfRenderer"]?.jsonObject
                if (shelf != null) {
                    val shelfTitle = shelf["title"]?.let(::extractRunsText)?.lowercase().orEmpty()
                    if (isIgnoredSearchShelf(shelfTitle)) return
                    shelf["contents"]?.let { collectSearchResponsiveItems(it, out) }
                    return
                }
                element.values.forEach { collectSearchTrackItems(it, out) }
            }
            is JsonArray -> element.forEach { collectSearchTrackItems(it, out) }
            else -> Unit
        }
    }

    private fun isIgnoredSearchShelf(shelfTitleLower: String): Boolean {
        if (shelfTitleLower.isBlank()) return false
        return shelfTitleLower.contains("artist") ||
            shelfTitleLower.contains("album") ||
            shelfTitleLower.contains("playlist") ||
            shelfTitleLower.contains("podcast") ||
            shelfTitleLower.contains("episode") ||
            shelfTitleLower.contains("profile") ||
            shelfTitleLower.contains("related") ||
            shelfTitleLower.contains("might also like") ||
            shelfTitleLower.contains("other")
    }

    private fun collectSearchResponsiveItems(element: JsonElement, out: MutableList<Track>) {
        when (element) {
            is JsonObject -> {
                val item = element["musicResponsiveListItemRenderer"]?.jsonObject
                if (item != null) {
                    parseResponsiveItem(item, allowFallbackVideoIdScan = false)?.let(out::add)
                    return
                }
                element.values.forEach { collectSearchResponsiveItems(it, out) }
            }
            is JsonArray -> element.forEach { collectSearchResponsiveItems(it, out) }
            else -> Unit
        }
    }

    private fun parseMusicCardShelf(card: JsonObject): Track? {
        val videoId = card["title"]?.jsonObject?.get("runs")?.jsonArray
            ?.firstOrNull()?.jsonObject
            ?.get("navigationEndpoint")?.jsonObject
            ?.get("watchEndpoint")?.jsonObject
            ?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: card["onTap"]?.jsonObject
                ?.get("watchEndpoint")?.jsonObject
                ?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: card["buttons"]?.jsonArray?.firstNotNullOfOrNull { btn ->
                btn.jsonObject["buttonRenderer"]?.jsonObject
                    ?.get("command")?.jsonObject
                    ?.get("watchEndpoint")?.jsonObject
                    ?.get("videoId")?.jsonPrimitive?.contentOrNull
            }
            ?: return null

        val title = card["title"]?.let(::extractRunsText) ?: return null
        val subtitleRuns = card["subtitle"]?.jsonObject?.get("runs")?.jsonArray.orEmpty()
            .mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull?.trim() }
            .filter { it.isNotEmpty() && it != "•" && it != "·" }

        if (isNonPlayableEntityLabel(subtitleRuns.firstOrNull())) return null

        val isVideoItem = subtitleRuns.any {
            it.equals("Video", ignoreCase = true) || it.contains("views", ignoreCase = true)
        }
        val durationRegex = Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$")
        val durationText = subtitleRuns.lastOrNull { durationRegex.matches(it) }
        val cleanedMeta = subtitleRuns.filterNot {
            durationRegex.matches(it) ||
                it.equals("Song", ignoreCase = true) ||
                it.equals("Video", ignoreCase = true) ||
                it.contains("plays", ignoreCase = true) ||
                it.contains("views", ignoreCase = true)
        }
        val artist = cleanedMeta.firstOrNull() ?: "Unknown Artist"
        val thumb = extractBestThumbnail(
            card["thumbnail"]?.jsonObject?.get("musicThumbnailRenderer")?.jsonObject?.get("thumbnail")
        ) ?: Track.defaultThumbnailUrl(videoId)

        return Track(
            id = videoId,
            title = title,
            artist = artist,
            durationText = durationText,
            durationMs = parseDurationMs(durationText),
            thumbnailUrl = thumb,
            isVideo = isVideoItem
        )
    }

    private fun collectYouTubeWebVideos(element: JsonElement, out: MutableList<Track>) {
        when (element) {
            is JsonObject -> {
                val renderer = element["videoRenderer"]?.jsonObject
                if (renderer != null) {
                    val videoId = renderer["videoId"]?.jsonPrimitive?.contentOrNull
                    val title = renderer["title"]?.let(::extractRunsText)
                    val durationText = renderer["lengthText"]?.let(::extractRunsText)
                    // Skip live streams / premieres with no fixed duration
                    if (!videoId.isNullOrBlank() && videoId.length == 11 &&
                        !title.isNullOrBlank() && !durationText.isNullOrBlank() &&
                        !durationText.contains("LIVE", ignoreCase = true)
                    ) {
                        val artist = (renderer["ownerText"]?.let(::extractRunsText)
                            ?: renderer["longBylineText"]?.let(::extractRunsText)
                            ?: "Unknown Artist")
                            .removeSuffix(" - Topic")
                            .trim()
                        val thumb = extractBestThumbnail(renderer["thumbnail"])
                            ?: Track.defaultThumbnailUrl(videoId)
                        out.add(
                            Track(
                                id = videoId,
                                title = title,
                                artist = artist,
                                durationText = durationText,
                                durationMs = parseDurationMs(durationText),
                                thumbnailUrl = thumb,
                                isVideo = true
                            )
                        )
                    }
                    return
                }
                element.values.forEach { collectYouTubeWebVideos(it, out) }
            }
            is JsonArray -> element.forEach { collectYouTubeWebVideos(it, out) }
            else -> Unit
        }
    }

    private fun collectResponsiveTrackItems(element: JsonElement, out: MutableList<Track>) {
        when (element) {
            is JsonObject -> {
                val item = element["musicResponsiveListItemRenderer"]?.jsonObject
                if (item != null) {
                    parseResponsiveItem(item, allowFallbackVideoIdScan = false)?.let(out::add)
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

    private fun isNonPlayableEntityLabel(firstSubtitleRun: String?): Boolean {
        val label = firstSubtitleRun?.trim()?.lowercase() ?: return false
        return label == "album" ||
            label == "single" ||
            label == "ep" ||
            label == "artist" ||
            label == "playlist" ||
            label == "podcast" ||
            label == "episode" ||
            label == "profile" ||
            label == "station" ||
            label == "channel"
    }

    private fun extractDirectWatchVideoId(item: JsonObject): String? {
        item["playlistItemData"]?.jsonObject?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.length == 11 }
            ?.let { return it }

        item["overlay"]?.jsonObject
            ?.get("musicItemThumbnailOverlayRenderer")?.jsonObject
            ?.get("content")?.jsonObject
            ?.get("musicPlayButtonRenderer")?.jsonObject
            ?.get("playNavigationEndpoint")?.jsonObject
            ?.get("watchEndpoint")?.jsonObject
            ?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.length == 11 }
            ?.let { return it }

        val firstFlexRuns = item["flexColumns"]?.jsonArray?.getOrNull(0)?.jsonObject
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
            ?.get("text")?.jsonObject
            ?.get("runs")?.jsonArray.orEmpty()
        for (run in firstFlexRuns) {
            val vid = run.jsonObject["navigationEndpoint"]?.jsonObject
                ?.get("watchEndpoint")?.jsonObject
                ?.get("videoId")?.jsonPrimitive?.contentOrNull
            if (!vid.isNullOrBlank() && vid.length == 11) return vid
        }
        return null
    }

    private fun parseResponsiveItem(
        item: JsonObject,
        allowFallbackVideoIdScan: Boolean = false
    ): Track? {
        val flexColumns = item["flexColumns"]?.jsonArray.orEmpty()
        val title = flexColumns.getOrNull(0)?.jsonObject
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
            ?.get("text")?.let(::extractRunsText)
            ?: return null

        val secondColRunObjects = flexColumns.getOrNull(1)?.jsonObject
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
            ?.get("text")?.jsonObject
            ?.get("runs")?.jsonArray.orEmpty()
            .mapNotNull { it as? JsonObject }

        val secondColRuns = secondColRunObjects
            .mapNotNull { it["text"]?.jsonPrimitive?.contentOrNull?.trim() }
            .filter { it.isNotEmpty() && it != "•" && it != "·" }

        // Never treat Albums, Artists, Playlists, or Podcasts as playable song rows
        if (isNonPlayableEntityLabel(secondColRuns.firstOrNull())) return null

        val videoId = extractDirectWatchVideoId(item)
            ?: (if (allowFallbackVideoIdScan) findFirstVideoId(item) else null)
            ?: return null

        val isVideoItem = secondColRuns.any {
            it.equals("Video", ignoreCase = true) || it.contains("views", ignoreCase = true)
        }

        val durationRegex = Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$")
        val durationText = secondColRuns.lastOrNull { durationRegex.matches(it) }
            ?: item["fixedColumns"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("musicResponsiveListItemFixedColumnRenderer")?.jsonObject
                ?.get("text")?.let(::extractRunsText)

        // Extract exact artist(s) & album/movie soundtrack using YouTube Music pageType metadata
        val parsedArtists = mutableListOf<String>()
        var parsedAlbum: String? = null
        val fallbackMeta = mutableListOf<String>()

        for (runObj in secondColRunObjects) {
            val text = runObj["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (text.isEmpty() ||
                text == "•" || text == "·" || text == "," || text == "&" || text == "-" ||
                durationRegex.matches(text) ||
                text.equals("Song", ignoreCase = true) ||
                text.equals("Video", ignoreCase = true) ||
                text.contains("plays", ignoreCase = true) ||
                text.contains("views", ignoreCase = true)
            ) {
                continue
            }
            val pageType = runObj["navigationEndpoint"]?.jsonObject
                ?.get("browseEndpoint")?.jsonObject
                ?.get("browseEndpointContextSupportedConfigs")?.jsonObject
                ?.get("browseEndpointContextMusicConfig")?.jsonObject
                ?.get("pageType")?.jsonPrimitive?.contentOrNull

            when (pageType) {
                "MUSIC_PAGE_TYPE_ALBUM" -> if (parsedAlbum == null) parsedAlbum = text
                "MUSIC_PAGE_TYPE_ARTIST", "MUSIC_PAGE_TYPE_USER_CHANNEL" -> parsedArtists.add(text)
                else -> fallbackMeta.add(text)
            }
        }

        val artist = when {
            parsedArtists.isNotEmpty() -> parsedArtists.distinct().joinToString(", ")
            fallbackMeta.isNotEmpty() -> fallbackMeta.first()
            else -> "Unknown Artist"
        }
        val album = parsedAlbum ?: fallbackMeta.lastOrNull()?.takeIf { candidate ->
            !candidate.equals(artist, ignoreCase = true) && parsedArtists.none { it.equals(candidate, ignoreCase = true) }
        }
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
                element.entries.firstNotNullOfOrNull { (k, v) ->
                    // Never scrape unrelated radio seed videoIds from overflow menus
                    if (k == "menu" || k == "menuRenderer") null else findFirstVideoId(v)
                }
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

    private fun webCreatorContext(visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "WEB_CREATOR")
            put("clientVersion", "1.20250310.01.00")
            put("hl", "en")
            put("gl", ContentCountries.DEFAULT_CODE)
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
    }

    private fun mwebContext(visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "MWEB")
            put("clientVersion", "2.20250310.01.00")
            put("hl", "en")
            put("gl", ContentCountries.DEFAULT_CODE)
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
    }

    private fun androidTestsuiteContext(visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "ANDROID_TESTSUITE")
            put("clientVersion", "1.9")
            put("deviceMake", "Google")
            put("deviceModel", "Pixel 8 Pro")
            put("osName", "Android")
            put("osVersion", "14")
            put("androidSdkVersion", 34)
            put("hl", "en")
            put("gl", ContentCountries.DEFAULT_CODE)
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
    }

    private fun tvHtml5Context(visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "TVHTML5")
            put("clientVersion", "7.20250310.12.00")
            put("hl", "en")
            put("gl", ContentCountries.DEFAULT_CODE)
            if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
        }
    }

    private fun iosMusicContext(visitorData: String?): JsonObject = buildJsonObject {
        putJsonObject("client") {
            put("clientName", "IOS_MUSIC")
            put("clientVersion", "8.05.2")
            put("deviceMake", "Apple")
            put("deviceModel", "iPhone16,2")
            put("osName", "iPhone")
            put("osVersion", "18.3.2.22D82")
            put("hl", "en")
            put("gl", ContentCountries.DEFAULT_CODE)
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
        const val MWEB_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"
        const val ANDROID_VR_USER_AGENT =
            "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        const val ANDROID_VR_LEGACY_USER_AGENT =
            "com.google.android.apps.youtube.vr.oculus/1.43.32 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        const val ANDROID_TESTSUITE_USER_AGENT =
            "com.google.android.youtube/1.9 (Linux; U; Android 14; en_US; Pixel 8 Pro Build/UQ1A.240205.004) gzip"
        const val IOS_USER_AGENT =
            "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        const val IOS_MUSIC_USER_AGENT =
            "com.google.ios.youtubemusic/8.05.2 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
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

        private val SEARCH_STOPWORDS = setOf(
            "the", "and", "for", "from", "song", "songs", "full", "video", "audio",
            "official", "music", "hd", "4k", "new", "latest", "best", "hit", "hits",
            "movie", "film", "ost", "soundtrack", "lyrical", "lyrics"
        )

        private val MUSIC_QUERY_CUES = setOf(
            "song", "songs", "video", "music", "audio", "lyrical", "lyrics",
            "ost", "theme", "bgm", "soundtrack", "jukebox", "remix", "cover"
        )

        private val UNWANTED_VARIANT_TERMS = setOf(
            "remix", "slowed", "reverb", "lofi", "mashup", "karaoke", "8d",
            "ringtone", "status", "shorts", "reaction", "instrumental", "cover", "dj"
        )

        private val NON_MUSIC_VIDEO_TERMS = listOf(
            "full movie", "official trailer", "movie trailer", "trailer", "teaser",
            "comedy scene", "fight scene", "action scene", "emotional scene", "deleted scene",
            "climax scene", "climax", "dialogue", "interview", "movie review", "review",
            "public talk", "making of", "press meet", "pre release", "audio launch",
            "success meet", "speech", "vlog", "episode", "news", "roast", "troll",
            "gameplay", "whatsapp status", "short film", "behind the scenes",
            "glimpse", "explained", "box office", "day 1 collection"
        )

        private val LONG_MIX_QUERY_TERMS = setOf(
            "jukebox", "album", "playlist", "nonstop", "podcast", "mix",
            "mashup", "live", "concert", "medley", "collection", "hour"
        )

        internal data class SearchRelevance(
            val score: Int,
            val matchedTokenRatio: Float,
            val phraseMatched: Boolean,
            val strongMatch: Boolean,
            val isNonMusicSpam: Boolean = false
        )

        private fun normalizeSearchText(text: String): String =
            text.lowercase()
                .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()

        internal fun computeSearchRelevance(
            query: String,
            track: Track,
            filter: SearchFilter
        ): SearchRelevance {
            val normQuery = normalizeSearchText(query)
            if (normQuery.isBlank()) {
                return SearchRelevance(score = 0, matchedTokenRatio = 0f, phraseMatched = false, strongMatch = false)
            }

            val rawQueryTokens = normQuery.split(" ").filter { it.isNotBlank() }
            val meaningfulQueryTokens = rawQueryTokens
                .filter { it.length >= 2 && it !in SEARCH_STOPWORDS }
                .ifEmpty { rawQueryTokens }
            val coreQueryPhrase = meaningfulQueryTokens.joinToString(" ")

            val cleanTitle = JioSaavnClient.cleanTrackTitle(track.title)
            val normTitle = normalizeSearchText(cleanTitle)
            val normRawTitle = normalizeSearchText(track.title)
            val normArtist = normalizeSearchText(track.artist)
            val normAlbum = normalizeSearchText(track.album.orEmpty())
            val normCombined = "$normRawTitle $normArtist $normAlbum".trim()

            // Flag non-music movie clips, trailers, reviews, interviews, etc. unless user explicitly asked for them
            val rawTitleLower = track.title.lowercase()
            val isNonMusicSpam = NON_MUSIC_VIDEO_TERMS.any { term ->
                !normQuery.contains(term) && Regex("\\b${Regex.escape(term)}\\b").containsMatchIn(rawTitleLower)
            }

            val titleTokens = normRawTitle.split(" ").filter { it.isNotBlank() }.toSet()
            val albumTokens = normAlbum.split(" ").filter { it.isNotBlank() }.toSet()
            val combinedTokens = normCombined.split(" ").filter { it.isNotBlank() }.toSet()

            fun editDistance(a: String, b: String): Int {
                if (a == b) return 0
                if (kotlin.math.abs(a.length - b.length) > 2) return 3
                val prev = IntArray(b.length + 1) { it }
                val curr = IntArray(b.length + 1)
                for (i in 1..a.length) {
                    curr[0] = i
                    var minRow = curr[0]
                    for (j in 1..b.length) {
                        val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                        curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
                        if (curr[j] < minRow) minRow = curr[j]
                    }
                    if (minRow > 2) return 3
                    System.arraycopy(curr, 0, prev, 0, b.length + 1)
                }
                return prev[b.length]
            }

            fun tokenMatchWeight(qToken: String, targetTokens: Set<String>): Float {
                if (qToken in targetTokens) return 1.0f
                if (qToken.length >= 3 && targetTokens.any { it.startsWith(qToken) || (it.length >= 4 && qToken.startsWith(it)) }) {
                    return 0.78f
                }
                // Typo / transliteration tolerance (e.g. minor spelling variants & phonetic endings)
                if (qToken.length >= 4) {
                    val maxDist = if (qToken.length >= 7) 2 else 1
                    val bestDist = targetTokens
                        .asSequence()
                        .filter { it.length >= 4 && it[0] == qToken[0] }
                        .minOfOrNull { editDistance(qToken, it) }
                    if (bestDist != null && bestDist <= maxDist) {
                        return if (bestDist == 1) 0.80f else 0.72f
                    }
                    if (qToken.length >= 6) {
                        val hasPhoneticPrefix = targetTokens.any { cand ->
                            if (cand.length < 6 || cand[0] != qToken[0]) return@any false
                            var prefixLen = 0
                            val limit = minOf(qToken.length, cand.length)
                            while (prefixLen < limit && qToken[prefixLen] == cand[prefixLen]) {
                                prefixLen++
                            }
                            prefixLen >= 5 && (prefixLen.toFloat() / maxOf(qToken.length, cand.length).toFloat()) >= 0.62f
                        }
                        if (hasPhoneticPrefix) return 0.70f
                    }
                }
                return 0f
            }

            val titleTokenWeight = meaningfulQueryTokens.sumOf { tokenMatchWeight(it, titleTokens).toDouble() }.toFloat()
            val albumTokenWeight = meaningfulQueryTokens.sumOf { tokenMatchWeight(it, albumTokens).toDouble() }.toFloat()
            val combinedTokenWeight = meaningfulQueryTokens.sumOf { tokenMatchWeight(it, combinedTokens).toDouble() }.toFloat()

            val denom = meaningfulQueryTokens.size.coerceAtLeast(1).toFloat()
            val titleRatio = (titleTokenWeight / denom).coerceIn(0f, 1f)
            val albumRatio = (albumTokenWeight / denom).coerceIn(0f, 1f)
            val combinedRatio = (combinedTokenWeight / denom).coerceIn(0f, 1f)

            val compactQuery = coreQueryPhrase.replace(" ", "")
            val compactTitle = normTitle.replace(" ", "")
            val compactCombined = normCombined.replace(" ", "")
            val compactTitleMatch = compactQuery.length >= 5 && compactTitle.contains(compactQuery)
            val compactCombinedMatch = compactQuery.length >= 5 && compactCombined.contains(compactQuery)

            val exactTitle = normTitle == coreQueryPhrase || normRawTitle == normQuery || normTitle == normQuery ||
                (compactQuery.length >= 5 && compactTitle == compactQuery)
            val startsWithTitle = !exactTitle && coreQueryPhrase.length >= 3 &&
                (normTitle.startsWith(coreQueryPhrase) || normRawTitle.startsWith(coreQueryPhrase))
            val containsTitlePhrase = !exactTitle && (
                (coreQueryPhrase.length >= 3 && (normTitle.contains(coreQueryPhrase) || normRawTitle.contains(coreQueryPhrase))) ||
                    compactTitleMatch
                )
            val albumMatched = normAlbum.isNotBlank() && coreQueryPhrase.length >= 3 &&
                (normAlbum == coreQueryPhrase || normAlbum.contains(coreQueryPhrase) || albumRatio >= 0.85f)
            val containsCombinedPhrase = (coreQueryPhrase.length >= 3 && normCombined.contains(coreQueryPhrase)) || compactCombinedMatch
            val phraseMatched = exactTitle || startsWithTitle || containsTitlePhrase || albumMatched || containsCombinedPhrase

            var score = 0
            if (exactTitle) score += 115
            else if (startsWithTitle) score += 84
            else if (containsTitlePhrase) score += 68
            else if (albumMatched) score += 82
            else if (containsCombinedPhrase) score += 46

            // Extra boost when a movie/album soundtrack matches the searched movie name
            if (albumMatched && !exactTitle) score += 28

            score += (titleRatio * 44f).toInt()
            score += (albumRatio * 34f).toInt()
            score += (combinedRatio * 26f).toInt()
            if (titleRatio >= 0.99f && meaningfulQueryTokens.size >= 2) score += 24
            else if (combinedRatio >= 0.99f && meaningfulQueryTokens.size >= 2) score += 18

            // Prefer authentic song / video song uploads over random clips
            if (rawTitleLower.contains("video song") || rawTitleLower.contains("official video") ||
                rawTitleLower.contains("full song") || rawTitleLower.contains("lyrical")
            ) {
                score += 10
            }

            if (isNonMusicSpam) {
                score -= 140
            }

            // Penalize unwanted remix/slowed/status/cover variants unless explicitly searched
            val rawLower = "${track.title.lowercase()} ${track.artist.lowercase()}"
            for (variant in UNWANTED_VARIANT_TERMS) {
                val queryAsked = normQuery.contains(variant)
                val candHas = Regex("\\b${Regex.escape(variant)}\\b").containsMatchIn(rawLower)
                if (!queryAsked && candHas) {
                    score -= 26
                }
            }

            // Penalize long jukeboxes/compilations/podcasts (> 12 min) unless user asked for one
            val wantsLongMix = LONG_MIX_QUERY_TERMS.any { normQuery.contains(it) }
            if (!wantsLongMix && track.durationMs > 12L * 60L * 1000L) {
                score -= 34
            }

            if (filter == SearchFilter.VIDEOS && track.isVideo) {
                score += 6
            }

            val strongMatch = !isNonMusicSpam && (
                exactTitle ||
                    startsWithTitle ||
                    containsTitlePhrase ||
                    albumMatched ||
                    titleRatio >= 0.68f ||
                    combinedRatio >= 0.78f
                )

            return SearchRelevance(
                score = score,
                matchedTokenRatio = combinedRatio,
                phraseMatched = phraseMatched,
                strongMatch = strongMatch,
                isNonMusicSpam = isNonMusicSpam
            )
        }

        fun rankAndFilterSearchResults(
            query: String,
            tracks: List<Track>,
            filter: SearchFilter = SearchFilter.SONGS
        ): List<Track> {
            val trimmed = query.trim()
            if (trimmed.isEmpty() || tracks.isEmpty()) return tracks

            val normQuery = normalizeSearchText(trimmed)
            val meaningfulCount = normQuery.split(" ")
                .filter { it.length >= 2 && it !in SEARCH_STOPWORDS }
                .size
                .coerceAtLeast(1)
            val minTokenRatio = if (meaningfulCount >= 2) 0.50f else 0.68f

            val scored = tracks.mapIndexed { idx, track ->
                val rel = computeSearchRelevance(trimmed, track, filter)
                // Preserve natural YouTube popularity order gently among genuinely matching tracks
                val orderBonus = if (!rel.isNonMusicSpam && (rel.matchedTokenRatio >= minTokenRatio || rel.phraseMatched)) {
                    (12 - idx).coerceAtLeast(0)
                } else {
                    0
                }
                Triple(track, rel, rel.score + orderBonus)
            }

            // Remove trailers, interviews, movie scenes, reviews, etc. first
            val cleanMusic = scored.filterNot { it.second.isNonMusicSpam }.ifEmpty { scored }

            val strongMatches = cleanMusic.filter { it.second.strongMatch }
            val solidMatches = cleanMusic.filter {
                it.second.strongMatch || it.second.phraseMatched || it.second.matchedTokenRatio >= minTokenRatio
            }

            val pool = when {
                strongMatches.size >= 3 -> solidMatches
                solidMatches.isNotEmpty() -> solidMatches
                // Keep clean top results if zero Latin/token overlap (e.g., cross-script transliteration)
                else -> cleanMusic.take(18)
            }

            return pool
                .sortedByDescending { it.third }
                .map { it.first }
                .distinctBy { it.id }
        }
    }
}
