package com.alive.player.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioPolicyTest {
    private fun json(volume: Int = 40, windows: String = "[]", tracks: String = """[{"id":"t1","url":"https://x/radio/a.mp3","md5":"abc","ext":"mp3"}]""") =
        """{"volume":$volume,"windows":$windows,"tracks":$tracks}"""

    @Test fun parsesATrackAndTheVolume() {
        val cfg = RadioPolicy.parse(json())!!
        assertEquals(1, cfg.tracks.size)
        assertEquals("t1", cfg.tracks[0].id)
        assertEquals(0.4f, cfg.volume, 0.0001f)
    }

    @Test fun noTracksMeansNoRadio() {
        assertNull(RadioPolicy.parse(json(tracks = "[]")))
        assertNull(RadioPolicy.parse(null))
        assertNull(RadioPolicy.parse(""))
        assertNull(RadioPolicy.parse("not json"))
    }

    @Test fun aTrackMissingItsChecksumIsSkipped() {
        assertNull(RadioPolicy.parse(json(tracks = """[{"id":"t1","url":"https://x/a.mp3","md5":""}]""")))
    }

    @Test fun volumeNeverExceedsTheCeiling() {
        assertEquals(0.7f, RadioPolicy.parse(json(volume = 100))!!.volume, 0.0001f)
        assertEquals(0.0f, RadioPolicy.volumeFor(-4), 0.0001f)
    }

    @Test fun windowsAreIndiaMinutesAndHalfOpen() {
        val cfg = RadioPolicy.parse(json(windows = """[{"from":"09:00","to":"12:00"}]"""))!!
        assertFalse(RadioPolicy.shouldPlay(cfg, 8 * 60 + 59, false))
        assertTrue(RadioPolicy.shouldPlay(cfg, 9 * 60, false))
        assertTrue(RadioPolicy.shouldPlay(cfg, 11 * 60 + 59, false))
        assertFalse(RadioPolicy.shouldPlay(cfg, 12 * 60, false))
    }

    @Test fun anInvertedWindowMeansSilenceNotAllDay() {
        assertNull(RadioPolicy.parse(json(windows = """[{"from":"21:00","to":"09:00"}]""")))
    }

    @Test fun oneBadWindowAmongGoodOnesIsDropped() {
        val cfg = RadioPolicy.parse(json(windows = """[{"from":"21:00","to":"09:00"},{"from":"10:00","to":"11:00"}]"""))!!
        assertEquals(listOf(Pair(600, 660)), cfg.windows)
    }

    @Test fun noWindowsMeansAllDay() {
        assertTrue(RadioPolicy.shouldPlay(RadioPolicy.parse(json())!!, 3 * 60, false))
    }

    @Test fun theSoundAdAlwaysHasTheSpeaker() {
        assertFalse(RadioPolicy.shouldPlay(RadioPolicy.parse(json())!!, 10 * 60, true))
    }

    @Test fun zeroVolumeIsSilence() {
        assertFalse(RadioPolicy.shouldPlay(RadioPolicy.parse(json(volume = 0))!!, 10 * 60, false))
    }

    @Test fun signatureIgnoresVolumeAndWindows() {
        val a = RadioPolicy.parse(json(volume = 10))!!
        val b = RadioPolicy.parse(json(volume = 60, windows = """[{"from":"09:00","to":"10:00"}]"""))!!
        assertEquals(a.signature, b.signature)
        assertNotNull(a.signature)
    }
}
