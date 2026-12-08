package com.portoperatingsystem.tv.viewer

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class PlayoutReportTest {
    private fun parse(text: String?): JsonObject = Json.parseToJsonElement(requireNotNull(text)).jsonObject

    private val video = StatsEntry(
        "inbound-rtp",
        mapOf(
            "kind" to "video",
            "estimatedPlayoutTimestamp" to 3_974_000_000_123.0,
            "jitterBufferDelay" to 4.5,
            "jitterBufferEmittedCount" to BigInteger.valueOf(90),
            "framesDecoded" to 90L,
            "framesDropped" to 1L,
            "bytesReceived" to BigInteger.valueOf(123_456),
            "codecId" to "CIT01_96"
        )
    )

    @Test
    fun aReportCarriesTheVideoPlayoutNumbersAndTheTvClock() {
        val audio = StatsEntry("inbound-rtp", mapOf("kind" to "audio", "jitterBufferDelay" to 9.0))
        val entries = listOf(audio, StatsEntry("transport", emptyMap()), video)
        val report = parse(playoutReport(entries, tvMs = 1_765_000_000_000))
        assertEquals(
            Json.parseToJsonElement(
                """{"type":"playout","tvMs":1765000000000,"estimatedPlayoutTimestamp":3.974000000123E12,
                   "jitterBufferDelay":4.5,"jitterBufferEmittedCount":90,"framesDecoded":90,"framesDropped":1}"""
            ),
            report
        )
    }

    @Test
    fun thereIsNoReportBeforeVideoArrives() {
        assertNull(playoutReport(listOf(StatsEntry("inbound-rtp", mapOf("kind" to "audio"))), tvMs = 1))
        assertNull(playoutReport(emptyList(), tvMs = 1))
    }

    @Test
    fun aPingIsEchoedWithTheTvClock() {
        assertEquals(
            Json.parseToJsonElement("""{"type":"pong","pong":1765000000000.5,"tvMs":42}"""),
            parse(pongFor("""{"ping":1765000000000.5}""", tvMs = 42))
        )
    }

    @Test
    fun anythingButANumericPingIsIgnored() {
        listOf("""{"ping":"x"}""", """{"pong":1}""", "[1]", "not json", "").forEach {
            assertNull(pongFor(it, tvMs = 1), it)
        }
    }
}
