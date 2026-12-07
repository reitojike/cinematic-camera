package dev.cinematic.p0.rawcapture

import org.junit.Assert.*
import org.junit.Test

class ManualDevelopPolicyTest {
    @Test fun allUnknownConditionsBlockEveryGate() {
        assertEquals(ManualDevelopBlocker.entries.toSet(), ManualDevelopPolicy.blockers(ManualDevelopConditions()))
    }

    @Test fun everyCombinationRequiresAllEightConditionsToBeConfirmed() {
        val values = listOf<Boolean?>(null, false, true)
        var allowed = 0
        repeat(6561) { encoded -> // 3^8, including every unknown and unsafe combination.
            var remaining = encoded
            val flags = List(8) { values[remaining.mod(3)].also { remaining /= 3 } }
            val conditions = ManualDevelopConditions(
                foreground = flags[0], cameraSessionInUse = flags[1], recordingOrFinalizing = flags[2],
                rebindInProgress = flags[3], thermalAllowed = flags[4], storageAllowed = flags[5],
                rendererAvailable = flags[6], memoryBudgetConfirmed = flags[7],
            )
            val expected = flags[0] == true && flags[1] == false && flags[2] == false &&
                flags[3] == false && flags[4] == true && flags[5] == true &&
                flags[6] == true && flags[7] == true
            val canStart = ManualDevelopPolicy.blockers(conditions).isEmpty()
            assertEquals("combination $encoded", expected, canStart)
            if (canStart) allowed++
        }
        assertEquals(1, allowed)
    }

    @Test fun eachUnsafeOrUnknownGateReportsItsOwnReason() {
        val good = permittedConditions()
        val cases = listOf(
            ManualDevelopBlocker.FOREGROUND to good.copy(foreground = false),
            ManualDevelopBlocker.CAMERA_SESSION to good.copy(cameraSessionInUse = true),
            ManualDevelopBlocker.RECORDING_OR_FINALIZING to good.copy(recordingOrFinalizing = true),
            ManualDevelopBlocker.REBIND to good.copy(rebindInProgress = true),
            ManualDevelopBlocker.THERMAL to good.copy(thermalAllowed = null),
            ManualDevelopBlocker.STORAGE to good.copy(storageAllowed = false),
            ManualDevelopBlocker.RENDERER to good.copy(rendererAvailable = null),
            ManualDevelopBlocker.MEMORY to good.copy(memoryBudgetConfirmed = false),
        )
        cases.forEach { (reason, conditions) ->
            assertEquals(setOf(reason), ManualDevelopPolicy.blockers(conditions))
        }
    }
}

internal fun permittedConditions() = ManualDevelopConditions(
    foreground = true, cameraSessionInUse = false, recordingOrFinalizing = false,
    rebindInProgress = false, thermalAllowed = true, storageAllowed = true,
    rendererAvailable = true, memoryBudgetConfirmed = true,
)
