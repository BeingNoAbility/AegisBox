package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class DaemonTransportStderrTest {

    @Test
    fun readBoundedStreamCapsOutputAtLimitWhileDrainingLargeStreams() {
        val hugePayload = ("E: root daemon denied\n").repeat(4000).toByteArray(Charsets.UTF_8)
        assertTrue(hugePayload.size > 65_536)

        val stream = ByteArrayInputStream(hugePayload)
        val captured = DaemonTransport.readBoundedStream(stream, DaemonTransport.MAX_SU_OUTPUT_BYTES)

        assertEquals(DaemonTransport.MAX_SU_OUTPUT_BYTES, captured.toByteArray(Charsets.UTF_8).size)
        assertEquals("Stream must be fully drained to EOF", 0, stream.available())
    }

    @Test
    fun formatSuExitFailureIncludesSnippetAndRedactsTokens() {
        val token64 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val otherHex64 = "FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210FEDCBA9876543210"

        assertEquals(
            "su exited with code 1",
            DaemonTransport.formatSuExitFailure(1, "   \r\n\t  ", token64),
        )

        val formatted = DaemonTransport.formatSuExitFailure(
            code = 13,
            rawOutput = "Permission denied\n  token=$token64\n  leaked=$otherHex64\n",
            sessionToken = token64,
        )
        assertEquals(
            "su exited with code 13: Permission denied token=[REDACTED] leaked=[REDACTED]",
            formatted,
        )
        assertFalse(formatted.contains(token64, ignoreCase = true))
        assertFalse(formatted.contains(otherHex64, ignoreCase = true))
    }
}
