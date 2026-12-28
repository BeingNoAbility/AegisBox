package io.github.beingnoability.aegisbox.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenDeriverTest {
    private val masterA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private val masterB = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
    private val hexRe = Regex("^[0-9a-f]+$")

    @Test
    fun producesDeterministicLowercaseHexOutput() {
        val t1 = TokenDeriver.derive(masterA, "ctrl")
        val t2 = TokenDeriver.derive(masterA, "ctrl")
        assertEquals(t1, t2)
        assertEquals(64, t1.length)
        assertTrue(hexRe.matches(t1))
    }

    @Test
    fun separatesAllSecurityDomainsStrictly() {
        val tokens = listOf(
            TokenDeriver.deriveControlScopeToken(masterA),
            TokenDeriver.deriveVpnProxyPassword(masterA),
            TokenDeriver.deriveNetRelayToken(masterA),
            TokenDeriver.deriveAudioToken(masterA, 1),
            TokenDeriver.deriveSudoToken(masterA, 1),
            TokenDeriver.deriveOciCtlToken(masterA, 1),
            TokenDeriver.derivePresenterToken(masterA, 1),
        )
        assertEquals(tokens.size, tokens.toSet().size)
        // Even prefixes must never collide across domains
        val prefixes32 = tokens.map { it.take(32) }
        assertEquals(prefixes32.size, prefixes32.toSet().size)
    }

    @Test
    fun separatesPerInstanceIdsWithinSameDomain() {
        val audio1 = TokenDeriver.deriveAudioToken(masterA, 1)
        val audio2 = TokenDeriver.deriveAudioToken(masterA, 2)
        val sudo1 = TokenDeriver.deriveSudoToken(masterA, 1)
        val sudo2 = TokenDeriver.deriveSudoToken(masterA, 2)
        val ctl1 = TokenDeriver.deriveOciCtlToken(masterA, 1)
        val ctl2 = TokenDeriver.deriveOciCtlToken(masterA, 2)

        assertNotEquals(audio1, audio2)
        assertNotEquals(sudo1, sudo2)
        assertNotEquals(ctl1, ctl2)
    }

    @Test
    fun separatesDifferentMasterTokens() {
        assertNotEquals(
            TokenDeriver.deriveNetRelayToken(masterA),
            TokenDeriver.deriveNetRelayToken(masterB),
        )
        assertNotEquals(
            TokenDeriver.deriveVpnProxyPassword(masterA),
            TokenDeriver.deriveVpnProxyPassword(masterB),
        )
    }

    @Test
    fun matchesExactExpectedLengthsPerScope() {
        assertEquals(64, TokenDeriver.deriveControlScopeToken(masterA).length)
        assertEquals(32, TokenDeriver.deriveVpnProxyPassword(masterA).length)
        assertEquals(64, TokenDeriver.deriveNetRelayToken(masterA).length)
        assertEquals(64, TokenDeriver.deriveAudioToken(masterA, 7).length)
        assertEquals(32, TokenDeriver.deriveSudoToken(masterA, 7).length)
        assertEquals(64, TokenDeriver.deriveOciCtlToken(masterA, 7).length)
        assertEquals(64, TokenDeriver.derivePresenterToken(masterA, 7).length)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankMasterToken() {
        TokenDeriver.derive("   ", "ctrl")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankDomain() {
        TokenDeriver.derive(masterA, "")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOutOfRangeHexLength() {
        TokenDeriver.derive(masterA, "ctrl", hexLength = 65)
    }

    @Test
    fun constantTimeEqualsVerifiesStringsAndByteArrays() {
        assertTrue(TokenDeriver.constantTimeEquals("abc123", "abc123"))
        assertFalse(TokenDeriver.constantTimeEquals("abc123", "abc124"))
        assertFalse(TokenDeriver.constantTimeEquals("abc123", "abc1234"))
        assertTrue(TokenDeriver.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3)))
        assertFalse(TokenDeriver.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 4)))
    }
}
