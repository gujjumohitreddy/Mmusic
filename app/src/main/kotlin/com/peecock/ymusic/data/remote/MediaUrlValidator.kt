package com.peecock.ymusic.data.remote

import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Shared HTTP media playability validator used across all MohiMusic stream resolvers.
 *
 * Strictly rejects HTML error pages, JSON error responses, XML, and empty 0-byte bodies
 * that return HTTP 200 OK (such as Invidious/Piped anti-bot or proxy error pages), ensuring
 * ExoPlayer ONLY receives verified audio/video media or valid `#EXTM3U` HLS playlists.
 */
object MediaUrlValidator {

    fun isPlayableMediaContentType(rawContentType: String?): Boolean {
        val ct = rawContentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (ct.isBlank()) return true
        // Strictly reject web pages, JSON errors, XML, and plain-text error messages
        if (ct.startsWith("text/html") ||
            ct.startsWith("application/xhtml") ||
            ct.startsWith("application/json") ||
            ct.startsWith("text/json") ||
            ct.startsWith("text/xml") ||
            ct.startsWith("application/xml") ||
            ct.startsWith("text/plain") ||
            ct.startsWith("image/")
        ) {
            return false
        }
        return ct.startsWith("audio/") ||
            ct.startsWith("video/") ||
            ct == "application/octet-stream" ||
            ct == "binary/octet-stream" ||
            ct == "application/mp4" ||
            ct == "application/ogg" ||
            ct == "application/vnd.apple.mpegurl" ||
            ct == "application/x-mpegurl" ||
            ct == "application/dash+xml"
    }

    fun isPlayableHlsManifest(rawContentType: String?, body: String): Boolean {
        val trimmed = body.trimStart()
        if (!trimmed.startsWith("#EXTM3U")) return false
        val ct = rawContentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (ct.startsWith("text/html") || ct.startsWith("application/json")) return false
        return true
    }

    fun verifyDirectOrHls(
        client: OkHttpClient,
        url: String,
        userAgent: String,
        referer: String? = null,
        depth: Int = 0
    ): Boolean {
        if (!url.startsWith("http") || depth > 2) return false
        return runCatching {
            val isHls = url.contains(".m3u8", ignoreCase = true) ||
                url.contains("/manifest/hls", ignoreCase = true)
            if (isHls) {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                    .get()
                if (!referer.isNullOrBlank()) reqBuilder.header("Referer", referer)

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code !in 200..299) return@runCatching false
                    val body = resp.body?.string().orEmpty()
                    if (!isPlayableHlsManifest(resp.header("Content-Type"), body)) {
                        return@runCatching false
                    }
                    val firstEntry = NewPipeStreamClient.extractFirstHlsEntryUrl(url, body)
                        ?: return@runCatching false
                    if ((firstEntry.contains(".m3u8", ignoreCase = true) ||
                            firstEntry.contains("/manifest/hls", ignoreCase = true)) && depth < 2
                    ) {
                        verifyDirectOrHls(client, firstEntry, userAgent, referer, depth + 1)
                    } else {
                        probeByteRange(client, firstEntry, userAgent, referer)
                    }
                }
            } else {
                probeByteRange(client, url, userAgent, referer)
            }
        }.getOrDefault(false)
    }

    fun probeByteRange(
        client: OkHttpClient,
        url: String,
        userAgent: String,
        referer: String? = null
    ): Boolean {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Range", "bytes=0-1")
            .get()
        if (!referer.isNullOrBlank()) reqBuilder.header("Referer", referer)

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code in 200..299) {
                val ct = resp.header("Content-Type")
                if (!isPlayableMediaContentType(ct)) return false
                val cl = resp.header("Content-Length")?.toLongOrNull()
                if (cl != null && cl == 0L) return false
                return true
            }
            if (resp.code == 416 || resp.code == 405) {
                val headBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                    .head()
                if (!referer.isNullOrBlank()) headBuilder.header("Referer", referer)
                client.newCall(headBuilder.build()).execute().use { headResp ->
                    if (headResp.code !in 200..299) return false
                    return isPlayableMediaContentType(headResp.header("Content-Type"))
                }
            }
            return false
        }
    }
}
