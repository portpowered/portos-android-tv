package com.portoperatingsystem.tv.state

import com.portoperatingsystem.tv.control.InputCapabilities
import com.portoperatingsystem.tv.viewer.ViewerState
import com.portoperatingsystem.tv.viewer.ViewerStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class StateSnapshotTest {
    @Test
    fun payloadCarriesEveryKnownField() {
        val snapshot = StateSnapshot(
            sampledAtMs = 100_123,
            playback = Playback.PLAYING,
            nowPlaying = NowPlaying("com.google.android.youtube.tv", "Song", "Artist", 1234),
            volumePercent = 40,
            muted = false,
            backgroundLaunchAllowed = true,
            mediaAccessAllowed = true,
            accessibilityEnabled = true,
            input = InputCapabilities(touch = true, directionalKeys = false)
        )
        assertEquals(
            Json.parseToJsonElement(
                """
                {"sampledAtMs":100123,"reports":{
                  "playbackState":"PLAYING",
                  "nowPlaying":{"active":true,"app":"com.google.android.youtube.tv","name":"Song","artist":"Artist",
                    "positionMs":1234},
                  "viewer":{"state":"IDLE","microphone":false,"viewerOffer":true},
                  "volume":40,"muted":false,
                  "input":{"touch":true,"directionalKeys":false},
                  "connectivity":{"backgroundLaunchAllowed":true,"mediaAccessAllowed":true,
                    "accessibilityEnabled":true}}}
                """.trimIndent()
            ),
            snapshot.payload()
        )
    }

    @Test
    fun payloadNamesTheViewThatIsPlaying() {
        val snapshot = StateSnapshot(
            sampledAtMs = 1,
            playback = null,
            nowPlaying = null,
            volumePercent = 0,
            muted = false,
            backgroundLaunchAllowed = true,
            mediaAccessAllowed = true,
            accessibilityEnabled = true,
            input = InputCapabilities(touch = false, directionalKeys = false),
            viewer = ViewerStatus(ViewerState.PLAYING, "view-1", "Front door")
        )
        val reports = snapshot.payload().getValue("reports").jsonObject
        assertEquals(
            Json.parseToJsonElement("""{"state":"PLAYING","viewId":"view-1","microphone":false,"viewerOffer":true}"""),
            reports.getValue("viewer")
        )
    }

    @Test
    fun payloadListsTheLaunchableAppsWhenKnown() {
        val snapshot = StateSnapshot(
            sampledAtMs = 1,
            playback = null,
            nowPlaying = null,
            volumePercent = 0,
            muted = false,
            backgroundLaunchAllowed = true,
            mediaAccessAllowed = true,
            accessibilityEnabled = true,
            input = InputCapabilities(touch = false, directionalKeys = false),
            applications = listOf("com.netflix.ninja", "com.spotify.tv.android")
        )
        val reports = snapshot.payload().getValue("reports").jsonObject
        assertEquals(
            Json.parseToJsonElement("""["com.netflix.ninja","com.spotify.tv.android"]"""),
            reports.getValue("applications")
        )
    }

    @Test
    fun unknownFieldsAreOmittedNotGuessed() {
        val snapshot = StateSnapshot(
            sampledAtMs = 5_123,
            playback = null,
            nowPlaying = null,
            volumePercent = 0,
            muted = true,
            backgroundLaunchAllowed = false,
            mediaAccessAllowed = false,
            accessibilityEnabled = false,
            input = InputCapabilities(touch = false, directionalKeys = false)
        )
        assertEquals(
            Json.parseToJsonElement(
                """
                {"sampledAtMs":5123,"reports":{"viewer":{"state":"IDLE","microphone":false,"viewerOffer":true},"volume":0,"muted":true,
                  "input":{"touch":false,"directionalKeys":false},
                  "connectivity":{"backgroundLaunchAllowed":false,"mediaAccessAllowed":false,
                    "accessibilityEnabled":false}}}
                """.trimIndent()
            ),
            snapshot.payload()
        )
    }

    @Test
    fun anAnsweredRequestIsTaggedAndNamesTheAppAndMedia() {
        val mediaId = "portos-media://portoperatingsystem.com/youtube/video/video/dQw4w9WgXcQ"
        val snapshot = StateSnapshot(
            sampledAtMs = 1_000,
            playback = Playback.PAUSED,
            nowPlaying = NowPlaying("com.google.android.youtube.tv", "Song", null, 9, "YOUTUBE", mediaId),
            volumePercent = 1,
            muted = false,
            backgroundLaunchAllowed = true,
            mediaAccessAllowed = true,
            accessibilityEnabled = true,
            input = InputCapabilities(touch = true, directionalKeys = true)
        )
        val claims = snapshot.payload(requestId = "req-1")
        assertEquals("req-1", claims["requestId"]?.jsonPrimitive?.content)
        assertEquals(1_000L, claims["sampledAtMs"]?.jsonPrimitive?.content?.toLong())
        val nowPlaying = claims["reports"]!!.jsonObject["nowPlaying"]!!.jsonObject
        assertEquals("YOUTUBE", nowPlaying["provider"]?.jsonPrimitive?.content)
        assertEquals(mediaId, nowPlaying["mediaId"]?.jsonPrimitive?.content)
    }

    @Test
    fun aQueuedItemReportsItsPlaceInTheQueue() {
        val slideshow = NowPlaying("com.portoperatingsystem.tv", "Beach week", null, 0, queue = QueuePlace(4, 20))
        val snapshot = StateSnapshot(
            sampledAtMs = 1_000,
            playback = Playback.PLAYING,
            nowPlaying = slideshow,
            volumePercent = 1,
            muted = false,
            backgroundLaunchAllowed = true,
            mediaAccessAllowed = true,
            accessibilityEnabled = true,
            input = InputCapabilities(touch = true, directionalKeys = true)
        )
        val nowPlaying = snapshot.payload()["reports"]!!.jsonObject["nowPlaying"]!!.jsonObject
        assertEquals(4, nowPlaying["queuePosition"]?.jsonPrimitive?.content?.toInt())
        assertEquals(20, nowPlaying["queueLength"]?.jsonPrimitive?.content?.toInt())
    }

    @Test
    fun theQueuePlaceIsTheActiveItemsIndexOrUnknown() {
        assertEquals(QueuePlace(2, 3), queuePlace(listOf(10L, 11L, 12L), 11L))
        assertEquals(null, queuePlace(listOf(10L, 11L), -1L))
        assertEquals(null, queuePlace(null, 11L))
        assertEquals(null, queuePlace(listOf(10L), null))
    }

    @Test
    fun theSampleTimeKeepsMillisecondsSoReportsInOneSecondStayDistinct() {
        fun snapshot(sampledAtMs: Long, position: Long) = StateSnapshot(
            sampledAtMs = sampledAtMs,
            playback = Playback.PLAYING,
            nowPlaying = NowPlaying("com.google.android.youtube.tv", "Song", null, position),
            volumePercent = 1,
            muted = false,
            backgroundLaunchAllowed = true,
            mediaAccessAllowed = true,
            accessibilityEnabled = true,
            input = InputCapabilities(touch = true, directionalKeys = true)
        )
        val first = snapshot(1_700_000_000_120, position = 5_000).payload()
        val second = snapshot(1_700_000_000_640, position = 5_520).payload()
        assertEquals(1_700_000_000_120L, first["sampledAtMs"]?.jsonPrimitive?.content?.toLong())
        assertEquals(1_700_000_000_640L, second["sampledAtMs"]?.jsonPrimitive?.content?.toLong())
    }

    @Test
    fun aPlayingPositionAdvancesFromTheSessionsLastUpdate() {
        assertEquals(70_000L, currentPosition(10_000, updatedAt = 1_000, speed = 1f, now = 61_000, playing = true))
        assertEquals(10_000L, currentPosition(10_000, updatedAt = 1_000, speed = 1f, now = 61_000, playing = false))
        assertEquals(10_000L, currentPosition(10_000, updatedAt = 0, speed = 1f, now = 61_000, playing = true))
        assertNull(currentPosition(-1, updatedAt = 1_000, speed = 1f, now = 2_000, playing = true))
    }
}
