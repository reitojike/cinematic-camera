package dev.cinematic.p0.photoroll

import dev.cinematic.p0.rawcapture.ManualDevelopConditions

/** Only the current foreground photo screen may update common resource observations. */
internal class PhotoRollObservationAuthority {
    private var current: Any? = null
    @Synchronized fun foreground(owner: Any, visible: Boolean, publish: (ManualDevelopConditions) -> Unit) {
        if (visible) {
            current = owner
            publish(ManualDevelopConditions(foreground = true))
        } else if (current === owner) {
            current = null
            publish(ManualDevelopConditions(foreground = false))
        }
    }
    @Synchronized fun observed(owner: Any, conditions: ManualDevelopConditions, publish: (ManualDevelopConditions) -> Unit) {
        if (current === owner) publish(conditions)
    }
}

internal object PhotoRollObservationOwners { val authority = PhotoRollObservationAuthority() }
