package tech.capullo.tubecapullo.agent.mcp

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import tech.capullo.tubecapullo.data.youtube.YouTubeExtractorClient
import tech.capullo.tubecapullo.data.youtube.YouTubeUrls
import tech.capullo.tubecapullo.data.youtube.YtVideo
import tech.capullo.tubecapullo.player.PlaybackCoordinator
import tech.capullo.tubecapullo.station.PlaySource
import tech.capullo.tubecapullo.station.StationEngine
import tech.capullo.tubecapullo.station.StationState
import tech.capullo.tubecapullo.util.formatDuration
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the agent can do in this app, as MCP tools. Each one is a thin call into the same
 * singletons the UI drives; nothing here plays audio itself.
 */
@Singleton
class CapulloTools @Inject constructor(
    private val extractor: YouTubeExtractorClient,
    private val player: PlaybackCoordinator,
    private val engine: StationEngine,
) {
    val tools: List<McpProtocol.Tool> = listOf(
        McpProtocol.Tool(
            name = "search",
            description = "Search YouTube for songs. Returns up to `limit` videos with id, title, uploader and duration. " +
                "Use an id with play_radio, or pass the query to play_radio directly.",
            inputSchema = McpProtocol.objectSchema(
                required = listOf("query"),
                properties = mapOf(
                    "query" to McpProtocol.stringSchema("What to look for, e.g. an artist and a song title"),
                    "limit" to McpProtocol.integerSchema("How many results, 1 to 20 (default 5)", 1, MAX_SEARCH),
                ),
            ),
            call = ::search,
        ),
        McpProtocol.Tool(
            name = "play_radio",
            description = "Start a radio station in the app from one song: it plays the song, then its YouTube Mix, " +
                "related videos and Last.fm similar songs. Give `video_id` (an 11-character id or a YouTube URL) " +
                "or `query` (the first search result is used). Returns what started, or that the app refused.",
            inputSchema = McpProtocol.objectSchema(
                properties = mapOf(
                    "video_id" to McpProtocol.stringSchema("YouTube video id or watch/shorts/youtu.be URL of the seed song"),
                    "query" to McpProtocol.stringSchema("Search text; the first result becomes the seed"),
                ),
            ),
            call = ::playRadio,
        ),
        McpProtocol.Tool(
            name = "now_playing",
            description = "What the app is playing right now: the current song, whether it is playing or buffering, " +
                "the station it came from, and the next few songs.",
            inputSchema = McpProtocol.objectSchema(),
            call = { nowPlaying() },
        ),
    )

    private suspend fun search(args: JsonObject): McpProtocol.Result {
        val query = args.string("query")?.trim().orEmpty()
        if (query.isEmpty()) return McpProtocol.Result("query is empty", isError = true)
        val limit = (args.int("limit") ?: DEFAULT_SEARCH).coerceIn(1, MAX_SEARCH)
        val videos = extractor.search(query, limit)
        if (videos.isEmpty()) return McpProtocol.Result("No results for \"$query\"")
        return McpProtocol.Result(videos.joinToString("\n") { videoLine(it) })
    }

    private suspend fun playRadio(args: JsonObject): McpProtocol.Result {
        val idInput = args.string("video_id")?.trim().orEmpty()
        val query = args.string("query")?.trim().orEmpty()
        if (idInput.isEmpty() && query.isEmpty()) {
            return McpProtocol.Result("Give video_id or query", isError = true)
        }
        val seed: YtVideo = when {
            idInput.isNotEmpty() -> {
                val id = YouTubeUrls.parseVideoId(idInput)
                    ?: return McpProtocol.Result("Not a YouTube video id or URL: $idInput", isError = true)
                extractor.video(id)
            }

            else -> extractor.search(query, 1).firstOrNull()
                ?: return McpProtocol.Result("No results for \"$query\"", isError = true)
        }
        val stationId = engine.state.value.stationId
        player.start(PlaySource.SongRadio(seed))
        // The service collects the start and the engine publishes the new station. Android can
        // refuse the service start (the app has no foreground standing); then nothing changes.
        val started = withTimeoutOrNull(START_TIMEOUT_MS) {
            engine.state.first { it.stationId != stationId && it.current != null }
        }
        return when {
            started != null -> McpProtocol.Result("Radio started from ${videoLine(seed)}\n${stationLine(started)}")
            !engine.state.value.starting && engine.state.value.stationId == stationId ->
                McpProtocol.Result(
                    "The app refused to start playback. Bring CapulloTube to the front and try again.",
                    isError = true,
                )
            else -> McpProtocol.Result("Requested a radio from ${videoLine(seed)}; it is still starting. Call now_playing to check.")
        }
    }

    private fun nowPlaying(): McpProtocol.Result {
        val station = engine.state.value
        val playback = player.state.value
        val current = station.current ?: playback.video
        if (current == null) return McpProtocol.Result("Nothing is playing.")
        val lines = buildList {
            add(videoLine(current))
            add(
                "state: " + when {
                    playback.isBuffering -> "buffering"
                    playback.isPlaying -> "playing"
                    station.starting -> "starting"
                    else -> "paused"
                },
            )
            station.source?.let { add("station: ${sourceLine(it)}") }
            val position = player.position.value
            if (position > 0) formatDuration(position / 1000)?.let { add("position: $it") }
            val next = station.queued.take(NEXT_SHOWN)
            if (next.isNotEmpty()) {
                add("up next:")
                next.forEach { add("  ${videoLine(it.video)} (${it.why.provenance.name.lowercase()})") }
            }
        }
        return McpProtocol.Result(lines.joinToString("\n"))
    }

    private fun videoLine(video: YtVideo): String = buildString {
        append(video.videoId)
        append("  ")
        append(video.title)
        video.uploader?.let { append(" — ").append(it) }
        formatDuration(video.durationSeconds)?.let { append("  [").append(it).append("]") }
    }

    private fun stationLine(station: StationState): String = "now: ${station.current?.let { videoLine(it) } ?: "-"}; up next: ${station.queued.size}"

    private fun sourceLine(source: PlaySource): String = when (source) {
        is PlaySource.SongRadio -> "radio from ${source.seed.title}"
        is PlaySource.SearchRadio -> "radio from search \"${source.query}\""
        is PlaySource.Playlist -> "playlist ${source.title}"
        is PlaySource.Channel -> "channel ${source.name}"
        is PlaySource.QuantumCast -> "QuantumCast ${source.title}"
        is PlaySource.Liked -> "liked songs"
        PlaySource.LikedRadio -> "liked radio"
        is PlaySource.Album -> "album ${source.video.title}"
    }

    private companion object {
        const val DEFAULT_SEARCH = 5
        const val MAX_SEARCH = 20
        const val NEXT_SHOWN = 5
        const val START_TIMEOUT_MS = 8_000L
    }
}
