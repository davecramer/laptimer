package laptimer.core

/**
 * Finds which saved track the car is at, from its GPS position, so a
 * session can start timing without the track being picked by hand.
 */
object TrackLocator {
    /**
     * A track counts as nearby within this distance of its outline or
     * lines: enough to cover a paddock and access roads at a large circuit.
     */
    const val DEFAULT_RANGE_M = 3_000.0

    /** A fix worse than this is not trusted to pick a track. */
    const val MAX_ACCURACY_M = 20.0

    data class Nearby(val track: Track, val distanceM: Double)

    /** True if [fix] is good enough to locate the car by. */
    fun usable(fix: GpsFix): Boolean = fix.fixOk && fix.positionValid && fix.horizontalAccuracyM <= MAX_ACCURACY_M

    /**
     * Tracks ready to time laps (see [Track.problems]) within [rangeM] of
     * [position], nearest first. Several layouts of one circuit all come
     * back, at similar distances.
     */
    fun nearby(tracks: List<Track>, position: LatLon, rangeM: Double = DEFAULT_RANGE_M): List<Nearby> =
        tracks.filter { it.problems().isEmpty() }
            .mapNotNull { t -> distanceM(t, position)?.let { Nearby(t, it) } }
            .filter { it.distanceM <= rangeM }
            .sortedBy { it.distanceM }

    /**
     * Distance from [p] to the nearest part of [track]: its outline from
     * OpenStreetMap if it has one, and its timing lines. Null if the
     * track has neither.
     */
    fun distanceM(track: Track, p: LatLon): Double? {
        val lines = listOfNotNull(track.start, track.finish) + track.sectors
        val candidates = mutableListOf<Double>()
        snapToPolylines(p, track.outline)?.let { candidates += it.distanceM }
        snapToPolylines(p, lines.map { listOf(it.left, it.right) })?.let { candidates += it.distanceM }
        return candidates.minOrNull()
    }
}

/** Setting a track up from OpenStreetMap. */
object TrackSetup {
    /**
     * A start/finish line where [candidate] has a marker: across the track
     * at that point, [widthM] wide, facing the way the track is drawn.
     * That is the driving direction when [OsmTrackCandidate.drivingDirectionKnown];
     * otherwise it may need flipping. Null without a marker.
     */
    fun startFinishLine(candidate: OsmTrackCandidate, widthM: Double = 25.0): TimingLine? {
        val marker = candidate.startFinish ?: return null
        val snap = snapToPolylines(marker, candidate.polylines) ?: return null
        val line = candidate.polylines[snap.polylineIndex]
        // A marker is usually a vertex, where two segments meet: square the
        // line to both by averaging their directions.
        val i = snap.segmentIndex
        val atStart = distanceM(snap.point, line[i]) < 0.5 && i > 0
        val atEnd = distanceM(snap.point, line[i + 1]) < 0.5 && i + 2 < line.size
        val bearing = when {
            atStart -> averageBearing(bearingDeg(line[i - 1], line[i]), bearingDeg(line[i], line[i + 1]))
            atEnd -> averageBearing(bearingDeg(line[i], line[i + 1]), bearingDeg(line[i + 1], line[i + 2]))
            else -> snap.segmentBearingDeg
        }
        return TimingLine.across(snap.point, bearing, widthM)
    }

    private fun averageBearing(a: Double, b: Double): Double {
        val x = kotlin.math.sin(Math.toRadians(a)) + kotlin.math.sin(Math.toRadians(b))
        val y = kotlin.math.cos(Math.toRadians(a)) + kotlin.math.cos(Math.toRadians(b))
        return normalizeDeg(Math.toDegrees(kotlin.math.atan2(x, y)))
    }
}

/**
 * Makes a track from OpenStreetMap where the car is, when no saved track
 * is near: the circuit it is at, with the start/finish line where a mapper
 * marked it.
 */
object TrackDiscovery {
    /** Half the side of the square searched around the car. */
    const val SEARCH_RADIUS_M = 2_500.0

    /** Closer than this to the outline counts as driving on it, to read the direction from. */
    const val ON_TRACK_M = 25.0

    /** Slower than this, GPS heading is too noisy to give the driving direction. */
    const val MIN_SPEED_MPS = 8.0

    fun searchBounds(p: LatLon, radiusM: Double = SEARCH_RADIUS_M): Bounds {
        val sw = offset(offset(p, 180.0, radiusM), 270.0, radiusM)
        val ne = offset(offset(p, 0.0, radiusM), 90.0, radiusM)
        return Bounds(sw.lat, sw.lon, ne.lat, ne.lon)
    }

    sealed interface Result {
        data class Found(val track: Track, val candidate: OsmTrackCandidate) : Result

        /** A circuit with a marked start/finish is here, but the map doesn't say which way it runs. */
        data class NeedsDriving(val candidate: OsmTrackCandidate) : Result

        /** Tracks are mapped here, but none can time laps yet: [names] lists them. */
        data class NoStartFinish(val names: List<String>) : Result
        data object NoneNearby : Result
    }

    /**
     * Picks the circuit for [fix] from [candidates]: the nearest within
     * [rangeM] that is a closed loop with a start/finish marker. Where the
     * ways aren't tagged one-way, the line's direction comes from the car's
     * heading once it drives on the circuit.
     */
    fun choose(
        candidates: List<OsmTrackCandidate>,
        fix: GpsFix,
        rangeM: Double = TrackLocator.DEFAULT_RANGE_M,
    ): Result {
        val p = LatLon(fix.latitudeDeg, fix.longitudeDeg)
        val near = candidates
            .mapNotNull { c -> snapToPolylines(p, c.polylines)?.let { c to it.distanceM } }
            .filter { it.second <= rangeM }
            .sortedBy { it.second }
            .map { it.first }
        if (near.isEmpty()) return Result.NoneNearby
        val timeable = near.firstOrNull { c ->
            c.startFinish != null && TrackLoop.find(c.polylines, directed = c.drivingDirectionKnown) != null
        } ?: return Result.NoStartFinish(near.map { it.name ?: "an unnamed track" }.distinct())
        var line = TrackSetup.startFinishLine(timeable) ?: return Result.NoStartFinish(listOfNotNull(timeable.name))
        if (!timeable.drivingDirectionKnown) {
            val snap = snapToPolylines(p, timeable.polylines)
            val driving = snap != null && snap.distanceM <= ON_TRACK_M && fix.speedMps >= MIN_SPEED_MPS
            if (!driving) return Result.NeedsDriving(timeable)
            // The line faces the way the track is drawn; the car's heading says which way is driven.
            val drawnAsDriven = angleBetween(fix.headingDeg, snap!!.segmentBearingDeg) < 90.0
            if (!drawnAsDriven) line = line.flipped()
        }
        val track = Track(
            name = timeable.name ?: "Track at %.4f, %.4f".format(timeable.startFinish!!.lat, timeable.startFinish.lon),
            kind = TrackKind.CIRCUIT,
            start = line,
            outline = timeable.polylines,
            outlineHasDirection = timeable.drivingDirectionKnown,
            source = TrackSource(timeable.osmElements),
        )
        return Result.Found(track, timeable)
    }

    private fun angleBetween(a: Double, b: Double): Double {
        val d = kotlin.math.abs(normalizeDeg(a) - normalizeDeg(b))
        return if (d > 180.0) 360.0 - d else d
    }
}
