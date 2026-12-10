package com.simplephotos.ui.screens.library

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Rename-dialog state shared by the person and pet detail screens (R2, TODO §4f).
 *
 * Owner report: "Save does nothing and the box stays up". The dialog closed only
 * after the request returned and showed nothing while it was in flight, so a
 * slow server rename looked like a dead button; a failure closed the dialog and
 * replaced the whole photo grid with the error. Now the dialog says it is
 * saving, refuses a second submit, closes only on success, and keeps the
 * failure message on screen next to what the user typed.
 */
class ClusterRenameState {
    var saving by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun clearError() {
        error = null
    }

    /**
     * Run one rename. A submit while one is in flight is ignored ([RenameOutcome.Skipped]).
     * [report] is called with the failure message so the caller can log it.
     */
    suspend fun submit(
        input: String,
        rename: suspend (String) -> Unit,
        report: suspend (String) -> Unit,
    ): RenameOutcome {
        if (saving) return RenameOutcome.Skipped
        saving = true
        error = null
        try {
            val outcome = performClusterRename(input, rename)
            if (outcome is RenameOutcome.Failed) {
                error = outcome.message
                report(outcome.message)
            }
            return outcome
        } finally {
            saving = false
        }
    }
}
