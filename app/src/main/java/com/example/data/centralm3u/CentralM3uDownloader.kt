package com.example.data.centralm3u

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

enum class CentralM3uFailureCategory {
    UNCONFIGURED_URL,
    INVALID_URL,
    NETWORK_ERROR,
    TLS_ERROR,
    HTTP_ERROR,
    SIZE_LIMIT_EXCEEDED,
    TOO_MANY_REDIRECTS,
    EMPTY_RESPONSE
}

sealed class CentralM3uFetchResult {
    data object NotModified : CentralM3uFetchResult()

    data class Downloaded(
        val content: String,
        val sha256: String,
        val etag: String?,
        val lastModified: String?,
        val contentLengthBytes: Long
    ) : CentralM3uFetchResult()

    data class Failure(
        val category: CentralM3uFailureCategory
    ) : CentralM3uFetchResult()
}

/**
 * Dedicated, strictly isolated HTTP downloader for the centralized GitHub RAW M3U playlist.
 *
 * Isolation & Security guarantees:
 * - Completely independent of Smart Connect 2.0 (`SmartDnsResolver` / `MediaNetworkClient`).
 * - Uses Android/JVM default strict TLS verification (never trusts all certs or disables hostname check).
 * - Rejects non-HTTPS URLs and insecure HTTPS -> HTTP redirects in production.
 * - Never embeds or transmits GitHub tokens, usernames, passwords, or user identifiers.
 * - Enforces hard maximum file size ([maxFileSizeBytes]) both via Content-Length and streaming byte counter.
 * - Reports real download progress only when Content-Length > 0; emits null (indeterminate) otherwise.
 */
class CentralM3uDownloader(
    private val maxFileSizeBytes: Long = CentralM3uConfig.MAX_FILE_SIZE_BYTES,
    private val maxRedirects: Int = CentralM3uConfig.MAX_REDIRECTS,
    private val maxTransientRetries: Int = CentralM3uConfig.MAX_TRANSIENT_RETRIES,
    private val allowLoopbackHttpForTest: Boolean = false,
    okHttpClient: OkHttpClient? = null
) {
    private val client: OkHttpClient = okHttpClient ?: OkHttpClient.Builder()
        .connectTimeout(CentralM3uConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(CentralM3uConfig.READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(10L, TimeUnit.SECONDS)
        .callTimeout(45L, TimeUnit.SECONDS)
        // Manual redirect handling so we strictly validate HTTPS on every redirect hop.
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    suspend fun download(
        url: String,
        etag: String? = null,
        lastModified: String? = null,
        bypassCache: Boolean = false,
        onProgress: (Float?) -> Unit = {}
    ): CentralM3uFetchResult = withContext(Dispatchers.IO) {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) {
            return@withContext CentralM3uFetchResult.Failure(CentralM3uFailureCategory.UNCONFIGURED_URL)
        }
        if (!CentralM3uConfig.isValidDownloadUrl(trimmedUrl, allowLoopbackHttpForTest)) {
            return@withContext CentralM3uFetchResult.Failure(CentralM3uFailureCategory.INVALID_URL)
        }

        var attempt = 0
        var lastResult: CentralM3uFetchResult =
            CentralM3uFetchResult.Failure(CentralM3uFailureCategory.NETWORK_ERROR)

        while (attempt <= maxTransientRetries) {
            val result = executeSingleAttempt(
                initialUrl = trimmedUrl,
                etag = etag,
                lastModified = lastModified,
                bypassCache = bypassCache,
                onProgress = onProgress
            )
            lastResult = result
            val shouldRetry = result is CentralM3uFetchResult.Failure &&
                (result.category == CentralM3uFailureCategory.NETWORK_ERROR ||
                    result.category == CentralM3uFailureCategory.HTTP_ERROR)
            if (!shouldRetry || attempt >= maxTransientRetries) {
                break
            }
            attempt += 1
        }
        lastResult
    }

    private fun executeSingleAttempt(
        initialUrl: String,
        etag: String?,
        lastModified: String?,
        bypassCache: Boolean,
        onProgress: (Float?) -> Unit
    ): CentralM3uFetchResult {
        var currentUrl = initialUrl
        var redirectsFollowed = 0

        while (true) {
            if (!CentralM3uConfig.isValidDownloadUrl(currentUrl, allowLoopbackHttpForTest)) {
                return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.INVALID_URL)
            }

            val requestBuilder = Request.Builder()
                .url(currentUrl)
                .get()
                .header("Accept", "audio/x-mpegurl, application/vnd.apple.mpegurl, text/plain, */*")
                .header("User-Agent", "SoykenPlay/40.0")

            if (!etag.isNullOrBlank()) {
                requestBuilder.header("If-None-Match", etag.trim())
            }
            if (!lastModified.isNullOrBlank()) {
                requestBuilder.header("If-Modified-Since", lastModified.trim())
            }
            if (bypassCache) {
                requestBuilder.cacheControl(CacheControl.FORCE_NETWORK)
                requestBuilder.header("Cache-Control", "no-cache")
            }

            try {
                client.newCall(requestBuilder.build()).execute().use { response ->
                    val code = response.code
                    if (code == 304) {
                        return CentralM3uFetchResult.NotModified
                    }

                    if (code in listOf(301, 302, 303, 307, 308)) {
                        if (redirectsFollowed >= maxRedirects) {
                            return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.TOO_MANY_REDIRECTS)
                        }
                        val location = response.header("Location")?.trim()
                            ?: return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.HTTP_ERROR)
                        val resolved = currentUrl.toHttpUrlOrNull()?.resolve(location)?.toString()
                            ?: return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.INVALID_URL)
                        if (!CentralM3uConfig.isValidDownloadUrl(resolved, allowLoopbackHttpForTest)) {
                            return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.INVALID_URL)
                        }
                        currentUrl = resolved
                        redirectsFollowed += 1
                        return@use
                    }

                    if (!response.isSuccessful) {
                        return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.HTTP_ERROR)
                    }

                    val body = response.body
                        ?: return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.EMPTY_RESPONSE)

                    val declaredLength = body.contentLength()
                    if (declaredLength > maxFileSizeBytes) {
                        return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.SIZE_LIMIT_EXCEEDED)
                    }

                    if (declaredLength <= 0L) {
                        onProgress(null)
                    } else {
                        onProgress(0f)
                    }

                    val output = ByteArrayOutputStream(
                        if (declaredLength in 1L..262_144L) declaredLength.toInt() else 16_384
                    )
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(16_384)
                    var totalRead = 0L

                    body.byteStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            totalRead += read
                            if (totalRead > maxFileSizeBytes) {
                                return CentralM3uFetchResult.Failure(
                                    CentralM3uFailureCategory.SIZE_LIMIT_EXCEEDED
                                )
                            }
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            if (declaredLength > 0L) {
                                val fraction = (totalRead.toFloat() / declaredLength.toFloat())
                                    .coerceIn(0f, 1f)
                                onProgress(fraction)
                            }
                        }
                    }

                    if (totalRead == 0L) {
                        return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.EMPTY_RESPONSE)
                    }

                    val rawBytes = output.toByteArray()
                    val text = String(rawBytes, StandardCharsets.UTF_8)
                    val sha256Hex = digest.digest().joinToString("") { "%02x".format(it) }

                    return CentralM3uFetchResult.Downloaded(
                        content = text,
                        sha256 = sha256Hex,
                        etag = response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() },
                        lastModified = response.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() },
                        contentLengthBytes = totalRead
                    )
                }
            } catch (_: SSLException) {
                return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.TLS_ERROR)
            } catch (_: IOException) {
                return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.NETWORK_ERROR)
            } catch (_: Exception) {
                return CentralM3uFetchResult.Failure(CentralM3uFailureCategory.NETWORK_ERROR)
            }
        }
    }

    companion object {
        fun computeSha256Hex(content: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(content.toByteArray(StandardCharsets.UTF_8))
            return hash.joinToString("") { "%02x".format(it) }
        }
    }
}
