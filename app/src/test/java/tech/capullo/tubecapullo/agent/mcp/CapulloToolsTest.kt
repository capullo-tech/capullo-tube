package tech.capullo.tubecapullo.agent.mcp

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.capullo.tubecapullo.data.youtube.YouTubeExtractorClient
import tech.capullo.tubecapullo.data.youtube.YtVideo
import tech.capullo.tubecapullo.player.PlaybackCoordinator
import tech.capullo.tubecapullo.station.PlaySource
import tech.capullo.tubecapullo.station.Provenance
import tech.capullo.tubecapullo.station.StationEngine
import tech.capullo.tubecapullo.station.StationState
import tech.capullo.tubecapullo.station.UpNextItem
import tech.capullo.tubecapullo.station.Why

class CapulloToolsTest {
    private fun video(id: String, title: String = "Song $id", seconds: Long = 200) = YtVideo(id, title, "Uploader", seconds, null)

    private val extractor = mockk<YouTubeExtractorClient>()
    private val player = mockk<PlaybackCoordinator>(relaxed = true)
    private val engine = mockk<StationEngine>(relaxed = true)
    private val station = MutableStateFlow(StationState())
    private val playback = MutableStateFlow(PlaybackCoordinator.State())
    private val position = MutableStateFlow(0L)
    private val tools = CapulloTools(extractor, player, engine)

    init {
        every { engine.state } returns station
        every { player.state } returns playback
        every { player.position } returns position
    }

    private fun tool(name: String) = tools.tools.first { it.name == name }

    private suspend fun call(name: String, args: kotlinx.serialization.json.JsonObject) = tool(name).call(args)

    @Test
    fun `the three tools are named as the permission rule expects`() {
        assertEquals(listOf("search", "play_radio", "now_playing"), tools.tools.map { it.name })
    }

    @Test
    fun `search lists ids, titles and durations, and honours the limit`() = runTest {
        val limit = slot<Int>()
        coEvery { extractor.search("creep", capture(limit)) } returns listOf(video("dQw4w9WgXcQ"), video("9bZkp7q19f0"))

        val r = call(
            "search",
            buildJsonObject {
                put("query", "creep")
                put("limit", 2)
            },
        )

        assertFalse(r.isError)
        assertEquals(2, limit.captured)
        assertTrue(r.text, r.text.contains("dQw4w9WgXcQ  Song dQw4w9WgXcQ — Uploader  [3:20]"))
        assertTrue(r.text.contains("9bZkp7q19f0"))
    }

    @Test
    fun `search clamps the limit and reports an empty query as an error`() = runTest {
        val limit = slot<Int>()
        coEvery { extractor.search(any(), capture(limit)) } returns emptyList()

        assertTrue(
            call(
                "search",
                buildJsonObject {
                    put("query", "x")
                    put("limit", 99)
                },
            ).text.contains("No results"),
        )
        assertEquals(20, limit.captured)
        assertTrue(call("search", buildJsonObject { put("query", "  ") }).isError)
    }

    @Test
    fun `play_radio with a video id starts a song radio and reports the new station`() = runTest {
        val seed = video("dQw4w9WgXcQ")
        coEvery { extractor.video("dQw4w9WgXcQ") } returns seed
        val source = slot<PlaySource>()
        every { player.start(capture(source)) } answers {
            station.value = StationState(source = source.captured, current = seed, stationId = 7)
        }

        val r = call("play_radio", buildJsonObject { put("video_id", "https://youtu.be/dQw4w9WgXcQ") })

        assertFalse(r.text, r.isError)
        assertEquals(seed, (source.captured as PlaySource.SongRadio).seed)
        assertTrue(r.text, r.text.contains("Radio started from dQw4w9WgXcQ"))
    }

    @Test
    fun `play_radio with a query uses the first search result`() = runTest {
        val seed = video("9bZkp7q19f0")
        coEvery { extractor.search("gangnam", 1) } returns listOf(seed, video("other"))
        val source = slot<PlaySource>()
        every { player.start(capture(source)) } answers {
            station.value = StationState(source = source.captured, current = seed, stationId = 8)
        }

        val r = call("play_radio", buildJsonObject { put("query", "gangnam") })

        assertFalse(r.text, r.isError)
        assertEquals(seed, (source.captured as PlaySource.SongRadio).seed)
    }

    @Test
    fun `play_radio rejects a bad id, an empty request and a query with no results`() = runTest {
        assertTrue(call("play_radio", buildJsonObject { put("video_id", "not a video") }).isError)
        assertTrue(call("play_radio", buildJsonObject {}).isError)
        coEvery { extractor.search("nothing", 1) } returns emptyList()
        assertTrue(call("play_radio", buildJsonObject { put("query", "nothing") }).isError)
    }

    @Test
    fun `play_radio reports a refused start when the station never changes`() = runTest {
        coEvery { extractor.video("dQw4w9WgXcQ") } returns video("dQw4w9WgXcQ")
        // player.start is relaxed and changes nothing: the state stays as it was, not starting.
        val r = call("play_radio", buildJsonObject { put("video_id", "dQw4w9WgXcQ") })

        assertTrue(r.text, r.isError)
        assertTrue(r.text, r.text.contains("refused"))
    }

    @Test
    fun `now_playing shows the song, the state, the station and what is next`() = runTest {
        val current = video("dQw4w9WgXcQ", "Creep")
        station.value = StationState(
            source = PlaySource.SongRadio(current),
            current = current,
            stationId = 3,
            queued = listOf(UpNextItem(video("nextone1234", "Next"), Why(Provenance.MIX, current.videoId, current.title), pinned = false)),
        )
        playback.value = PlaybackCoordinator.State(video = current, isPlaying = true)
        position.value = 65_000

        val r = call("now_playing", buildJsonObject {})

        assertFalse(r.isError)
        assertTrue(r.text, r.text.contains("dQw4w9WgXcQ  Creep"))
        assertTrue(r.text, r.text.contains("state: playing"))
        assertTrue(r.text, r.text.contains("station: radio from Creep"))
        assertTrue(r.text, r.text.contains("position: 1:05"))
        assertTrue(r.text, r.text.contains("nextone1234  Next"))
        assertTrue(r.text, r.text.contains("(mix)"))
    }

    @Test
    fun `now_playing says nothing is playing on an empty station`() = runTest {
        assertEquals("Nothing is playing.", call("now_playing", buildJsonObject {}).text)
    }
}
