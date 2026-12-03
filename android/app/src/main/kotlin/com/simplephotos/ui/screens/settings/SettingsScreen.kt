/**
 * Composable screen that displays and manages user-configurable application settings.
 */
package com.simplephotos.ui.screens.settings

import com.simplephotos.BuildConfig
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import android.util.Log
import android.widget.Toast
import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.simplephotos.data.remote.dto.*
import com.simplephotos.R
import com.simplephotos.ui.components.SpButton
import com.simplephotos.ui.components.SpButtonVariant
import androidx.compose.ui.res.painterResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onLogout: () -> Unit,
    onSetup2fa: () -> Unit,
    onBackupFolders: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val scrollState = rememberScrollState()

    // Check admin status on first compose
    LaunchedEffect(Unit) {
        viewModel.checkAdmin()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painter = painterResource(R.drawable.ic_back_arrow), contentDescription = "Back", modifier = Modifier.size(24.dp))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            val uriHandler = LocalUriHandler.current
            val browserContext = LocalContext.current
            // Open a URL in the external browser, logging + toasting on failure
            // (e.g. no browser installed → ActivityNotFoundException). The path
            // is appended to serverUrl with any trailing slash trimmed.
            val openInBrowser: (String) -> Unit = openInBrowser@{ path ->
                val base = viewModel.serverUrl.trimEnd('/')
                if (base.isBlank()) return@openInBrowser
                val url = if (path.isBlank()) base else "$base/${path.trimStart('/')}"
                try {
                    uriHandler.openUri(url)
                } catch (e: Exception) {
                    Log.e("SettingsScreen", "Failed to open $url in browser", e)
                    Toast.makeText(browserContext, "No app found to open $url", Toast.LENGTH_LONG).show()
                }
            }

            // ── Account ──────────────────────────────────────────────────
            SettingsCard(title = "Account", icon = Icons.Default.Person) {
                SettingsRow("Server", viewModel.serverUrl)
                SettingsRow("Username", viewModel.username)
                SettingsRow("Mode", "Encrypted")

                // ── Change Password (inline) ─────────────────────────────
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                AccountChangePasswordSection(viewModel)

                // ── Two-Factor Authentication (inline) ───────────────────
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                Text("Two-Factor Authentication", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))

                if (viewModel.totpLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else if (viewModel.totpEnabled) {
                    // 2FA is enabled — show status and disable option
                    var showDisableDialog by remember { mutableStateOf(false) }
                    var disableCode by remember { mutableStateOf("") }
                    var disableError by remember { mutableStateOf<String?>(null) }
                    var disabling by remember { mutableStateOf(false) }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color(0xFF22C55E))
                            Spacer(Modifier.width(6.dp))
                            Text("Enabled", color = Color(0xFF22C55E))
                        }
                        OutlinedButton(
                            onClick = { showDisableDialog = true },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                        ) { Text("Disable") }
                    }

                    if (showDisableDialog) {
                        AlertDialog(
                            onDismissRequest = { if (!disabling) showDisableDialog = false },
                            title = { Text("Disable 2FA") },
                            text = {
                                Column {
                                    Text("Enter your current TOTP code to disable two-factor authentication.")
                                    Spacer(Modifier.height(12.dp))
                                    OutlinedTextField(
                                        value = disableCode,
                                        onValueChange = { disableCode = it.filter { c -> c.isDigit() }.take(6); disableError = null },
                                        label = { Text("6-digit code") },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        isError = disableError != null,
                                        supportingText = disableError?.let { e -> { Text(e) } },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = !disabling
                                    )
                                }
                            },
                            confirmButton = {
                                Button(
                                    onClick = {
                                        disabling = true
                                        viewModel.disable2fa(disableCode,
                                            onSuccess = { disabling = false; showDisableDialog = false; disableCode = "" },
                                            onError = { disabling = false; disableError = it }
                                        )
                                    },
                                    enabled = disableCode.length == 6 && !disabling,
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                                ) {
                                    if (disabling) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
                                    Text("Disable 2FA")
                                }
                            },
                            dismissButton = { TextButton(onClick = { showDisableDialog = false; disableCode = "" }, enabled = !disabling) { Text("Cancel") } }
                        )
                    }
                } else {
                    // 2FA is disabled — show setup button
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Not enabled", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        SpButton("Enable 2FA", onClick = onSetup2fa, variant = SpButtonVariant.Secondary, fontSize = 14)
                    }
                }
            }

            // ── Biometric Lock ───────────────────────────────────────────
            SettingsCard(title = "Security", iconPainter = painterResource(R.drawable.ic_locks)) {
                Text(
                    "Require fingerprint or face unlock to open the app.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))

                // Password verification dialog state
                var showBiometricPasswordDialog by remember { mutableStateOf(false) }
                var biometricPassword by remember { mutableStateOf("") }
                var biometricPasswordError by remember { mutableStateOf<String?>(null) }
                var biometricPasswordVisible by remember { mutableStateOf(false) }
                var biometricVerifying by remember { mutableStateOf(false) }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Biometric Lock")
                    Switch(
                        checked = viewModel.biometricEnabled,
                        onCheckedChange = { enabling ->
                            if (enabling) {
                                // Prompt for password before enabling
                                biometricPassword = ""
                                biometricPasswordError = null
                                showBiometricPasswordDialog = true
                            } else {
                                // Disabling doesn't need verification
                                viewModel.disableBiometric()
                            }
                        }
                    )
                }

                if (showBiometricPasswordDialog) {
                    AlertDialog(
                        onDismissRequest = {
                            if (!biometricVerifying) {
                                showBiometricPasswordDialog = false
                            }
                        },
                        icon = { Icon(painter = painterResource(R.drawable.ic_locks), contentDescription = null, modifier = Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary) },
                        title = { Text("Enable Biometric Lock") },
                        text = {
                            Column {
                                Text(
                                    "Enter your password to enable biometric lock.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(12.dp))
                                OutlinedTextField(
                                    value = biometricPassword,
                                    onValueChange = {
                                        biometricPassword = it
                                        biometricPasswordError = null
                                    },
                                    label = { Text("Password") },
                                    singleLine = true,
                                    visualTransformation = if (biometricPasswordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                    trailingIcon = {
                                        IconButton(onClick = { biometricPasswordVisible = !biometricPasswordVisible }) {
                                            Icon(
                                                imageVector = if (biometricPasswordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                                contentDescription = if (biometricPasswordVisible) "Hide password" else "Show password"
                                            )
                                        }
                                    },
                                    isError = biometricPasswordError != null,
                                    supportingText = biometricPasswordError?.let { err -> { Text(err) } },
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = !biometricVerifying
                                )
                            }
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    biometricVerifying = true
                                    viewModel.enableBiometricWithPassword(
                                        password = biometricPassword,
                                        onSuccess = {
                                            biometricVerifying = false
                                            showBiometricPasswordDialog = false
                                            biometricPassword = ""
                                        },
                                        onError = { errorMsg ->
                                            biometricVerifying = false
                                            biometricPasswordError = errorMsg
                                        }
                                    )
                                },
                                enabled = biometricPassword.isNotEmpty() && !biometricVerifying
                            ) {
                                if (biometricVerifying) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                }
                                Text("Enable")
                            }
                        },
                        dismissButton = {
                            TextButton(
                                onClick = {
                                    showBiometricPasswordDialog = false
                                    biometricPassword = ""
                                },
                                enabled = !biometricVerifying
                            ) {
                                Text("Cancel")
                            }
                        }
                    )
                }
            }

            // ── Backup (N11) ─────────────────────────────────────────────
            SettingsCard(title = "Backup", icon = Icons.Default.CloudUpload) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f, fill = false).padding(end = 12.dp)) {
                        Text("Wi-Fi only")
                        Text(
                            if (viewModel.wifiOnlyBackup) "Automatic backup waits for Wi-Fi"
                            else "Automatic backup also uses mobile data",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = viewModel.wifiOnlyBackup,
                        onCheckedChange = { viewModel.toggleWifiOnlyBackup() }
                    )
                }
                Spacer(Modifier.height(12.dp))
                // N11c — battery optimisation off = Android lets a background pass
                // keep its foreground service instead of cutting it at ~10 min.
                // Re-read on every resume: the user grants it in a system dialog.
                // NOT `LifecycleResumeEffect` — it crashes on this Compose UI (N12).
                val backupLifecycle = LocalLifecycleOwner.current
                DisposableEffect(backupLifecycle) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshBackgroundBackup()
                    }
                    backupLifecycle.lifecycle.addObserver(observer)
                    onDispose { backupLifecycle.lifecycle.removeObserver(observer) }
                }
                val backupContext = LocalContext.current
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f, fill = false).padding(end = 12.dp)) {
                        Text("Background backup")
                        Text(
                            when (viewModel.backgroundBackupAllowed) {
                                true -> "Allowed — large backups keep going with the app closed"
                                false -> "Limited — Android pauses large backups after ~10 minutes in the background"
                                null -> "Checking…"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (viewModel.backgroundBackupAllowed == false) {
                        TextButton(onClick = {
                            val ask = Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${backupContext.packageName}")
                            )
                            try {
                                backupContext.startActivity(ask)
                            } catch (e: ActivityNotFoundException) {
                                // Some vendors drop the direct dialog: open the list instead.
                                Log.w("SettingsScreen", "no battery-optimisation dialog; opening the list", e)
                                try {
                                    backupContext.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                } catch (e2: ActivityNotFoundException) {
                                    Log.e("SettingsScreen", "no battery-optimisation settings screen at all", e2)
                                    Toast.makeText(backupContext,
                                        "Open Android Settings → Apps → Simple Photos → Battery → Unrestricted",
                                        Toast.LENGTH_LONG).show()
                                }
                            }
                        }) { Text("Allow") }
                    }
                }
            }

            // ── Display ──────────────────────────────────────────────────
            SettingsCard(title = "Display", icon = Icons.Default.GridView) {
                Text(
                    "Choose how large thumbnails appear in the photo grid.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f, fill = false).padding(end = 12.dp)) {
                        Text("Thumbnail Size")
                        Text(
                            if (viewModel.thumbnailSize == "large") "Large — fewer, bigger thumbnails"
                            else "Normal — more thumbnails per row",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(
                        modifier = Modifier.wrapContentWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            "Normal",
                            style = MaterialTheme.typography.labelSmall,
                            softWrap = false,
                            maxLines = 1,
                            color = if (viewModel.thumbnailSize == "normal") MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Switch(
                            checked = viewModel.thumbnailSize == "large",
                            onCheckedChange = { viewModel.toggleThumbnailSize() }
                        )
                        Text(
                            "Large",
                            style = MaterialTheme.typography.labelSmall,
                            softWrap = false,
                            maxLines = 1,
                            color = if (viewModel.thumbnailSize == "large") MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                // ── Cellular data saver (#49) ────────────────────────────
                Text(
                    "Play videos at a lower resolution on mobile data. Turn this " +
                        "off to always play the highest quality available.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f, fill = false).padding(end = 12.dp)) {
                        Text("Cellular Data Saver")
                        Text(
                            if (viewModel.cellularDataSaver) "Videos capped at 1080p on mobile data"
                            else "Always play the highest quality",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = viewModel.cellularDataSaver,
                        onCheckedChange = { viewModel.toggleCellularDataSaver() }
                    )
                }
            }

            // ── Storage Stats ────────────────────────────────────────────
            SettingsCard(title = "Storage", iconPainter = painterResource(R.drawable.ic_floppy_disk)) {
                val stats = viewModel.storageStats
                if (viewModel.storageLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                } else if (stats != null) {
                    StorageBar(stats)
                    Spacer(Modifier.height(8.dp))
                    SettingsRow("Photos", "${stats.photoCount} files (${formatBytes(stats.photoBytes)})")
                    SettingsRow("Videos", "${stats.videoCount} files (${formatBytes(stats.videoBytes)})")
                    SettingsRow("Total Used", formatBytes(stats.userTotalBytes))
                    SettingsRow("Disk Free", formatBytes(stats.fsFreeBytes))
                    SettingsRow("Disk Total", formatBytes(stats.fsTotalBytes))
                } else {
                    Text("Unable to load stats", style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(4.dp))
                SpButton("Refresh", onClick = { viewModel.loadStorageStats() }, variant = SpButtonVariant.Ghost, fontSize = 14)
            }

            // ── Backup Folders ───────────────────────────────────────────
            SettingsCard(title = "Backup Folders", iconPainter = painterResource(R.drawable.ic_image)) {
                Text(
                    "Choose which folders on your device to back up. Camera is backed up by default.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                SpButton(
                    "Select Backup Folders",
                    onClick = onBackupFolders,
                    variant = SpButtonVariant.Secondary,
                    fontSize = 14,
                    leadingIcon = painterResource(R.drawable.ic_folder),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // ── Free Up Space (V6) ───────────────────────────────────────
            var showFreeUpDialog by remember { mutableStateOf(false) }
            // Android 11+: the system's own delete confirmation. RESULT_OK means
            // the system deleted the files; anything else means it did not.
            val deleteLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartIntentSenderForResult()
            ) { result -> viewModel.onDeleteRequestResult(result.resultCode == Activity.RESULT_OK) }
            val pendingDelete = viewModel.pendingDeleteRequest
            LaunchedEffect(pendingDelete, viewModel.deleteRequestLaunched) {
                if (pendingDelete != null && !viewModel.deleteRequestLaunched) {
                    viewModel.onDeleteRequestLaunched()
                    deleteLauncher.launch(IntentSenderRequest.Builder(pendingDelete).build())
                }
            }

            SettingsCard(title = "Free Up Space", icon = Icons.Default.CleaningServices) {
                if (viewModel.freeableCount > 0) {
                    Text(
                        "${viewModel.freeableCount} photos and videos verified on the server can be removed from this device, freeing up ${formatBytes(viewModel.freeableBytes)}." +
                            if (viewModel.freeableSecured > 0) " ${viewModel.freeableSecured} of them are in your Secure Gallery." else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { showFreeUpDialog = true },
                        enabled = !viewModel.freeUpLoading,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        )
                    ) {
                        if (viewModel.freeUpLoading) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Icon(Icons.Default.DeleteForever, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Free Up ${formatBytes(viewModel.freeableBytes)}")
                    }
                } else {
                    Text(
                        "No backed-up photos to remove from this device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (showFreeUpDialog) {
                AlertDialog(
                    onDismissRequest = { showFreeUpDialog = false },
                    icon = { Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                    title = { Text("Free Up Space?") },
                    text = {
                        Text(
                            "This will permanently delete up to ${viewModel.freeableCount} photos and videos from this device" +
                                (if (viewModel.freeableSecured > 0) ", including ${viewModel.freeableSecured} in your Secure Gallery" else "") +
                                ". Each file is re-checked against the server copy first; anything that doesn't match is kept.\n\n" +
                                "You'll free up approximately ${formatBytes(viewModel.freeableBytes)}. They also leave your phone's own gallery app.\n\n" +
                                "This cannot be undone on the device. The files stay on your server."
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                showFreeUpDialog = false
                                viewModel.freeUpSpace()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                        ) {
                            Text("Delete from Device")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showFreeUpDialog = false }) {
                            Text("Cancel")
                        }
                    }
                )
            }


            // ── Diagnostic Logging ───────────────────────────────────────
            SettingsCard(title = "Troubleshooting", icon = Icons.Default.BugReport) {
                Text(
                    "When enabled, the app sends detailed backup logs to the server to help diagnose upload issues.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Diagnostic Logging")
                    Switch(
                        checked = viewModel.diagnosticLogging,
                        onCheckedChange = { viewModel.toggleDiagnosticLogging() }
                    )
                }
            }


            // ── Active Server ────────────────────────────────────────────
            SettingsCard(title = "Active Server", icon = Icons.Default.Dns) {
                SettingsRow("URL", viewModel.serverUrl, onClick = { openInBrowser("") })
                SettingsRow("Status", "Connected")
            }

            // ── Manage Users (admin) ─────────────────────────────────────
            if (viewModel.isAdmin) {
                SettingsCard(title = "Manage Users", icon = Icons.Default.Group) {
                    Text(
                        "User management is available in the web interface.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    SpButton(
                        "Manage Users in Browser",
                        onClick = { openInBrowser("settings") },
                        variant = SpButtonVariant.Secondary,
                        fontSize = 14,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }


            // ── About ────────────────────────────────────────────────────
            SettingsCard(title = "About", icon = Icons.Default.Info) {
                Text("Simple Photos", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                // Read from BuildConfig so the bump-version script (which edits
                // build.gradle.kts versionName/versionCode) is the single source
                // of truth — no more hardcoded string drifting out of date.
                Text(
                    "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    // Encryption is always on — it is not optional — matching the
                    // README and web app copy.
                    "A self-hosted photo & video library with end-to-end encryption.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // ── Credits & Links ──────────────────────────────────────────
            SettingsCard(title = "Credits & Links", iconPainter = painterResource(R.drawable.ic_star)) {
                val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(painter = painterResource(R.drawable.ic_star), contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text("Icons", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            "Custom icons by Angus_87 on Flaticon",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { uriHandler.openUri("https://www.flaticon.com/authors/angus-87") }
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(painter = painterResource(R.drawable.ic_shared), contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text("Source Code", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            "github.com/wulfic/simple-photos",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { uriHandler.openUri("https://github.com/wulfic/simple-photos") }
                        )
                    }
                }
            }

            // ── Messages ─────────────────────────────────────────────────
            viewModel.error?.let { err ->
                Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            viewModel.message?.let { msg ->
                Text(msg, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
            }

            // ── Logout ───────────────────────────────────────────────────
            SpButton(
                "Log Out",
                onClick = { viewModel.logout(onLogout) },
                variant = SpButtonVariant.Danger,
                fontSize = 14,
                enabled = !viewModel.loading,
                loading = viewModel.loading,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(32.dp))
        }
    }
}
