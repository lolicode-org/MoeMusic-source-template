package com.example.moemusic.template

import org.lolicode.moemusic.api.*
import org.lolicode.moemusic.api.model.*
import java.net.URI

class TemplateMusicSource(initialConfig: TemplateConfig = TemplateConfig()) :
    SearchableMusicSource,
    IdentifierResolvableMusicSource {

    @Volatile
    private var config: TemplateConfig = initialConfig

    override val id: String = TemplatePlugin.SOURCE_ID
    override val displayName: LocalizedText = LocalizedText.key("source.example.template")

    /**
     * Set to `false` when `getTrackInfo(...)` does not supply deferred play-time metadata such as
     * synchronized lyrics. Leaving the default `true` causes core to make an extra `getTrackInfo`
     * lookup before playback starts whenever `TrackInfo.lyricsFetched` is `false`.
     */
    override val supportsDeferredMetadataRefresh: Boolean = false

    /**
     * Set to `false` when this source does not implement `getAutoplayTracks()`, or compute it
     * dynamically from config (e.g. `config.enabled && config.autoplayPlaylistId.isNotBlank()`).
     * This prevents core from polling unconfigured sources during autoplay refreshes or rate-limit
     * fallback checks.
     */
    override val supportsAutoplay: Boolean = false

    fun updateConfig(config: TemplateConfig) {
        // If you add local metadata/search caches, clear them here and guard in-flight writes
        // with a config generation counter so stale pre-update fetches cannot repopulate the cache.
        this.config = config
    }

    override suspend fun search(query: SearchQuery, submitter: MoeMusicUser?): UserResult<SearchResult> {
        if (!config.enabled) {
            return UserResult.Error(disabledMessage())
        }

        val offset = query.offset.coerceAtLeast(0)
        val limit = (query.limit.takeIf { it > 0 } ?: 20).coerceAtMost(50)

        // Return SelectionEntry rows from your upstream search. Empty search is a successful page.
        // Notes for real upstream integrations:
        // - Core computes `hasMore` from `offset + entries.size < total`; always clamp `total` to
        //   `offset + entries.size` when upstream returns an empty page or reaches the final page.
        // - If you cache search results, prefer immutable per-page cache entries over mutable streams.
        // - Do NOT retry rate-limit responses (HTTP 412/429 or platform throttle codes); log the
        //   upstream status/error code and surface `SourceRateLimitException(diagnosticCause)` (or
        //   `error.moemusic.source.rate_limit`) so core's per-source SEARCH circuit breaker records
        //   clear operator diagnostics without affecting active playback.
        // - Always rethrow `CancellationException` and enforce HTTP request timeouts / body size caps.
        val allMatches = if (DEMO_TRACK.title.contains(query.query.trim(), ignoreCase = true)) {
            listOf(DEMO_TRACK.toSelectionEntry())
        } else {
            emptyList()
        }
        val page = allMatches.drop(offset).take(limit)
        val hasMorePages = page.isNotEmpty() && offset + page.size < allMatches.size
        val effectiveTotal = if (hasMorePages) allMatches.size else offset + page.size

        return UserResult.Success(
            SearchResult(
                entries = page,
                sourceId = id,
                total = effectiveTotal,
            ) {
                hasMore = hasMorePages
            }
        )
    }

    override suspend fun resolveIdentifier(
        identifier: String,
        submitter: MoeMusicUser?,
    ): IdentifierResolutionResult {
        // Always check ownership BEFORE checking `config.enabled`: foreign URLs/IDs must receive
        // `Pass` even while this source is disabled so other sources can still resolve them.
        val trackId = identifier.removePrefix(IDENTIFIER_PREFIX).takeIf { it != identifier }
            ?: return IdentifierResolutionResult.Pass

        if (trackId.isBlank()) {
            return IdentifierResolutionResult.Blocked(invalidTrackIdMessage())
        }

        return when (val result = getTrackInfo(trackId, submitter)) {
            is UserResult.Success -> result.value
                ?.let(IdentifierResolutionResult::Resolved)
                ?: IdentifierResolutionResult.Blocked(trackNotFoundMessage(trackId))
            is UserResult.Error -> IdentifierResolutionResult.Blocked(result.message)
        }
    }

    override suspend fun getTrackInfo(trackId: String, submitter: MoeMusicUser?): UserResult<TrackInfo?> {
        if (!config.enabled) {
            return UserResult.Error(disabledMessage())
        }
        if (trackId.isBlank() || trackId.any(Char::isWhitespace)) {
            return UserResult.Error(invalidTrackIdMessage())
        }

        // Return Success(null) for well-formed IDs that simply do not exist.
        return UserResult.Success(DEMO_TRACK.takeIf { it.id == trackId }?.toTrackInfo())
    }

    override suspend fun resolve(track: TrackInfo, submitter: MoeMusicUser?): PlaybackResolution {
        val currentConfig = config
        if (!currentConfig.enabled) {
            throw TrackUnavailableException(disabledMessage())
        }
        if (track.id.isBlank() || track.id.any(Char::isWhitespace)) {
            throw SourceFormatException()
        }
        if (track.id != DEMO_TRACK.id) {
            throw TrackUnavailableException(trackNotFoundMessage(track.id))
        }

        // Resolve as late as possible. TrackInfo.id should be stable; playback URLs may expire.
        // - For expiring/signed URLs, populate `expiresAtEpochMs` so core caches the resource across
        //   replays/seeks/late-joins and only re-resolves near expiry (keep any local metadata cache
        //   TTL strictly shorter than the playback TTL rather than coupling to core's refresh margin).
        // - For static URLs that do not expire, set `neverExpires = true` as shown below.
        // - On upstream rate limits (HTTP 412/429, platform anti-bot codes), throw
        //   `SourceRateLimitException(diagnosticCause)` (attaching an upstream cause with HTTP
        //   status / error code so server logs explain the trigger) once any plugin-owned retry
        //   policy is exhausted; core does not retry failed plugin calls and will handle cooldown
        //   backoff, queue preservation, and auto-recovery.
        return PlaybackResolution(
            PlaybackResource(url = "${normalizedBaseUrl(currentConfig.mediaBaseUrl)}/${track.id}.mp3") {
                neverExpires = true
            }
        ) {
            // If your source supplies additional metadata (e.g. lufs, lyric) while resolving, you can supply them with `ResolvedTrackPatch`
            trackPatch = ResolvedTrackPatch {
                loudness = LoudnessInfo {
                    integratedLufs = -11.68
                    peak = PeakInfo(1.0) {
                        kind = PeakKind.UNKNOWN
                    }
                }
            }
        }
    }

    private fun normalizedBaseUrl(rawBaseUrl: String): String {
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        val uri = runCatching { URI(trimmed) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        if (uri == null || uri.host.isNullOrBlank() || scheme !in setOf("http", "https")) {
            throw SourceException(LocalizedText.key("error.example.template.invalid_config"))
        }
        return trimmed
    }

    private fun disabledMessage(): LocalizedText =
        LocalizedText.key("error.example.template.disabled")

    private fun invalidTrackIdMessage(): LocalizedText =
        LocalizedText.key("error.example.template.invalid_track_id")

    private fun trackNotFoundMessage(trackId: String): LocalizedText =
        LocalizedText.key("error.example.template.track_not_found", trackId)

    private companion object {
        const val IDENTIFIER_PREFIX = "example:"

        val DEMO_TRACK = TemplateTrack(
            id = "demo-track",
            title = "Demo Track",
            artist = "Example Artist",
            durationMs = 180_000,
        )
    }
}

private data class TemplateTrack(
    val id: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
) {
    fun toTrackInfo(): TrackInfo =
        TrackInfo(
            id = id,
            title = title,
            artists = listOf(ArtistInfo.fromName(artist)),
            durationMs = durationMs) {
                sourceId = TemplatePlugin.SOURCE_ID
            }

    fun toSelectionEntry(): SelectionEntry =
        SelectionEntry(
            selectionId = id,
            title = title,
            artists = listOf(ArtistInfo.fromName(artist)),
            durationMs = durationMs) {
                sourceId = TemplatePlugin.SOURCE_ID
                kind = SelectionEntryKind.TRACK
            }
}
