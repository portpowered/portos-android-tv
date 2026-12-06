package com.portoperatingsystem.tv.viewer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.webrtc.RtpTransceiver.RtpTransceiverDirection

class MicrophoneDirectionTest {
    private fun offer(audioDirection: String?) = listOfNotNull(
        "v=0",
        "m=video 9 UDP/TLS/RTP/SAVPF 96",
        "a=sendonly",
        "m=audio 9 UDP/TLS/RTP/SAVPF 111",
        audioDirection?.let { "a=$it" },
        "a=rtpmap:111 opus/48000/2"
    ).joinToString("\r\n", postfix = "\r\n")

    @Test
    fun aDuplexOfferGetsTheMicrophoneBothWays() {
        assertEquals(RtpTransceiverDirection.SEND_RECV, microphoneDirection(offer("sendrecv"), microphone = true))
        assertEquals(RtpTransceiverDirection.SEND_RECV, microphoneDirection(offer(null), microphone = true))
    }

    @Test
    fun anOfferThatOnlyListensGetsTheMicrophoneOnly() {
        assertEquals(RtpTransceiverDirection.SEND_ONLY, microphoneDirection(offer("recvonly"), microphone = true))
    }

    @Test
    fun theTvSendsNothingWithoutAMicrophoneOrWhenTheOfferDoesNotListen() {
        assertNull(microphoneDirection(offer("sendrecv"), microphone = false))
        assertNull(microphoneDirection(offer("sendonly"), microphone = true))
        assertNull(microphoneDirection(offer("inactive"), microphone = true))
        assertNull(microphoneDirection("v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=sendonly\r\n", microphone = true))
    }

    @Test
    fun onlyTheFirstAudioSectionDecides() {
        val sdp = offer("sendonly") + "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=sendrecv\r\n"
        assertNull(microphoneDirection(sdp, microphone = true))
    }
}
