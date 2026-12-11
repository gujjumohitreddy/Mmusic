package com.peecock.ymusic.data.remote

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.TimeUnit

data class ResolvedVideoCandidate(
    val url: String,
    val resolutionLabel: String,
    val isFullLength: Boolean,
    val isHls: Boolean,
    val source: String
)

/**
 * Resolves real, directly playable HD music video streams (HLS .m3u8 and progressive .m4v/.mp4)
 * from open public media endpoints (Dailymotion full-length music videos + Apple iTunes official
 * HD music videos) that work reliably on both phones and cloud emulators without bot-checks.
 */
class VideoStreamClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val httpClient = HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(4, TimeUnit.SECONDS)
                readTimeout(5, TimeUnit.SECONDS)
                followRedirects(true)
                followSslRedirects(true)
            }
        }
    }

    suspend fun resolveVideoCandidates(
        title: String,
        artist: String,
        preferredVlink: String? = null
    ): List<ResolvedVideoCandidate> = withContext(Dispatchers.IO) {
        val cleanTitle = JioSaavnClient.cleanTrackTitle(title)
        val cleanArtist = JioSaavnClient.cleanArtistName(artist)
        if (cleanTitle.isBlank()) return@withContext emptyList()

        coroutineScope {
            val dailymotionDeferred = async {
                withTimeoutOrNull(4_500L) {
                    fetchDailymotionMusicVideo(cleanTitle, cleanArtist)
                }
            }
            val itunesDeferred = async {
                withTimeoutOrNull(3_800L) {
                    fetchItunesMusicVideos(cleanTitle, cleanArtist)
                }.orEmpty()
            }

            val result = mutableListOf<ResolvedVideoCandidate>()

            // 1. Dailymotion full-length official HD music video (HLS .m3u8)
            dailymotionDeferred.await()?.let { result.add(it) }

            // 2. JioSaavn direct vlink if provided
            if (!preferredVlink.isNullOrBlank() && preferredVlink.startsWith("http")) {
                result.add(
                    ResolvedVideoCandidate(
                        url = preferredVlink,
                        resolutionLabel = "HD Video",
                        isFullLength = false,
                        isHls = preferredVlink.contains(".m3u8", ignoreCase = true),
                        source = "JIOSAAVN_VIDEO"
                    )
                )
            }

            // 3. Apple iTunes official HD music video clips (.m4v / .mp4)
            result.addAll(itunesDeferred.await())

            result.distinctBy { it.url }
        }
    }

    private suspend fun fetchDailymotionMusicVideo(
        cleanTitle: String,
        cleanArtist: String
    ): ResolvedVideoCandidate? {
        val queries = buildList {
            if (cleanArtist.isNotBlank() && !isGenericLabel(cleanArtist)) {
                add("$cleanTitle $cleanArtist")
            }
            add("$cleanTitle official music video")
            add(cleanTitle)
        }.distinct()

        for (query in queries) {
            val response = runCatching {
                httpClient.get("https://api.dailymotion.com/videos") {
                    parameter("search", query)
                    parameter("fields", "id,title,duration,channel")
                    parameter("limit", "6")
                    parameter("sort", "relevance")
                    header("User-Agent", CHROME_UA)
                }
            }.getOrNull() ?: continue

            if (!response.status.isSuccess()) continue
            val root = runCatching {
                json.parseToJsonElement(response.bodyAsText()).jsonObject
            }.getOrNull() ?: continue
            val list = root["list"]?.jsonArray ?: continue
            if (list.isEmpty()) continue

            val scoredIds = scoreDailymotionCandidates(list, cleanTitle, cleanArtist)
            for (videoId in scoredIds.take(2)) {
                val stream = fetchDailymotionMetadataStream(videoId)
                if (stream != null) return stream
            }
        }
        return null
    }

    private suspend fun fetchDailymotionMetadataStream(videoId: String): ResolvedVideoCandidate? {
        val response = runCatching {
            httpClient.get("https://www.dailymotion.com/player/metadata/video/$videoId") {
                header("User-Agent", CHROME_UA)
                header("Referer", "https://www.dailymotion.com/")
                header("Accept", "application/json")
            }
        }.getOrNull() ?: return null

        if (!response.status.isSuccess()) return null
        val root = runCatching {
            json.parseToJsonElement(response.bodyAsText()).jsonObject
        }.getOrNull() ?: return null

        return parseDailymotionMetadataQualities(root)
    }

    private suspend fun fetchItunesMusicVideos(
        cleanTitle: String,
        cleanArtist: String
    ): List<ResolvedVideoCandidate> = coroutineScope {
        val queries = buildList {
            if (cleanArtist.isNotBlank() && !isGenericLabel(cleanArtist)) {
                add("$cleanTitle $cleanArtist" to "IN")
                add("$cleanTitle $cleanArtist" to "US")
            }
            add(cleanTitle to "IN")
            add(cleanTitle to "US")
        }.distinct()

        val deferredLists = queries.map { (term, country) ->
            async {
                queryItunesVideoSingle(term, country, cleanTitle, cleanArtist)
            }
        }

        deferredLists.flatMap { it.await() }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinctBy { it.url }
            .take(2)
    }

    private suspend fun queryItunesVideoSingle(
        term: String,
        country: String,
        cleanTitle: String,
        cleanArtist: String
    ): List<Pair<ResolvedVideoCandidate, Int>> {
        val response = runCatching {
            httpClient.get("https://itunes.apple.com/search") {
                parameter("term", term)
                parameter("media", "musicVideo")
                parameter("entity", "musicVideo")
                parameter("country", country)
                parameter("limit", "6")
                header("User-Agent", CHROME_UA)
            }
        }.getOrNull() ?: return emptyList()

        if (!response.status.isSuccess()) return emptyList()
        val root = runCatching {
            json.parseToJsonElement(response.bodyAsText()).jsonObject
        }.getOrNull() ?: return emptyList()
        val results = root["results"]?.jsonArray ?: return emptyList()

        val targetTitleTokens = tokenize(cleanTitle)
        val targetArtistTokens = tokenize(cleanArtist)

        return results.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val preview = obj["previewUrl"]?.jsonPrimitive?.contentOrNull
                ?.replace("http://", "https://")
                ?.takeIf {
                    it.startsWith("https://") &&
                        (it.contains(".m4v", ignoreCase = true) || it.contains(".mp4", ignoreCase = true))
                }
                ?: return@mapNotNull null

            val trackName = obj["trackName"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val artistName = obj["artistName"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val trackTokens = tokenize(trackName)
            val artistTokens = tokenize(artistName)

            val titleOverlap = targetTitleTokens.count { it in trackTokens }
            val artistOverlap = targetArtistTokens.count { it in artistTokens || it in trackTokens }
            val exactTitleBoost = if (trackName.contains(cleanTitle, ignoreCase = true)) 8 else 0
            val score = (titleOverlap * 6) + (artistOverlap * 3) + exactTitleBoost

            if (score <= 0 && targetTitleTokens.isNotEmpty()) return@mapNotNull null

            ResolvedVideoCandidate(
                url = preview,
                resolutionLabel = "HD Video",
                isFullLength = false,
                isHls = false,
                source = "ITUNES_VIDEO"
            ) to score
        }
    }

    private fun scoreDailymotionCandidates(
        list: JsonArray,
        cleanTitle: String,
        cleanArtist: String
    ): List<String> {
        val targetTitleTokens = tokenize(cleanTitle)
        val targetArtistTokens = tokenize(cleanArtist)

        return list.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val dmTitle = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val duration = obj["duration"]?.jsonPrimitive?.intOrNull ?: 0
            val channel = obj["channel"]?.jsonPrimitive?.contentOrNull.orEmpty()

            if (duration in 1..25 || duration > 900) return@mapNotNull null

            val dmTokens = tokenize(dmTitle)
            val titleOverlap = targetTitleTokens.count { it in dmTokens }
            val artistOverlap = targetArtistTokens.count { it in dmTokens }
            val exactBoost = if (dmTitle.contains(cleanTitle, ignoreCase = true)) 10 else 0
            val musicChannelBoost = if (channel.equals("music", ignoreCase = true)) 4 else 0
            val durationBoost = if (duration in 90..480) 3 else 0
            val score = (titleOverlap * 6) + (artistOverlap * 3) + exactBoost + musicChannelBoost + durationBoost

            if (titleOverlap == 0 && exactBoost == 0 && targetTitleTokens.isNotEmpty()) {
                return@mapNotNull null
            }

            id to score
        }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    private fun isGenericLabel(artist: String): Boolean {
        val lower = artist.lowercase()
        return lower.contains("unknown") ||
            lower.contains("t-series") ||
            lower.contains("sony music") ||
            lower.contains("zee music") ||
            lower.contains("yrf") ||
            lower.contains("tips official") ||
            lower.contains("saregama") ||
            lower.contains("vevo")
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 2 }
            .toSet()

    companion object {
        const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

        fun parseDailymotionMetadataQualities(root: JsonObject): ResolvedVideoCandidate? {
            if (root["error"] != null) return null
            val qualities = root["qualities"] as? JsonObject ?: return null

            // Prefer adaptive HLS manifest ("auto"), then highest progressive/HLS quality
            val priorityKeys = listOf("auto", "1080", "720", "480", "380", "240")
            for (key in priorityKeys) {
                val arr = qualities[key] as? JsonArray ?: continue
                for (entry in arr) {
                    val obj = entry as? JsonObject ?: continue
                    val url = obj["url"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                        ?: continue
                    val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val isHls = type.contains("mpegURL", ignoreCase = true) ||
                        url.contains(".m3u8", ignoreCase = true)
                    val label = when (key) {
                        "auto" -> "HD Video"
                        "1080", "720", "480", "380", "240" -> "${key}p HD"
                        else -> "HD Video"
                    }
                    return ResolvedVideoCandidate(
                        url = url.replace("http://", "https://"),
                        resolutionLabel = label,
                        isFullLength = true,
                        isHls = isHls,
                        source = "DAILYMOTION"
                    )
                }
            }
            return null
        }
    }
}
