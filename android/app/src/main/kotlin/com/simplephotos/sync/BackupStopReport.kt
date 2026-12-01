package com.simplephotos.sync

import androidx.work.WorkInfo

/**
 * N11b: what the backup worker logs when the system stops it mid-pass.
 *
 * Measured 2026-12-01 in the phone's own logs: every background pass is refused
 * its foreground service (Android 12+), so the system cuts it at ~10 min — and
 * the pass vanished from the logs mid-batch, with no line saying it was stopped,
 * why, or how far it got. These are the words that line carries.
 */
fun stopReasonName(reason: Int): String = when (reason) {
    WorkInfo.STOP_REASON_NOT_STOPPED -> "not_stopped"
    WorkInfo.STOP_REASON_CANCELLED_BY_APP -> "cancelled_by_app"
    WorkInfo.STOP_REASON_PREEMPT -> "preempt"
    WorkInfo.STOP_REASON_TIMEOUT -> "timeout"
    WorkInfo.STOP_REASON_DEVICE_STATE -> "device_state"
    WorkInfo.STOP_REASON_CONSTRAINT_BATTERY_NOT_LOW -> "battery_low"
    WorkInfo.STOP_REASON_CONSTRAINT_CHARGING -> "not_charging"
    WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY -> "network_lost"
    WorkInfo.STOP_REASON_CONSTRAINT_DEVICE_IDLE -> "device_idle"
    WorkInfo.STOP_REASON_CONSTRAINT_STORAGE_NOT_LOW -> "storage_low"
    WorkInfo.STOP_REASON_QUOTA -> "quota"
    WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION -> "background_restriction"
    WorkInfo.STOP_REASON_APP_STANDBY -> "app_standby"
    WorkInfo.STOP_REASON_USER -> "user"
    WorkInfo.STOP_REASON_SYSTEM_PROCESSING -> "system_processing"
    WorkInfo.STOP_REASON_ESTIMATED_APP_LAUNCH_TIME_CHANGED -> "estimated_launch_time_changed"
    else -> "unknown($reason)"
}

/** Context for the "stopped by the system" line: how far the pass got, and why it ended. */
fun backupStopContext(stopReason: Int, reached: Int, total: Int, uploaded: Int, adopted: Int): Map<String, String> =
    mapOf(
        "stopReason" to stopReasonName(stopReason),
        "reached" to reached.toString(),
        "total" to total.toString(),
        "uploaded" to uploaded.toString(),
        "adoptedFromServer" to adopted.toString(),
    )
