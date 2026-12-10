package dev.unifieddesktop.app

import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** B-161: the encoder's optional-key drop ladder is pure, ordered, and keeps low latency. */
class Phase5EncoderKeyLadderTest {

    /** configure fails while KEY_LOW_LATENCY is present: everything else drops first. */
    @Test
    fun low_latency_drops_last() {
        val keys = linkedMapOf(
            MediaFormat.KEY_BITRATE_MODE to 1,
            MediaFormat.KEY_PRIORITY to 0,
            MediaFormat.KEY_LOW_LATENCY to 1,
        )
        val (applied, dropped) = negotiateOptionalKeys(keys) { m ->
            if (m.containsKey(MediaFormat.KEY_LOW_LATENCY)) throw IllegalArgumentException("reject")
        }
        assertEquals(
            listOf(
                MediaFormat.KEY_BITRATE_MODE,
                MediaFormat.KEY_PRIORITY,
                MediaFormat.KEY_LOW_LATENCY,
            ),
            dropped,
        )
        assertTrue(MediaFormat.KEY_LOW_LATENCY !in applied)
    }

    /** configure fails only while BOTH priority and low-latency are present: priority goes first. */
    @Test
    fun priority_drops_before_low_latency() {
        val keys = linkedMapOf(
            MediaFormat.KEY_BITRATE_MODE to 1,
            MediaFormat.KEY_PRIORITY to 0,
            MediaFormat.KEY_LOW_LATENCY to 1,
        )
        val (applied, dropped) = negotiateOptionalKeys(keys) { m ->
            if (m.containsKey(MediaFormat.KEY_PRIORITY) && m.containsKey(MediaFormat.KEY_LOW_LATENCY)) {
                throw IllegalArgumentException("reject")
            }
        }
        assertEquals(listOf(MediaFormat.KEY_BITRATE_MODE, MediaFormat.KEY_PRIORITY), dropped)
        assertTrue(MediaFormat.KEY_LOW_LATENCY in applied)
    }

    /** A key outside the fixed order (the A-18 intra-refresh knob) drops before everything. */
    @Test
    fun keys_outside_the_order_drop_first() {
        val keys = linkedMapOf(
            MediaFormat.KEY_INTRA_REFRESH_PERIOD to 480,
            MediaFormat.KEY_LOW_LATENCY to 1,
        )
        val (applied, dropped) = negotiateOptionalKeys(keys) { m ->
            if (m.containsKey(MediaFormat.KEY_INTRA_REFRESH_PERIOD)) {
                throw IllegalArgumentException("reject")
            }
        }
        assertEquals(listOf(MediaFormat.KEY_INTRA_REFRESH_PERIOD), dropped)
        assertTrue(MediaFormat.KEY_LOW_LATENCY in applied)
    }

    /** Nothing works: the last configure error propagates. */
    @Test
    fun an_always_failing_configure_propagates() {
        val keys = linkedMapOf(MediaFormat.KEY_PRIORITY to 0)
        try {
            negotiateOptionalKeys(keys) { throw IllegalArgumentException("no") }
            fail("negotiate must not succeed when configure never does")
        } catch (e: IllegalArgumentException) {
            assertEquals("no", e.message)
        }
    }

    /** The fixed order itself: KEY_LOW_LATENCY and KEY_PRIORITY are the last two entries. */
    @Test
    fun low_latency_and_priority_are_last_in_the_fixed_order() {
        assertEquals(MediaFormat.KEY_PRIORITY, optionalKeyDropOrder[optionalKeyDropOrder.size - 2])
        assertEquals(MediaFormat.KEY_LOW_LATENCY, optionalKeyDropOrder.last())
    }
}
