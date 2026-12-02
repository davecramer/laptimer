package laptimer.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Uses the real Overpass response for Canadian Tire Motorsport Park. Data © OpenStreetMap contributors, ODbL. */
class TrackDiscoveryTest {
    private val text = javaClass.getResource("/overpass-ctmp.json")!!.readText()
    private val candidates = Overpass.parse(text)
    private val gp = candidates.first()

    private fun fixAt(p: LatLon, speedMps: Double = 0.0, headingDeg: Double = 0.0) = RaceBoxFeed.fix(
        DriveState(p, speedMps, normalizeDeg(headingDeg), 0.0, 0.0, 0.0, 0, 0.0), 1_795_000_000_000L,
    )

    @Test
    fun theCircuitWithAStartFinishMarkerBecomesATrack() {
        // In the paddock, about 200 m from the start/finish.
        val paddock = offset(gp.startFinish!!, 270.0, 200.0)
        val r = assertIs<TrackDiscovery.Result.Found>(TrackDiscovery.choose(candidates, fixAt(paddock)))
        assertEquals(gp, r.candidate)
        assertTrue(r.track.problems().isEmpty(), r.track.problems().toString())
        assertEquals("Canadian Tire Motorsport Park", r.track.name)
        assertEquals(TrackKind.CIRCUIT, r.track.kind)
        assertEquals(TrackSetup.startFinishLine(gp), r.track.start)
        assertEquals(gp.osmElements, r.track.source!!.osmElements)
    }

    @Test
    fun farFromAnyTrackFindsNothing() {
        val far = offset(gp.startFinish!!, 0.0, 10_000.0)
        assertEquals(TrackDiscovery.Result.NoneNearby, TrackDiscovery.choose(candidates, fixAt(far)))
    }

    @Test
    fun tracksWithoutAMarkerCannotTime() {
        val unmarked = candidates.map { it.copy(startFinish = null, startFinishTag = null) }
        val r = assertIs<TrackDiscovery.Result.NoStartFinish>(TrackDiscovery.choose(unmarked, fixAt(gp.startFinish!!)))
        assertTrue(r.names.isNotEmpty())
    }

    @Test
    fun withoutAMappedDirectionTheCarsHeadingDecides() {
        val undirected = candidates.map { it.copy(drivingDirectionKnown = false) }
        val sf = gp.startFinish!!
        // Parked: no direction yet.
        assertIs<TrackDiscovery.Result.NeedsDriving>(TrackDiscovery.choose(undirected, fixAt(sf)))

        val marked = TrackSetup.startFinishLine(gp)!!
        val drawn = marked.forwardBearingDeg
        // Driving the way the ways are drawn keeps the line; driving against it flips it.
        val along = assertIs<TrackDiscovery.Result.Found>(TrackDiscovery.choose(undirected, fixAt(sf, 30.0, drawn + 5)))
        assertEquals(drawn, along.track.start!!.forwardBearingDeg, 1e-6)
        assertTrue(!along.track.outlineHasDirection)
        val against = assertIs<TrackDiscovery.Result.Found>(TrackDiscovery.choose(undirected, fixAt(sf, 30.0, drawn + 175)))
        assertEquals(normalizeDeg(drawn + 180), normalizeDeg(against.track.start!!.forwardBearingDeg), 1e-6)
    }

    @Test
    fun theSearchAreaIsCenteredOnTheCar() {
        val p = LatLon(44.05, -78.68)
        val b = TrackDiscovery.searchBounds(p)
        assertTrue(b.contains(p))
        assertEquals(TrackDiscovery.SEARCH_RADIUS_M * 2 * kotlin.math.sqrt(2.0), b.diagonalM, 20.0)
        assertTrue(b.diagonalM < OsmClient.MAX_SEARCH_DIAGONAL_M)
    }
}
