package dev.cinematic.p0

import android.os.PowerManager

/** Stop when Android reports SEVERE or a higher thermal status. */
internal fun shouldStopForThermalStatus(status: Int) = status >= PowerManager.THERMAL_STATUS_SEVERE
