package com.hpplay.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class VideoFrameTimelineTest {
    @Test fun outOfOrderOutputsKeepTheirOriginalCallbackAndAreConsumedOnce() {
        val events = mutableListOf<String>()
        val timeline = VideoFrameTimeline()
        timeline.record(101, VideoFrameTimeline.Stamp(80_000) { events += "first:$it" })
        timeline.record(102, VideoFrameTimeline.Stamp(70_000) { events += "second:$it" })
        fun output(ptsUs: Long) {
            timeline.released(ptsUs, rendered = true)?.let { it.onRendered(it.senderPtsUs) }
        }
        output(999)
        output(102)
        output(102)
        output(101)
        assertEquals(listOf("second:70000", "first:80000"), events)
    }

    @Test fun missingTimeOrDiscardedOutputCannotAdvanceOrStealAnotherPicture() {
        val timeline = VideoFrameTimeline(capacity = 2)
        val good = VideoFrameTimeline.Stamp(20) {}
        timeline.record(1, good)
        timeline.record(2, VideoFrameTimeline.Stamp(30) {})
        timeline.record(3, VideoFrameTimeline.Stamp(0) {})
        assertNull(timeline.released(3, rendered = true))
        assertNull(timeline.released(2, rendered = false))
        assertNull(timeline.released(2, rendered = true))
        assertSame(good, timeline.released(1, rendered = true))
    }

    @Test fun droppedInputsAreBoundedAndResetClearsRemainingMappings() {
        val timeline = VideoFrameTimeline(capacity = 2)
        for (i in 1L..100L) timeline.record(i, VideoFrameTimeline.Stamp(i + 500) {})
        assertNull(timeline.released(98, rendered = true))
        assertEquals(599L, timeline.released(99, rendered = true)?.senderPtsUs)
        timeline.clear()
        assertNull(timeline.released(100, rendered = true))
        val replacement = VideoFrameTimeline.Stamp(1) {}
        timeline.record(100, replacement)
        assertSame(replacement, timeline.released(100, rendered = true))
    }
}
