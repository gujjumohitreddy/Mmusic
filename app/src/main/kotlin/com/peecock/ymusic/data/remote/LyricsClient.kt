package com.peecock.ymusic.data.remote

import com.peecock.ymusic.data.model.LyricLine
import com.peecock.ymusic.data.model.LyricsResult
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.TimeUnit

class LyricsClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val client = HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(10, TimeUnit.SECONDS)
                readTimeout(12, TimeUnit.SECONDS)
            }
        }
    }

    suspend fun fetchLyrics(title: String, artist: String, durationMs: Long): LyricsResult =
        withContext(Dispatchers.IO) {
            val cleanedTitle = cleanTrackTitle(title)
            val cleanedArtist = artist.substringBefore(",").substringBefore("&").trim()

            // First try exact match on LRCLIB
            val exact = runCatching {
                val text = client.get("https://lrclib.net/api/get") {
                    header("User-Agent", "YMusic Android/5.0")
                    parameter("track_name", cleanedTitle)
                    parameter("artist_name", cleanedArtist)
                    if (durationMs > 0L) {
                        parameter("duration", (durationMs / 1000L).toString())
                    }
                }.bodyAsText()
                parseLyricsObject(json.parseToJsonElement(text).jsonObject)
            }.getOrNull()

            if (exact != null && exact.hasLyrics) {
                return@withContext exact
            }

            // Fallback to LRCLIB search endpoint
            val searched = runCatching {
                val text = client.get("https://lrclib.net/api/search") {
                    header("User-Agent", "YMusic Android/5.0")
                    parameter("q", "$cleanedTitle $cleanedArtist".trim())
                }.bodyAsText()
                val arr = json.parseToJsonElement(text).jsonArray
                val preferred = arr.firstOrNull {
                    !it.jsonObject["syncedLyrics"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
                } ?: arr.firstOrNull()
                preferred?.jsonObject?.let(::parseLyricsObject)
            }.getOrNull()

            searched ?: LyricsResult()
        }

    private fun parseLyricsObject(obj: kotlinx.serialization.json.JsonObject): LyricsResult {
        val instrumental = obj["instrumental"]?.jsonPrimitive?.booleanOrNull == true
        val syncedRaw = obj["syncedLyrics"]?.jsonPrimitive?.contentOrNull
        val plainRaw = obj["plainLyrics"]?.jsonPrimitive?.contentOrNull
        val parsedLines = if (!syncedRaw.isNullOrBlank()) parseLrc(syncedRaw) else emptyList()
        return LyricsResult(
            syncedLines = parsedLines,
            plainLyrics = plainRaw,
            instrumental = instrumental
        )
    }

    companion object {
        private val LRC_LINE_REGEX = Regex("\\[(\\d{1,2}):(\\d{2})(?:\\.(\\d{1,3}))?]\\s*(.*)")

        fun parseLrc(raw: String): List<LyricLine> {
            val result = mutableListOf<LyricLine>()
            raw.lineSequence().forEach { line ->
                val match = LRC_LINE_REGEX.find(line.trim()) ?: return@forEach
                val minutes = match.groupValues[1].toLongOrNull() ?: return@forEach
                val seconds = match.groupValues[2].toLongOrNull() ?: return@forEach
                val fracRaw = match.groupValues[3]
                val millis = when (fracRaw.length) {
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    3 -> fracRaw.toLongOrNull() ?: 0L
                    else -> 0L
                }
                val text = match.groupValues[4].trim()
                if (text.isNotEmpty()) {
                    result.add(
                        LyricLine(
                            timestampMs = (minutes * 60L + seconds) * 1000L + millis,
                            text = text
                        )
                    )
                }
            }
            return result.sortedBy { it.timestampMs }
        }

        private fun cleanTrackTitle(raw: String): String {
            return raw
                .replace(Regex("\\s*\\((?:official|lyric|audio|video|hd|hq|feat\\.?[^)]*)\\)", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s*\\[(?:official|lyric|audio|video|hd|hq)[^]]*]", RegexOption.IGNORE_CASE), "")
                .trim()
        }
    }
}
