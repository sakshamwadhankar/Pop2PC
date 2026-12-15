package dev.unifieddesktop.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase12TuningTest {
    private fun reset() = Phase12Tuning.setProfile(0)

    @Test
    fun profile_zero_turns_everything_off() {
        Phase12Tuning.setProfile(3)
        reset()
        assertEquals(0, Phase12Tuning.profile)
        assertFalse(Phase12Tuning.lowLatencyEncoder)
        assertFalse(Phase12Tuning.inputTriggeredFrame)
        assertFalse(Phase12Tuning.tcpNoDelay)
        assertEquals(0, Phase12Tuning.redrawDelaysMs().size)
    }

    @Test
    fun profile_one_is_the_a8_set() {
        reset()
        Phase12Tuning.setProfile(1)
        assertEquals(1, Phase12Tuning.profile)
        assertTrue(Phase12Tuning.lowLatencyEncoder)
        assertTrue(Phase12Tuning.inputTriggeredFrame)
        assertTrue(Phase12Tuning.tcpNoDelay)
        assertEquals(4, Phase12Tuning.sliceRows)
        assertArrayEquals(intArrayOf(8), Phase12Tuning.redrawDelaysMs())
    }

    @Test
    fun profile_two_uses_one_row_slices_and_an_immediate_redraw() {
        reset()
        Phase12Tuning.setProfile(2)
        assertEquals(1, Phase12Tuning.sliceRows)
        assertArrayEquals(intArrayOf(0), Phase12Tuning.redrawDelaysMs())
    }

    @Test
    fun profile_three_adds_the_second_redraw() {
        reset()
        Phase12Tuning.setProfile(3)
        assertEquals(1, Phase12Tuning.sliceRows)
        assertArrayEquals(intArrayOf(0, 8), Phase12Tuning.redrawDelaysMs())
        assertTrue(Phase12Tuning.describe().contains("redrawMs=0,8"))
    }

    @Test
    fun set_all_true_is_profile_one_and_false_is_off() {
        reset()
        Phase12Tuning.setAll(true)
        assertEquals(1, Phase12Tuning.profile)
        Phase12Tuning.setAll(false)
        assertEquals(0, Phase12Tuning.profile)
    }

    @Test
    fun unknown_profile_changes_nothing() {
        reset()
        Phase12Tuning.setProfile(2)
        assertFalse(Phase12Tuning.configure("9"))
        assertFalse(Phase12Tuning.configure("fast"))
        assertEquals(2, Phase12Tuning.profile)
        assertEquals(1, Phase12Tuning.sliceRows)
        assertTrue(Phase12Tuning.lowLatencyEncoder)
        assertTrue(Phase12Tuning.configure(" 3 "))
        assertEquals(3, Phase12Tuning.profile)
    }

    /** B-152: TCP_NODELAY ships ON; profile 0 (reset) is the only thing that turns it off. */
    @Test
    fun tcp_no_delay_defaults_on_b152() {
        assertTrue(Phase12Tuning.DEFAULT_TCP_NO_DELAY)
    }

    /** B-173: the oprate switch ships ON after the phone A/B (p50 99.3 -> 86.9 ms), and the
     *  harness sets it by name so a BEFORE run is `p12:oprate:0`. flushframe was measured with
     *  no gain and is not in the code. */
    @Test
    fun b173_oprate_defaults_on_and_is_settably_named() {
        reset()
        assertTrue(Phase12Tuning.operatingRateMax)
        assertTrue(Phase12Tuning.setFlag("OPRATE", false))
        assertFalse(Phase12Tuning.operatingRateMax)
        assertTrue(Phase12Tuning.setFlag("oprate", true))
        assertFalse(Phase12Tuning.setFlag("nosuchflag", true))
        assertFalse("flushframe must be gone", Phase12Tuning.setFlag("flushframe", true))
        assertTrue(Phase12Tuning.describe().contains("oprate=true"))
        // A profile change must not disturb the B-173 switch.
        Phase12Tuning.setProfile(1)
        assertTrue(Phase12Tuning.operatingRateMax)
    }

    /** B-175: the direct-draw proof switches ship OFF and are settable by name. */
    @Test
    fun b175_directdraw_and_compose_default_off_and_are_settable() {
        reset()
        assertFalse(Phase12Tuning.directdraw)
        assertFalse(Phase12Tuning.composeProbe)
        assertTrue(Phase12Tuning.setFlag("directdraw", true))
        assertTrue(Phase12Tuning.directdraw)
        assertTrue(Phase12Tuning.setFlag("compose", true))
        assertTrue(Phase12Tuning.composeProbe)
        assertTrue(Phase12Tuning.describe().contains("directdraw=true compose=true"))
        assertTrue(Phase12Tuning.setFlag("directdraw", false))
        assertTrue(Phase12Tuning.setFlag("compose", false))
        assertFalse(Phase12Tuning.directdraw)
        assertFalse(Phase12Tuning.composeProbe)
    }

    /** B-176: the compose-coalesce and encoder A/B switches are named and default-safe. */
    @Test
    fun b176_switches_default_and_are_settable() {
        reset()
        assertFalse(Phase12Tuning.composeCoalesce)
        assertTrue(Phase12Tuning.encLowLatencyKeys)
        assertTrue(Phase12Tuning.encPriority)
        assertFalse(Phase12Tuning.sliceOne)
        assertFalse(Phase12Tuning.smallEncode)
        assertTrue(Phase12Tuning.setFlag("composecoalesce", true))
        assertTrue(Phase12Tuning.setFlag("lowlat", false))
        assertTrue(Phase12Tuning.setFlag("prio", false))
        assertTrue(Phase12Tuning.setFlag("slice1", true))
        assertTrue(Phase12Tuning.setFlag("smallenc", true))
        assertTrue(Phase12Tuning.composeCoalesce)
        assertFalse(Phase12Tuning.encLowLatencyKeys)
        assertFalse(Phase12Tuning.encPriority)
        assertTrue(Phase12Tuning.sliceOne)
        assertTrue(Phase12Tuning.smallEncode)
        assertTrue(Phase12Tuning.describe().contains("coalesce=true"))
    }

    /** B-177: the in-flight limiter switches ship OFF, are named, and 2 wins over 1. */
    @Test
    fun b177_inflight_switches_default_and_are_settable() {
        reset()
        assertFalse(Phase12Tuning.inflight1)
        assertFalse(Phase12Tuning.inflight2)
        assertEquals(0, Phase12Tuning.inflightLimit())
        assertTrue(Phase12Tuning.setFlag("inflight1", true))
        assertEquals(1, Phase12Tuning.inflightLimit())
        assertTrue(Phase12Tuning.setFlag("inflight2", true))
        assertEquals(2, Phase12Tuning.inflightLimit())
        assertTrue(Phase12Tuning.describe().contains("inflight=2"))
        assertTrue(Phase12Tuning.setFlag("inflight2", false))
        assertEquals(1, Phase12Tuning.inflightLimit())
        assertTrue(Phase12Tuning.setFlag("inflight1", false))
        assertEquals(0, Phase12Tuning.inflightLimit())
    }

    /** B-173 C5: the vdhz switch ships OFF and is settable by name (`p12:vdhz:0|1`). */
    @Test
    fun b173_vdhz_defaults_off_and_is_settably_named() {
        reset()
        assertFalse(Phase12Tuning.vdhz90Hz)
        assertTrue(Phase12Tuning.setFlag("VDHZ", true))
        assertTrue(Phase12Tuning.vdhz90Hz)
        assertTrue(Phase12Tuning.setFlag("vdhz", false))
        assertFalse(Phase12Tuning.vdhz90Hz)
        assertTrue(Phase12Tuning.describe().contains("vdhz=false"))
    }

    /** B-179 diagnostic: shelldiag ships OFF and is settable by name. */
    @Test
    fun b179_shelldiag_defaults_off_and_is_settable() {
        assertFalse(Phase12Tuning.shellDiag)
        assertTrue(Phase12Tuning.setFlag("shelldiag", true))
        assertTrue(Phase12Tuning.shellDiag)
        assertTrue(Phase12Tuning.describe().contains("shelldiag=true"))
        assertTrue(Phase12Tuning.setFlag("shelldiag", false))
        assertFalse(Phase12Tuning.shellDiag)
    }

    /** B-179 Part 2: directshell ships OFF and is settable by name. */
    @Test
    fun b179_directshell_defaults_off_and_is_settable() {
        reset()
        assertFalse(Phase12Tuning.directShell)
        assertTrue(Phase12Tuning.setFlag("directshell", true))
        assertTrue(Phase12Tuning.directShell)
        assertTrue(Phase12Tuning.describe().contains("directshell=true"))
        assertTrue(Phase12Tuning.setFlag("directshell", false))
        assertFalse(Phase12Tuning.directShell)
    }

    /** B-179: both direct renderers send the six-field latency line (no availability stamp). */
    @Test
    fun b179_direct_lat_line_for_probe_and_directshell() {
        assertFalse(Phase5Session.directLatLine(directProbe = false, directShellOn = false))
        assertTrue(Phase5Session.directLatLine(directProbe = true, directShellOn = false))
        assertTrue(Phase5Session.directLatLine(directProbe = false, directShellOn = true))
        assertTrue(Phase5Session.directLatLine(directProbe = true, directShellOn = true))
    }

    /** B-178 S1: chunk flags ship OFF and set 16384 or 8192 bytes by name. */
    @Test
    fun b178_chunk_flags_default_off_and_are_settable() {
        reset()
        assertFalse(Phase12Tuning.sockTrace)
        assertEquals(Phase4Protocol.MAX_FRAME_PAYLOAD, Phase12Tuning.videoChunkBytes())
        assertTrue(Phase12Tuning.setFlag("smallchunk", true))
        assertEquals(16384, Phase12Tuning.videoChunkBytes())
        assertTrue(Phase12Tuning.setFlag("smallchunk8", true))
        assertEquals(8192, Phase12Tuning.videoChunkBytes())
        assertTrue(Phase12Tuning.describe().contains("chunk=8192"))
        assertTrue(Phase12Tuning.setFlag("smallchunk8", false))
        assertEquals(Phase4Protocol.MAX_FRAME_PAYLOAD, Phase12Tuning.videoChunkBytes())
        assertTrue(Phase12Tuning.setFlag("socktrace", true))
        assertTrue(Phase12Tuning.sockTrace)
        assertTrue(Phase12Tuning.setFlag("socktrace", false))
        assertFalse(Phase12Tuning.sockTrace)
    }

    /** B-179 follow-up: shellnodisp ships OFF and is set by name. */
    @Test
    fun b179_shellnodisp_defaults_off_and_is_settable() {
        reset()
        assertFalse(Phase12Tuning.shellNoDisplay)
        assertTrue(Phase12Tuning.describe().contains("shellnodisp=false"))
        assertTrue(Phase12Tuning.setFlag("shellnodisp", true))
        assertTrue(Phase12Tuning.shellNoDisplay)
        assertTrue(Phase12Tuning.describe().contains("shellnodisp=true"))
        assertTrue(Phase12Tuning.setFlag("shellnodisp", false))
        assertFalse(Phase12Tuning.shellNoDisplay)
    }

    /** B-173 C5: pure helper - 90 fps when the flag is on, the plan's fps otherwise. */
    @Test
    fun b173_encoderFps_follows_the_vdhz_flag() {
        assertEquals(60, Phase12Tuning.encoderFps(60, vdhz = false))
        assertEquals(30, Phase12Tuning.encoderFps(30, vdhz = false))
        assertEquals(90, Phase12Tuning.encoderFps(60, vdhz = true))
        assertEquals(90, Phase12Tuning.encoderFps(90, vdhz = true))
    }
}
