package com.simplephotos.ui.screens.securegallery

import android.util.Log
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.simplephotos.security.SecureGalleryCredential
import com.simplephotos.security.secureBiometricOffered

@Composable
fun SecureGalleryScreen(
    onBack: () -> Unit,
    // V1 deep link (a secure photo opened in a new window): applied only after
    // the password gate below — see SecureDeepLink.
    openAlbumId: String? = null,
    openItemId: String? = null,
    // Q11: the screen went off and the gallery locked — leave for the regular
    // gallery (the nav graph shows the "locked · Unlock" bar there).
    onLocked: () -> Unit,
    viewModel: SecureGalleryViewModel = hiltViewModel()
) {
    LaunchedEffect(Unit) { viewModel.setDeepLink(openAlbumId, openItemId) }

    // Q11: ANY screen-off locks at once (owner). Repeats for one screen-off are
    // no-ops in the view-model, so this leaves once.
    LockOnScreenOff { reason ->
        if (viewModel.lockForScreenOff(reason)) onLocked()
    }

    // O7: the unlock token is renewed only while this screen (gallery, album or
    // viewer — all drawn here) is STARTED. Stopped, it ages out: ~1 h unused
    // locks. Compose UI's LocalLifecycleOwner + an observer, not lifecycle's
    // compose effects: those crash on this BOM (N12).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.setInUse(true)
                Lifecycle.Event.ON_STOP -> viewModel.setInUse(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setInUse(false)
        }
    }
    val context = LocalContext.current
    val activity = context as? FragmentActivity

    // ── Biometric + secure credential storage ─────────
    val biometricManager = remember { BiometricManager.from(context) }
    val canUseBiometric = remember {
        biometricManager.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        ) == BiometricManager.BIOMETRIC_SUCCESS
    }

    val hasStoredPassword = remember {
        val has = SecureGalleryCredential.read(context) != null
        Log.d("SecureGalleryBio", "canUseBiometric=$canUseBiometric hasStoredPassword=$has")
        has
    }

    // N5: the app's Biometric Lock toggle decides; hardware + a stored password
    // only make it possible. Not offered until the toggle has been read.
    val biometricOffered = secureBiometricOffered(
        appToggleOn = viewModel.biometricToggleOn == true,
        hardwareReady = canUseBiometric,
        hasStoredPassword = hasStoredPassword,
    )

    // Launch biometric prompt
    val promptBiometric: () -> Unit = {
        if (activity != null && biometricOffered) {
            val storedPw = SecureGalleryCredential.read(context)
            if (storedPw != null) {
                Log.d("SecureGalleryBio", "Launching biometric prompt (stored password available)")
                val executor = ContextCompat.getMainExecutor(context)
                val callback = object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        Log.i("SecureGalleryBio", "Biometric auth succeeded, unlocking")
                        viewModel.unlock(storedPw)
                    }
                }
                val prompt = BiometricPrompt(activity, executor, callback)
                val info = BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Unlock Secure Albums")
                    .setSubtitle("Use biometrics to access your secure albums")
                    .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                    .setNegativeButtonText("Use Password")
                    .build()
                prompt.authenticate(info)
            } else {
                Log.w("SecureGalleryBio", "Biometric requested but no stored password")
            }
        } else {
            Log.w("SecureGalleryBio", "Biometric requested but not offered (activity=$activity offered=$biometricOffered toggle=${viewModel.biometricToggleOn} canUseBiometric=$canUseBiometric)")
        }
    }

    // Q11: locked by a screen-off and leaving — draw nothing, never the gate
    // (its auto fingerprint prompt would pop up over the gallery).
    if (viewModel.lockedForScreenOff) return

    // ── Password Gate ─────────────────────────────────
    if (!viewModel.isAuthenticated) {
        Log.d("SecureGalleryBio", "Showing PasswordGate: biometricOffered=$biometricOffered")
        PasswordGate(
            onBack = onBack,
            onUnlock = { password ->
                viewModel.unlock(password)
            },
            isLoading = viewModel.authLoading,
            error = viewModel.authError,
            canUseBiometric = biometricOffered,
            onBiometricRequest = promptBiometric
        )
        return
    }

    // ── Gallery Detail (the Secure Gallery or a custom album) ──
    val sel = viewModel.selectedGallery
    if (sel != null) {
        GalleryDetailView(
            title = sel.name,
            items = viewModel.items,
            itemsLoading = viewModel.itemsLoading,
            error = viewModel.error,
            onBack = { viewModel.deselectGallery() },
            onAddPhotos = { viewModel.addPhotosToGallery(it) },
            viewModel = viewModel
        )
        return
    }

    // ── Smart Album Detail (a media-type filter over the Secure Gallery) ──
    val smartId = viewModel.selectedSmartAlbumId
    if (smartId != null) {
        GalleryDetailView(
            title = com.simplephotos.data.SecureSmartAlbums.labelOf(smartId) ?: "Secure",
            items = viewModel.items,
            itemsLoading = viewModel.allItemsLoading,
            error = viewModel.error,
            onBack = { viewModel.deselectGallery() },
            onAddPhotos = { /* a filter: nothing is imported into it */ },
            viewModel = viewModel,
        )
        return
    }

    // ── Gallery List ──────────────────────────────────
    GalleryListView(
        galleries = viewModel.galleries,
        galleriesLoading = viewModel.galleriesLoading,
        error = viewModel.error,
        onBack = onBack,
        onGalleryClick = { viewModel.selectGallery(it) },
        onSmartAlbumClick = { viewModel.selectSmartAlbum(it.id) },
        onCreateGallery = { viewModel.createGallery(it) },
        viewModel = viewModel
    )
}

