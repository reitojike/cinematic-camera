package dev.cinematic.p0.face

import kotlin.math.abs

internal object FaceBoxComparison {
    data class Match(val a: Int, val b: Int, val iou: Double, val dx: Double, val dy: Double) {
        val passed get() = iou >= 0.75 && dx <= 0.10 && dy <= 0.10
    }

    data class Result(val pairs: List<Match>, val unmatchedA: Int, val unmatchedB: Int) {
        val countsEqual get() = unmatchedA == unmatchedB
        val passed get() = pairs.isNotEmpty() && unmatchedA == 0 && unmatchedB == 0 && pairs.all { it.passed }
    }

    fun compare(a: List<NormalizedFaceBox>, b: List<NormalizedFaceBox>): Result {
        val candidates = buildList {
            a.forEachIndexed { i, x ->
                b.forEachIndexed { j, y ->
                    val w = minOf(x.u1, y.u1) - maxOf(x.u0, y.u0)
                    val h = minOf(x.v1, y.v1) - maxOf(x.v0, y.v0)
                    if (w > 0 && h > 0) {
                        val intersection = w.toDouble() * h
                        add(Match(i, j, intersection / (x.area + y.area - intersection),
                            abs(x.u0.toDouble() - y.u0 + x.u1 - y.u1) / (2 * x.width),
                            abs(x.v0.toDouble() - y.v0 + x.v1 - y.v1) / (2 * x.height)))
                    }
                }
            }
        }
        val usedA = BooleanArray(a.size)
        val usedB = BooleanArray(b.size)
        val pairs = candidates.sortedByDescending { it.iou }.filter { match ->
            if (usedA[match.a] || usedB[match.b]) false else {
                usedA[match.a] = true
                usedB[match.b] = true
                true
            }
        }
        return Result(pairs, a.size - pairs.size, b.size - pairs.size)
    }
}
