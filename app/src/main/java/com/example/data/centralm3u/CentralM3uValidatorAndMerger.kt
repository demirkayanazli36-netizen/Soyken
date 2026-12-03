package com.example.data.centralm3u

import com.example.data.model.Channel
import com.example.data.parser.M3uParser

sealed class CentralM3uParseResult {
    data class Valid(val channels: List<Channel>) : CentralM3uParseResult()
    data object Invalid : CentralM3uParseResult()
}

/**
 * Validates downloaded centralized M3U payloads and merges updated channels
 * with existing playlist entries while preserving user favorites using stable
 * content identities (NEVER matching by channel title alone).
 */
object CentralM3uValidatorAndMerger {

    /**
     * Validates that [rawContent] is a legitimate, non-empty M3U playlist (not an HTML error page,
     * JSON payload, direct single-stream HLS manifest, or garbage text) and parses it via [M3uParser].
     */
    fun validateAndParse(
        rawContent: String,
        playlistId: Long,
        maxFileSizeBytes: Long = CentralM3uConfig.MAX_FILE_SIZE_BYTES
    ): CentralM3uParseResult {
        if (rawContent.isBlank()) return CentralM3uParseResult.Invalid
        if (rawContent.length.toLong() > maxFileSizeBytes) return CentralM3uParseResult.Invalid

        val trimmedStart = rawContent.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmedStart.isEmpty()) return CentralM3uParseResult.Invalid

        val leadingSample = trimmedStart.take(512).lowercase()
        // Reject HTML or JSON error pages immediately
        if (leadingSample.startsWith("<!doctype") ||
            leadingSample.startsWith("<html") ||
            leadingSample.startsWith("<head") ||
            leadingSample.startsWith("<body") ||
            leadingSample.startsWith("{") ||
            leadingSample.startsWith("[")
        ) {
            return CentralM3uParseResult.Invalid
        }

        // Require real M3U markers (#EXTM3U or #EXTINF) so arbitrary text with a URL is rejected
        val hasM3uMarker = trimmedStart.startsWith("#EXTM3U", ignoreCase = true) ||
            rawContent.contains("#EXTINF:", ignoreCase = true)
        if (!hasM3uMarker) {
            return CentralM3uParseResult.Invalid
        }

        // Reject single-stream HLS media manifests rather than channel playlists
        if (M3uParser.isDirectHlsManifest(trimmedStart)) {
            return CentralM3uParseResult.Invalid
        }

        val parsed = M3uParser.parseString(trimmedStart, playlistId)
        val validChannels = parsed.filter { channel ->
            val clean = M3uParser.extractStreamRequestInfo(channel.streamUrl).cleanUrl.lowercase()
            clean.startsWith("http://") ||
                clean.startsWith("https://") ||
                clean.startsWith("rtmp://") ||
                clean.startsWith("rtmps://") ||
                clean.startsWith("rtsp://")
        }

        if (validChannels.isEmpty()) {
            return CentralM3uParseResult.Invalid
        }
        return CentralM3uParseResult.Valid(validChannels)
    }

    /**
     * Computes a stable canonical stream URL key (stripped of pipe headers and whitespace, normalized).
     */
    fun canonicalStreamUrlKey(streamUrl: String): String {
        val clean = M3uParser.extractStreamRequestInfo(streamUrl).cleanUrl.trim()
        return M3uParser.toHlsStreamUrl(clean).lowercase()
    }

    /**
     * Computes a normalized tvg-id if present and non-blank.
     */
    fun normalizedTvgId(tvgId: String?): String? {
        return tvgId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Merges [incomingChannels] against [existingChannels] for the same playlist so that:
     * 1. User favorite flags (`isFavorite = true`) survive playlist updates.
     * 2. Matching uses stable content identity ONLY:
     *    - Composite key: `(normalizedTvgId, canonicalStreamUrl)`
     *    - Exact canonical stream URL match (`canonicalStreamUrl`)
     *    - Unique `normalizedTvgId` match (ONLY when that `tvgId` appears once in existing & once in incoming)
     * 3. NEVER matches by channel title (`name`) alone, preventing false collisions between
     *    two different streams sharing a similar or identical display name.
     * 4. Removed channels in [incomingChannels] are naturally dropped from the updated list.
     */
    fun mergePreservingFavorites(
        existingChannels: List<Channel>,
        incomingChannels: List<Channel>,
        playlistId: Long
    ): List<Channel> {
        if (incomingChannels.isEmpty()) return emptyList()

        val existingFavorites = existingChannels.filter { it.isFavorite }
        if (existingFavorites.isEmpty()) {
            return incomingChannels.mapIndexed { idx, ch ->
                ch.copy(id = 0L, playlistId = playlistId, channelNumber = idx + 1)
            }
        }

        val favCompositeKeys = HashSet<String>(existingFavorites.size)
        val favCanonicalUrls = HashSet<String>(existingFavorites.size)
        val existingTvgIdCounts = HashMap<String, Int>()
        for (ch in existingChannels) {
            val tvg = normalizedTvgId(ch.tvgId) ?: continue
            existingTvgIdCounts[tvg] = (existingTvgIdCounts[tvg] ?: 0) + 1
        }
        val incomingTvgIdCounts = HashMap<String, Int>()
        for (ch in incomingChannels) {
            val tvg = normalizedTvgId(ch.tvgId) ?: continue
            incomingTvgIdCounts[tvg] = (incomingTvgIdCounts[tvg] ?: 0) + 1
        }

        val favUniqueTvgIds = HashSet<String>()
        for (fav in existingFavorites) {
            val urlKey = canonicalStreamUrlKey(fav.streamUrl)
            val tvg = normalizedTvgId(fav.tvgId)
            if (urlKey.isNotEmpty()) {
                favCanonicalUrls.add(urlKey)
            }
            if (tvg != null && urlKey.isNotEmpty()) {
                favCompositeKeys.add("$tvg|$urlKey")
            }
            if (tvg != null &&
                existingTvgIdCounts[tvg] == 1 &&
                incomingTvgIdCounts[tvg] == 1
            ) {
                favUniqueTvgIds.add(tvg)
            }
        }

        return incomingChannels.mapIndexed { idx, incoming ->
            val urlKey = canonicalStreamUrlKey(incoming.streamUrl)
            val tvg = normalizedTvgId(incoming.tvgId)
            val compositeMatch = tvg != null && urlKey.isNotEmpty() && "$tvg|$urlKey" in favCompositeKeys
            val urlMatch = urlKey.isNotEmpty() && urlKey in favCanonicalUrls
            val uniqueTvgMatch = tvg != null && tvg in favUniqueTvgIds
            val preservedFavorite = compositeMatch || urlMatch || uniqueTvgMatch

            incoming.copy(
                id = 0L,
                playlistId = playlistId,
                isFavorite = preservedFavorite,
                channelNumber = idx + 1
            )
        }
    }

    /**
     * Resolves an updated channel ID for existing channel reminders when a playlist is replaced in-place.
     * Matches by stable identity (`canonicalStreamUrl` or unique `tvgId`) — never title alone.
     */
    fun buildStableChannelIdRemap(
        oldChannels: List<Channel>,
        newChannels: List<Channel>
    ): Map<Long, Long> {
        if (oldChannels.isEmpty() || newChannels.isEmpty()) return emptyMap()

        val newByUrl = HashMap<String, Channel>(newChannels.size)
        val newTvgCounts = HashMap<String, Int>()
        val newByTvg = HashMap<String, Channel>()
        for (ch in newChannels) {
            val urlKey = canonicalStreamUrlKey(ch.streamUrl)
            if (urlKey.isNotEmpty() && urlKey !in newByUrl) {
                newByUrl[urlKey] = ch
            }
            val tvg = normalizedTvgId(ch.tvgId)
            if (tvg != null) {
                newTvgCounts[tvg] = (newTvgCounts[tvg] ?: 0) + 1
                newByTvg[tvg] = ch
            }
        }

        val oldTvgCounts = HashMap<String, Int>()
        for (ch in oldChannels) {
            val tvg = normalizedTvgId(ch.tvgId) ?: continue
            oldTvgCounts[tvg] = (oldTvgCounts[tvg] ?: 0) + 1
        }

        val remap = HashMap<Long, Long>()
        for (old in oldChannels) {
            if (old.id <= 0L) continue
            val urlKey = canonicalStreamUrlKey(old.streamUrl)
            val matched = newByUrl[urlKey] ?: run {
                val tvg = normalizedTvgId(old.tvgId)
                if (tvg != null && oldTvgCounts[tvg] == 1 && newTvgCounts[tvg] == 1) {
                    newByTvg[tvg]
                } else {
                    null
                }
            }
            if (matched != null && matched.id > 0L && matched.id != old.id) {
                remap[old.id] = matched.id
            }
        }
        return remap
    }
}
