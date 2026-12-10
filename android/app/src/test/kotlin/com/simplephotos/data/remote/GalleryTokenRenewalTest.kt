package com.simplephotos.data.remote

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** O7: renew an in-use token well before the server's 1-hour expiry. */
class GalleryTokenRenewalTest {

    @After
    fun reset() {
        GalleryTokenHolder.token = null
    }

    @Test
    fun `a fresh token is not due`() {
        assertFalse(GalleryTokenRenewal.isDue(obtainedAtMs = 1_000, nowMs = 1_000))
        assertFalse(GalleryTokenRenewal.isDue(1_000, 1_000 + GalleryTokenRenewal.RENEW_AFTER_MS - 1))
    }

    @Test
    fun `a token held for the renew age is due`() {
        assertTrue(GalleryTokenRenewal.isDue(1_000, 1_000 + GalleryTokenRenewal.RENEW_AFTER_MS))
    }

    @Test
    fun `an expired token is still due so the refused renewal locks promptly`() {
        assertTrue(GalleryTokenRenewal.isDue(0, GalleryTokenRenewal.TTL_SECS * 1000 + 5_000))
    }

    @Test
    fun `renewal can never fall behind expiry while in use`() {
        // Worst case: the check fires just before the renew age, then waits a
        // whole interval. That must still be well inside the TTL.
        val latestRenewMs = GalleryTokenRenewal.RENEW_AFTER_MS + GalleryTokenRenewal.CHECK_INTERVAL_MS
        assertTrue(latestRenewMs < GalleryTokenRenewal.TTL_SECS * 1000 / 2)
    }

    @Test
    fun `clearIfCurrent only drops the token it was given`() {
        GalleryTokenHolder.token = "sec_2_other-window"
        GalleryTokenHolder.clearIfCurrent("sec_1_mine")
        assertEquals("sec_2_other-window", GalleryTokenHolder.token)
        GalleryTokenHolder.clearIfCurrent("sec_2_other-window")
        assertNull(GalleryTokenHolder.token)
        GalleryTokenHolder.clearIfCurrent(null)
        assertNull(GalleryTokenHolder.token)
    }
}
