package com.music.bitchord.playback.librespot

import com.music.bitchord.playback.librespot.KeyRefusals.Notice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyRefusalsTest {

    @Test
    fun `0 with nothing refused says nothing`() {
        val refusals = KeyRefusals()
        assertNull(refusals.onEvent(KeyRefusals.OVER))
        assertFalse(refusals.refusing)
        assertFalse(refusals.accountRefused)
    }

    @Test
    fun `1 says try again once per run of refusals`() {
        val refusals = KeyRefusals()
        assertEquals(Notice.NOW, refusals.onEvent(KeyRefusals.REFUSED))
        assertTrue(refusals.refusing)
        assertNull(refusals.onEvent(KeyRefusals.REFUSED))
        assertNull(refusals.onEvent(KeyRefusals.REFUSED))
        assertEquals(Notice.NOW, refusals.notice)
    }

    @Test
    fun `0 ends the run so the next refusal is said again`() {
        val refusals = KeyRefusals()
        refusals.onEvent(KeyRefusals.REFUSED)
        assertNull(refusals.onEvent(KeyRefusals.OVER))
        assertFalse(refusals.refusing)
        assertEquals(Notice.NOW, refusals.onEvent(KeyRefusals.REFUSED))
    }

    @Test
    fun `2 says the account notice even after the try-again one`() {
        val refusals = KeyRefusals()
        assertEquals(Notice.NOW, refusals.onEvent(KeyRefusals.REFUSED))
        assertEquals(Notice.ACCOUNT, refusals.onEvent(KeyRefusals.ACCOUNT))
        assertTrue(refusals.refusing)
        assertTrue(refusals.accountRefused)
        assertEquals(Notice.ACCOUNT, refusals.notice)
        // Said once: neither another 2 nor a 1 repeats it.
        assertNull(refusals.onEvent(KeyRefusals.ACCOUNT))
        assertNull(refusals.onEvent(KeyRefusals.REFUSED))
    }

    @Test
    fun `0 clears an account refusal`() {
        val refusals = KeyRefusals()
        refusals.onEvent(KeyRefusals.ACCOUNT)
        refusals.onEvent(KeyRefusals.OVER)
        assertFalse(refusals.refusing)
        assertFalse(refusals.accountRefused)
        assertEquals(Notice.NOW, refusals.onEvent(KeyRefusals.REFUSED))
    }

    @Test
    fun `an account refused at the last run is told so at the first refusal`() {
        val refusals = KeyRefusals(accountRefused = true)
        assertFalse(refusals.refusing)
        assertEquals(Notice.ACCOUNT, refusals.onEvent(KeyRefusals.REFUSED))
        assertNull(refusals.onEvent(KeyRefusals.ACCOUNT))
    }

    @Test
    fun `a song playing clears everything`() {
        val refusals = KeyRefusals(accountRefused = true)
        refusals.onEvent(KeyRefusals.REFUSED)
        refusals.onSongPlayed()
        assertFalse(refusals.refusing)
        assertFalse(refusals.accountRefused)
        assertEquals(Notice.NOW, refusals.onEvent(KeyRefusals.REFUSED))
    }

    @Test
    fun `signing out forgets the account but not a run in progress`() {
        val refusals = KeyRefusals()
        refusals.onEvent(KeyRefusals.ACCOUNT)
        refusals.forgetAccount()
        assertFalse(refusals.accountRefused)
        assertTrue(refusals.refusing)
        assertEquals(Notice.NOW, refusals.notice)
    }

    @Test
    fun `unknown values are ignored`() {
        val refusals = KeyRefusals()
        assertNull(refusals.onEvent(7L))
        assertFalse(refusals.refusing)
    }
}
