package dev.rupom.lanremote.host

import dev.rupom.lanremote.host.TouchStream.Point
import dev.rupom.lanremote.host.TouchStream.Segment
import org.junit.Assert.*
import org.junit.Test

class TouchStreamTest {
    private val sent = mutableListOf<List<Segment>>()
    private val touches = TouchStream { sent.add(it) }
    private val a = Point(10, 10)
    private val b = Point(20, 30)
    private val c = Point(50, 60)

    @Test fun fingerGoesDownImmediatelyAndFollowsThePointer() {
        touches.down(0, a)
        assertEquals(listOf(listOf(Segment(0, a, a, true, false))), sent)
        touches.move(0, b)
        touches.move(0, c)
        assertEquals("One segment at a time", 1, sent.size)
        touches.completed()
        assertEquals("Moves fold into one and start where the last segment ended", listOf(Segment(0, a, c, false, false)), sent[1])
        touches.completed()
        assertEquals("A resting finger sends nothing", 2, sent.size)
        touches.up(0, c)
        assertEquals(listOf(Segment(0, c, c, false, true)), sent[2])
    }
    @Test fun quickTapAfterABusySegmentIsOneStroke() {
        touches.down(0, a); touches.completed(); touches.up(0, a)
        touches.down(0, b); touches.up(0, b)
        touches.completed()
        assertEquals(listOf(Segment(0, b, b, true, true)), sent[2])
    }
    @Test fun doubleTapNeverBecomesTwoFingers() {
        touches.down(0, a); touches.up(0, a); touches.down(1, b); touches.up(1, b)
        repeat(4) { touches.completed() }
        assertTrue(sent.all { it.size == 1 })
        assertEquals(listOf(0, 0, 1), sent.map { it[0].id })
        assertTrue(sent[1][0].ends && sent[2][0].begins && sent[2][0].ends)
    }
    @Test fun pinchMovesBothFingersTogether() {
        touches.down(8, a); touches.down(9, b)
        touches.completed()
        touches.move(8, b); touches.move(9, c)
        touches.completed()
        assertEquals(listOf(Segment(8, a, b, false, false), Segment(9, b, c, false, false)), sent.last())
    }
    @Test fun segmentsThatChangeNothingAreNeverSent() {
        touches.down(8, a); touches.down(9, b); touches.completed(); touches.completed()
        touches.move(8, a); touches.move(9, b)
        assertEquals(2, sent.size)
        touches.move(8, c); touches.move(8, b); touches.move(8, c); touches.completed()
        assertEquals("There and back again", 3, sent.size)
        touches.up(8, c)
        assertEquals(listOf(Segment(8, c, c, false, true), Segment(9, b, b, false, false)), sent.last())
    }
    @Test fun releaseLiftsHeldFingersAndDropsTheRest() {
        touches.down(0, a); touches.completed()
        touches.move(0, b); touches.move(0, c)
        touches.release()
        touches.completed()
        assertEquals(listOf(Segment(0, b, b, false, true)), sent.last())
        touches.completed(); touches.move(0, a)
        assertEquals(3, sent.size)
    }
    @Test fun cancelledGestureIgnoresTheRestOfTheStroke() {
        touches.down(0, a); touches.cancelled()
        touches.move(0, b); touches.up(0, b)
        assertEquals(1, sent.size)
        touches.down(0, c)
        assertEquals(listOf(Segment(0, c, c, true, false)), sent[1])
    }
    @Test fun refusedGestureDoesNotBlockTheNextOne() {
        var accept = false
        val seen = mutableListOf<Segment>()
        val touches = TouchStream { seen += it; accept }
        touches.down(0, a)
        accept = true
        touches.up(0, a); touches.down(0, b)
        assertEquals(listOf(a, b), seen.map { it.to })
    }
    @Test fun floodIsDiscarded() {
        touches.down(0, a)
        repeat(500) { touches.down(1, b); touches.up(1, b) }
        repeat(200) { touches.completed() }
        assertTrue(sent.size < 200)
        assertTrue("Nothing is left held down", sent.flatten().count { it.begins } == sent.flatten().count { it.ends })
    }
}
