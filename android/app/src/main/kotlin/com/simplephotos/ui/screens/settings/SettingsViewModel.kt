package com.simplephotos.ui.screens.settings

import android.content.Context
import android.content.IntentSender
import android.os.Build
import androidx.annotation.RequiresApi
import com.simplephotos.data.cleanup.DELETE_REQUEST_BATCH
import com.simplephotos.data.cleanup.FreeUpCandidate
import com.simplephotos.data.cleanup.FreeUpCheckFailed
import com.simplephotos.data.cleanup.FreeUpRepository
import com.simplephotos.sync.DiagnosticLogger
import kotlinx.coroutines.CancellationException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.simplephotos.data.local.AppDatabase
import com.simplephotos.data.remote.ApiService
import com.simplephotos.data.remote.dto.*
import com.simplephotos.data.repository.AuthRepository
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_BIOMETRIC_ENABLED
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_DIAGNOSTIC_LOGGING
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_SERVER_URL
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_THUMBNAIL_SIZE
import com.simplephotos.ui.components.ThumbnailSize
import com.simplephotos.ui.screens.viewer.KEY_CELLULAR_DATA_SAVER
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_USERNAME
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_WIFI_ONLY_BACKUP
import com.simplephotos.sync.SyncScheduler
import com.simplephotos.security.SecureGalleryCredential
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * ViewModel powering the Settings screen: account management (password change,
 * 2FA status), encryption mode admin controls, storage stats, backup server
 * configuration, user management (admin), and app preferences (thumbnail size,
 * Wi-Fi-only backup, biometric lock, diagnostic logging).
 */
@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val authRepo: AuthRepository,
    private val api: ApiService,
    private val db: AppDatabase,
    val dataStore: DataStore<Preferences>,
    @ApplicationContext private val appContext: Context,
    private val keyManager: com.simplephotos.crypto.KeyManager,
    private val freeUpRepo: FreeUpRepository,
) : ViewModel() {
    var serverUrl by mutableStateOf("")
    var username by mutableStateOf("")
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var message by mutableStateOf<String?>(null)

    // Storage stats
    var storageStats by mutableStateOf<StorageStatsResponse?>(null)
    var storageLoading by mutableStateOf(false)

    // Admin status
    var isAdmin by mutableStateOf(false)

    // Diagnostic logging toggle
    var diagnosticLogging by mutableStateOf(false)
        private set

    // Biometric lock
    var biometricEnabled by mutableStateOf(false)
        private set

    // Free up space (V6)
    var freeableBytes by mutableStateOf(0L)
    var freeableCount by mutableStateOf(0)
    /** How many of [freeableCount] are in the Secure Gallery. */
    var freeableSecured by mutableStateOf(0)
    var freeUpLoading by mutableStateOf(false)
    /** Android 11+: the system delete confirmation the screen must launch. */
    var pendingDeleteRequest by mutableStateOf<IntentSender?>(null)
        private set
    /** Set once the screen launched [pendingDeleteRequest] — a recreated screen must not launch it twice. */
    var deleteRequestLaunched by mutableStateOf(false)
        private set
    private val freeUpBatches = ArrayDeque<List<FreeUpCandidate>>()
    private var freeUpCurrentBatch: List<FreeUpCandidate>? = null
    private var freeUpDiag: DiagnosticLogger? = null
    private var freeUpDeleted = 0
    private var freeUpSkipped = 0

    // Thumbnail size (O6: Small / Normal / Large / Huge)
    var thumbnailSize by mutableStateOf(ThumbnailSize.DEFAULT)
        private set

    // 2FA status
    var totpEnabled by mutableStateOf(false)
        private set
    var totpLoading by mutableStateOf(true)
        private set

    // Audio backup
    var audioBackupEnabled by mutableStateOf(false)
    var audioBackupLoading by mutableStateOf(true)
    var togglingAudioBackup by mutableStateOf(false)

    // Backup servers
    var backupServers by mutableStateOf<List<com.simplephotos.data.remote.dto.BackupServer>>(emptyList())
    var backupServersLoaded by mutableStateOf(false)
    var recovering by mutableStateOf(false)

    // SSL status
    var sslEnabled by mutableStateOf(false)
    var sslLoading by mutableStateOf(true)

    // Scan
    var scanning by mutableStateOf(false)
    var scanResult by mutableStateOf<String?>(null)

    /** #49 — cap video quality at 1080p on a metered link. */
    var cellularDataSaver by mutableStateOf(true)
        private set

    /** N11a — automatic backup waits for Wi-Fi. On by default (what background backup always did). */
    var wifiOnlyBackup by mutableStateOf(true)
        private set

    init {
        viewModelScope.launch {
            val prefs = dataStore.data.first()
            serverUrl = prefs[KEY_SERVER_URL] ?: ""
            username = prefs[KEY_USERNAME] ?: ""
            diagnosticLogging = prefs[KEY_DIAGNOSTIC_LOGGING] ?: false
            biometricEnabled = prefs[KEY_BIOMETRIC_ENABLED] ?: false
            thumbnailSize = ThumbnailSize.fromStored(prefs[KEY_THUMBNAIL_SIZE])
            // Defaults ON — see KEY_CELLULAR_DATA_SAVER for why the asymmetry
            // favours not spending someone's mobile data by surprise.
            cellularDataSaver = prefs[KEY_CELLULAR_DATA_SAVER] ?: true
            wifiOnlyBackup = prefs[KEY_WIFI_ONLY_BACKUP] ?: true

            // Sync diagnostic logging toggle with server config (best-effort)
            syncDiagnosticsFromServer()
        }
        loadStorageStats()
        calculateFreeableSpace()
        load2faStatus()
        loadAudioBackupSetting()
        loadBackupServers()
        loadSslStatus()
    }

    fun loadStorageStats() {
        viewModelScope.launch {
            storageLoading = true
            try {
                storageStats = withContext(Dispatchers.IO) { api.getStorageStats() }
            } catch (_: Exception) {}
            storageLoading = false
        }
    }

    fun checkAdmin() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { api.listUsers() }
                isAdmin = true
            } catch (_: Exception) {
                isAdmin = false
            }
        }
    }

    fun changePassword(currentPassword: String, newPassword: String, onSuccess: () -> Unit) {
        viewModelScope.launch {
            loading = true
            error = null
            try {
                val response = withContext(Dispatchers.IO) {
                    api.changePassword(ChangePasswordRequest(currentPassword, newPassword))
                }
                if (response.isSuccessful) {
                    message = "Password changed successfully"
                    onSuccess()
                } else {
                    error = "Failed to change password (${response.code()})"
                }
            } catch (e: Exception) {
                error = "Failed to change password: ${e.message}"
            }
            loading = false
        }
    }



    fun toggleDiagnosticLogging() {
        viewModelScope.launch {
            diagnosticLogging = !diagnosticLogging
            dataStore.edit { it[KEY_DIAGNOSTIC_LOGGING] = diagnosticLogging }

            // Best-effort: notify server of the client diagnostics state change
            try {
                withContext(Dispatchers.IO) {
                    api.updateDiagnosticsConfig(
                        UpdateDiagnosticsConfigRequest(
                            clientDiagnosticsEnabled = diagnosticLogging
                        )
                    )
                }
            } catch (_: Exception) {
                // Non-critical — local toggle still works independently
            }
        }
    }

    /**
     * Sync local diagnostic logging toggle with the server's
     * `client_diagnostics_enabled` setting. Best-effort — if the server
     * is unreachable or the user isn't admin, the local toggle is unaffected.
     */
    private fun syncDiagnosticsFromServer() {
        viewModelScope.launch {
            try {
                val config = withContext(Dispatchers.IO) { api.getDiagnosticsConfig() }
                diagnosticLogging = config.clientDiagnosticsEnabled
                dataStore.edit { it[KEY_DIAGNOSTIC_LOGGING] = diagnosticLogging }
            } catch (_: Exception) {
                // Best-effort — keep local value if server call fails
            }
        }
    }

    fun toggleBiometric() {
        viewModelScope.launch {
            biometricEnabled = !biometricEnabled
            dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = biometricEnabled }
        }
    }

    /**
     * Verify password with the server, then enable biometric lock.
     * Also stores the password in EncryptedSharedPreferences so that
     * Secure Albums can auto-unlock via biometric without re-entering it.
     */
    fun enableBiometricWithPassword(password: String, onSuccess: () -> Unit, onError: (String) -> Unit) {
        viewModelScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    api.verifyPassword(VerifyPasswordRequest(password))
                }
                if (response.isSuccessful) {
                    biometricEnabled = true
                    dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = true }
                    // Persist password for Secure Gallery biometric auto-unlock.
                    // Non-fatal on failure (logged inside): biometric is on, but
                    // the secure gate will ask for the password.
                    SecureGalleryCredential.store(appContext, password)
                    onSuccess()
                } else {
                    onError("Incorrect password")
                }
            } catch (e: retrofit2.HttpException) {
                onError("Incorrect password")
            } catch (e: Exception) {
                onError("Verification failed: ${e.message}")
            }
        }
    }

    fun disableBiometric() {
        viewModelScope.launch {
            biometricEnabled = false
            dataStore.edit { it[KEY_BIOMETRIC_ENABLED] = false }
            // Clear stored Secure Gallery password when biometric is disabled
            SecureGalleryCredential.clear(appContext)
        }
    }

    fun chooseThumbnailSize(size: ThumbnailSize) {
        thumbnailSize = size
        viewModelScope.launch {
            try {
                dataStore.edit { it[KEY_THUMBNAIL_SIZE] = size.stored }
            } catch (e: Exception) {
                android.util.Log.e("SettingsViewModel", "could not save thumbnail size = ${size.stored}", e)
                error = "Could not save the thumbnail size: ${e.message}"
            }
        }
    }

    /**
     * Toggle the #49 cellular data saver.
     *
     * The viewer reads this straight from DataStore rather than through this
     * ViewModel, so the change reaches an already-open player without any
     * plumbing between the two screens.
     */
    fun toggleCellularDataSaver() {
        val next = !cellularDataSaver
        cellularDataSaver = next
        viewModelScope.launch {
            dataStore.edit { it[KEY_CELLULAR_DATA_SAVER] = next }
        }
    }

    /**
     * N11c — has the user turned battery optimisation off for the app? Only
     * then may a background backup pass run as a foreground service (and so
     * past Android's ~10 min cap). `null` until read.
     */
    var backgroundBackupAllowed by mutableStateOf<Boolean?>(null)
        private set

    /** Re-read the exemption — on open, and whenever the user returns from the system dialog. */
    fun refreshBackgroundBackup() {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        backgroundBackupAllowed = pm?.isIgnoringBatteryOptimizations(appContext.packageName)
        if (pm == null) android.util.Log.w("SettingsViewModel", "no PowerManager — background backup state unknown")
    }

    /**
     * Toggle Wi-Fi-only backup (N11a) and re-arm the schedule so the change
     * applies to the periodic and new-media backups right away.
     */
    fun toggleWifiOnlyBackup() {
        val next = !wifiOnlyBackup
        wifiOnlyBackup = next
        viewModelScope.launch {
            try {
                dataStore.edit { it[KEY_WIFI_ONLY_BACKUP] = next }
                SyncScheduler.schedule(appContext, next)
            } catch (e: Exception) {
                android.util.Log.e("SettingsViewModel", "could not apply Wi-Fi-only backup = $next", e)
                error = "Could not change the backup network setting: ${e.message}"
            }
        }
    }

    // ── 2FA Status ───────────────────────────────────────────────────────

    private fun load2faStatus() {
        viewModelScope.launch {
            totpLoading = true
            try {
                val status = withContext(Dispatchers.IO) { api.get2faStatus() }
                totpEnabled = status.totpEnabled
            } catch (_: Exception) {
                // Endpoint may not be available — leave default
            }
            totpLoading = false
        }
    }

    fun disable2fa(code: String, onSuccess: () -> Unit, onError: (String) -> Unit) {
        viewModelScope.launch {
            try {
                val response = withContext(Dispatchers.IO) {
                    api.disable2fa(com.simplephotos.data.remote.dto.TotpDisableRequest(code))
                }
                if (response.isSuccessful) {
                    totpEnabled = false
                    onSuccess()
                } else {
                    onError("Invalid code")
                }
            } catch (e: retrofit2.HttpException) {
                onError("Invalid code")
            } catch (e: Exception) {
                onError("Failed: ${e.message}")
            }
        }
    }

    // ── Backup servers ───────────────────────────────────────────────────

    private fun loadBackupServers() {
        viewModelScope.launch {
            try {
                val res = withContext(Dispatchers.IO) { api.listBackupServers() }
                backupServers = res.servers
            } catch (_: Exception) {}
            backupServersLoaded = true
        }
    }

    fun recoverFromBackup(serverId: String) {
        viewModelScope.launch {
            recovering = true
            error = null
            try {
                val res = withContext(Dispatchers.IO) { api.recoverFromBackup(serverId) }
                message = res.message
            } catch (e: Exception) {
                error = "Recovery failed: ${e.message}"
            }
            recovering = false
        }
    }

    // ── Audio backup ─────────────────────────────────────────────────────

    private fun loadAudioBackupSetting() {
        viewModelScope.launch {
            audioBackupLoading = true
            try {
                val res = withContext(Dispatchers.IO) { api.getAudioBackupSetting() }
                audioBackupEnabled = res.audioBackupEnabled
            } catch (_: Exception) {}
            audioBackupLoading = false
        }
    }

    fun toggleAudioBackup() {
        viewModelScope.launch {
            togglingAudioBackup = true
            try {
                val newVal = !audioBackupEnabled
                val res = withContext(Dispatchers.IO) {
                    api.setAudioBackupSetting(com.simplephotos.data.remote.dto.SetAudioBackupRequest(newVal))
                }
                audioBackupEnabled = res.audioBackupEnabled
                message = res.message

                // When enabling audio backup, trigger a server-side scan so
                // existing audio files in the storage directory get registered
                // immediately instead of waiting for the next autoscan cycle.
                if (res.audioBackupEnabled) {
                    withContext(Dispatchers.IO) { api.scanAndRegister() }
                }
            } catch (e: Exception) {
                error = "Failed to update audio backup: ${e.message}"
            }
            togglingAudioBackup = false
        }
    }

    // ── SSL/TLS ──────────────────────────────────────────────────────────

    private fun loadSslStatus() {
        viewModelScope.launch {
            sslLoading = true
            try {
                val res = withContext(Dispatchers.IO) { api.getSslStatus() }
                sslEnabled = res.enabled
            } catch (_: Exception) {}
            sslLoading = false
        }
    }

    // ── Scan for new files ───────────────────────────────────────────────

    fun scanForNewFiles() {
        viewModelScope.launch {
            scanning = true
            scanResult = null
            error = null
            try {
                val res = withContext(Dispatchers.IO) { api.scanAndRegister() }
                scanResult = if (res.registered > 0)
                    "Found and registered ${res.registered} new file${if (res.registered > 1) "s" else ""}."
                else "No new files found."
            } catch (e: Exception) {
                error = "Scan failed: ${e.message}"
            }
            scanning = false
        }
    }

    /**
     * Count what Free up space would delete (V6): SYNCED device files whose exact
     * bytes the server proves it holds on disk — secured photos included. No file
     * is hashed here (that happens right before deleting), so this is "up to".
     */
    fun calculateFreeableSpace() {
        viewModelScope.launch {
            val diag = DiagnosticLogger(api, diagnosticLogging)
            try {
                val scan = freeUpRepo.scan(diag)
                freeableCount = scan.plan.candidates.size
                freeableSecured = scan.plan.securedCount
                freeableBytes = scan.bytes
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diag.error(FREE_UP_TAG, "Free up scan failed — showing nothing freeable", mapOf(
                    "error" to (e.message ?: e.javaClass.name),
                ))
                freeableCount = 0
                freeableSecured = 0
                freeableBytes = 0L
            } finally {
                diag.flush()
            }
        }
    }

    /**
     * Delete the proven device files (V6). Re-scans, re-hashes every file, then on
     * Android 11+ hands the list to the system's own delete confirmation via
     * [pendingDeleteRequest] (one per [DELETE_REQUEST_BATCH]); older Android
     * deletes directly. Room forgets a file only once MediaStore confirms it gone.
     */
    fun freeUpSpace() {
        if (freeUpLoading) return
        viewModelScope.launch {
            freeUpLoading = true
            val diag = DiagnosticLogger(api, diagnosticLogging)
            freeUpDiag = diag
            freeUpDeleted = 0
            freeUpSkipped = 0
            try {
                val scan = freeUpRepo.scan(diag)
                val proven = freeUpRepo.verify(scan.plan, diag)
                freeUpSkipped = scan.plan.skipped + (scan.plan.candidates.size - proven.size)
                if (proven.isEmpty()) {
                    diag.info(FREE_UP_TAG, "Free up: nothing proven — no delete requested")
                    finishFreeUp("Nothing to free up — no file on this device is verified on the server.")
                    return@launch
                }
                freeUpBatches.clear()
                freeUpBatches.addAll(proven.chunked(DELETE_REQUEST_BATCH))
                diag.info(FREE_UP_TAG, "Free up: requesting delete", mapOf(
                    "files" to proven.size.toString(),
                    "secured" to proven.count { it.secured }.toString(),
                    "batches" to freeUpBatches.size.toString(),
                ))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    requestNextDeleteBatch()
                } else {
                    for (batch in freeUpBatches) freeUpDeleted += freeUpRepo.deleteDirect(batch, diag)
                    freeUpBatches.clear()
                    finishFreeUp(null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diag.error(FREE_UP_TAG, "Free up failed — nothing further deleted", mapOf(
                    "error" to (e.message ?: e.javaClass.name),
                    "deletedSoFar" to freeUpDeleted.toString(),
                ))
                freeUpBatches.clear()
                error = if (e is FreeUpCheckFailed) {
                    "Couldn't confirm what the server holds, so nothing was deleted. Check the server is up to date and reachable."
                } else {
                    "Failed to free up space: ${e.message}"
                }
                finishFreeUp(null, summary = freeUpDeleted > 0)
            }
        }
    }

    fun onDeleteRequestLaunched() {
        deleteRequestLaunched = true
    }

    /** The system said yes or no to [pendingDeleteRequest]. */
    fun onDeleteRequestResult(granted: Boolean) {
        val batch = freeUpCurrentBatch
        pendingDeleteRequest = null
        deleteRequestLaunched = false
        freeUpCurrentBatch = null
        val diag = freeUpDiag ?: DiagnosticLogger(api, diagnosticLogging)
        viewModelScope.launch {
            try {
                if (batch == null) {
                    diag.warn(FREE_UP_TAG, "Free up: delete result with no batch in flight — ignored", mapOf(
                        "granted" to granted.toString(),
                    ))
                    return@launch
                }
                if (!granted) {
                    diag.info(FREE_UP_TAG, "Free up: user declined the system delete", mapOf(
                        "batchFiles" to batch.size.toString(),
                        "batchesLeft" to freeUpBatches.size.toString(),
                    ))
                    freeUpBatches.clear()
                    finishFreeUp(if (freeUpDeleted == 0) "Nothing was deleted." else null)
                    return@launch
                }
                freeUpDeleted += freeUpRepo.settle(batch, diag)
                when {
                    freeUpBatches.isEmpty() -> finishFreeUp(null)
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> requestNextDeleteBatch()
                    // Only API 30+ ever gets a delete request, so this is unreachable;
                    // if it isn't, fail loudly (caught + logged below) rather than drop batches.
                    else -> throw IllegalStateException("delete-request result on API ${Build.VERSION.SDK_INT}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diag.error(FREE_UP_TAG, "Free up: settling a batch failed", mapOf(
                    "error" to (e.message ?: e.javaClass.name),
                ))
                freeUpBatches.clear()
                error = "Failed to finish freeing up space: ${e.message}"
                finishFreeUp(null, summary = freeUpDeleted > 0)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun requestNextDeleteBatch() {
        val batch = freeUpBatches.removeFirst()
        freeUpCurrentBatch = batch
        deleteRequestLaunched = false
        pendingDeleteRequest = freeUpRepo.deleteRequest(batch)
    }

    /** [summary] false: an error already told the user, and nothing was deleted to report. */
    private suspend fun finishFreeUp(override: String?, summary: Boolean = true) {
        if (override != null || summary) message = override ?: buildString {
            append("Deleted $freeUpDeleted file")
            if (freeUpDeleted != 1) append("s")
            append(" from this device")
            if (freeUpSkipped > 0) append(" ($freeUpSkipped kept — not verified on the server)")
            append(".")
        }
        freeUpDiag?.flush()
        freeUpDiag = null
        freeUpLoading = false
        calculateFreeableSpace()
    }

    fun logout(onLoggedOut: () -> Unit) {
        viewModelScope.launch {
            loading = true
            try {
                authRepo.logout()
                onLoggedOut()
            } catch (e: Exception) {
                error = e.message
            } finally {
                loading = false
            }
        }
    }
}

private const val FREE_UP_TAG = "FreeUpSpace"
