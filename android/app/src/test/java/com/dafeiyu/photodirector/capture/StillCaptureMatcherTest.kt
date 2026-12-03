package com.dafeiyu.photodirector.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StillCaptureMatcherTest {

    private fun bytes(vararg value: Int): ByteArray = value.map { it.toByte() }.toByteArray()

    @Test
    fun imageFirst_thenResult_matchesExactly() {
        val matcher = StillCaptureMatcher(7L)
        assertTrue(matcher.begin("c1", 0L))
        assertFalse(matcher.onImage(100L, bytes(1)))
        assertTrue(matcher.onResult("c1", 100L))
        val outcome = matcher.pollComplete()
        assertNotNull(outcome)
        assertEquals("EXACT_TIMESTAMP", outcome!!.method)
        assertTrue(outcome.valid)
        assertEquals(0L, outcome.deltaNs)
        assertEquals(100L, outcome.imageTimestampNs)
        assertEquals(100L, outcome.resultTimestampNs)
        assertFalse(matcher.inFlight())
    }

    @Test
    fun resultFirst_thenImage_matchesExactly() {
        val matcher = StillCaptureMatcher(7L)
        matcher.begin("c2", 0L)
        assertFalse(matcher.onResult("c2", 200L))
        assertTrue(matcher.onImage(200L, bytes(2)))
        val outcome = matcher.pollComplete()
        assertTrue(outcome!!.valid)
        assertEquals(200L, outcome.resultTimestampNs)
    }

    @Test
    fun wrongTimestamp_neverBindsNearestImage() {
        val matcher = StillCaptureMatcher(7L)
        matcher.begin("c3", 0L)
        matcher.onResult("c3", 300L)
        assertFalse(matcher.onImage(301L, bytes(3)))
        val outcome = matcher.forceUnknown("c3", "CAPTURE_TIMEOUT")
        assertFalse(outcome!!.valid)
        assertNull(outcome.bytes)
        assertEquals("CAPTURE_TIMEOUT", outcome.reason)
        assertEquals(300L, outcome.resultTimestampNs)
        assertEquals(null, outcome.imageTimestampNs)
    }

    @Test
    fun secondBeginWhileInFlight_isRejected() {
        val matcher = StillCaptureMatcher(7L)
        assertTrue(matcher.begin("a", 0L))
        assertFalse(matcher.begin("b", 0L))
    }

    @Test
    fun staleResultForOtherCapture_isIgnored() {
        val matcher = StillCaptureMatcher(7L)
        matcher.begin("a", 0L)
        assertFalse(matcher.onResult("b", 42L))
        assertTrue(matcher.currentRequest()?.captureId == "a")
    }

    @Test
    fun candidatesAreBounded() {
        val matcher = StillCaptureMatcher(7L, maxCandidates = 3)
        matcher.begin("a", 0L)
        repeat(5) { matcher.onImage((it + 1).toLong(), bytes(it)) }
        assertTrue(matcher.bufferedCandidates() <= 3)
        // 最新的 5 仍在缓存里，能被结果精确命中
        assertTrue(matcher.onResult("a", 5L))
        assertTrue(matcher.pollComplete()!!.valid)
    }

    @Test
    fun afterCompletion_duplicateImageIsIgnored() {
        val matcher = StillCaptureMatcher(7L)
        matcher.begin("a", 0L)
        matcher.onResult("a", 11L)
        assertTrue(matcher.onImage(11L, bytes(1)))
        assertNotNull(matcher.pollComplete())
        assertFalse(matcher.onImage(11L, bytes(1)))
        assertFalse(matcher.inFlight())
    }

    @Test
    fun forceUnknown_withoutResult_hasNoTimestamps() {
        val matcher = StillCaptureMatcher(7L)
        matcher.begin("a", 0L)
        matcher.onImage(15L, bytes(1))
        val outcome = matcher.forceUnknown("a", "NO_RESULT")
        assertFalse(outcome!!.valid)
        assertNull(outcome.resultTimestampNs)
        assertNull(outcome.bytes)
    }

    @Test
    fun expiredRequestCannotFailOrDonateItsImageToTheNextRequest() {
        val matcher = StillCaptureMatcher(7)
        matcher.begin("old", 0)
        matcher.forceUnknown("old", "TIMEOUT")
        matcher.begin("new", 100)
        assertNull(matcher.forceUnknown("old", "CAPTURE_FAILED"))
        assertFalse(matcher.onImage(10, bytes(1)))
        assertFalse(matcher.onResult("new", 20))
        assertTrue(matcher.onImage(20, bytes(2)))
        val result = matcher.pollComplete()!!
        assertEquals("new", result.captureId)
        assertTrue(bytes(2).contentEquals(result.bytes!!))
        assertEquals(0, matcher.bufferedBytes())
    }

    @Test
    fun epochIsPreserved() {
        val matcher = StillCaptureMatcher(12345L)
        assertEquals(12345L, matcher.sessionEpoch)
    }
}
