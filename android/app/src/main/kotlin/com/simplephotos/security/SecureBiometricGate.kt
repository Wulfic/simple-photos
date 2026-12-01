package com.simplephotos.security

/**
 * Whether the secure-album password gate may offer — and auto-launch — a
 * biometric prompt (N5, TODO.md §4).
 *
 * The gate used to ask only "can this phone do biometrics, and is a password
 * stored?". It never read the app's own Biometric Lock toggle, so the toggle
 * did nothing for secure albums. Worse, logout clears the toggle (the whole
 * preference store) but not the stored password, so after the N1-era
 * re-logins the owner saw Settings say "off" while the secure folder kept
 * prompting.
 *
 * The app toggle is the user's answer; the other two are only "able to".
 * Pure (no Android types, no `Log`) so it runs in a JVM test.
 */
fun secureBiometricOffered(
    appToggleOn: Boolean,
    hardwareReady: Boolean,
    hasStoredPassword: Boolean,
): Boolean = appToggleOn && hardwareReady && hasStoredPassword
