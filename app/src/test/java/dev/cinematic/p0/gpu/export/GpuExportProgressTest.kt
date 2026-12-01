package dev.cinematic.p0.gpu.export

import org.junit.Assert.*
import org.junit.Test

class GpuExportProgressTest {
    @Test fun countsReducedScansAndUnevenLastBandsForBothStrengthPaths() {
        val height = 513
        val toneHeight = exportToneSize(685, height).second
        assertEquals(19, toneHeight)
        for ((strength, fullScans) in listOf(0.0 to 3, .5 to 6)) {
            val progress = GpuExportProgress(height, toneHeight, strength)
            val fullScan = listOf(256, 256, 1)
            val rows = fullScan + listOf(toneHeight, toneHeight) + List(fullScans - 1) { fullScan }.flatten()
            var completed = 0
            var previous = 0f
            for (count in rows) {
                completed += count
                val next = progress.bandCompleted(count)
                assertEquals(completed.toFloat() / (fullScans * height + 2 * toneHeight), next, .000001f)
                assertTrue(next > previous)
                previous = next
            }
            assertEquals(1f, previous, 0f)
        }
    }
}
