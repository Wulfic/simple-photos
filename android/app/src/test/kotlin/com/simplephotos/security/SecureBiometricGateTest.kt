package com.simplephotos.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecureBiometricGateTest {

    @Test
    fun `the N5 case - toggle off, phone able, password stored - is NOT offered`() {
        // Logout reset the toggle; the stored password survived. The gate used
        // to look only at the last two and prompted anyway.
        assertFalse(
            secureBiometricOffered(appToggleOn = false, hardwareReady = true, hasStoredPassword = true)
        )
    }

    @Test
    fun `offered only when the user turned it on and the phone can do it`() {
        assertTrue(
            secureBiometricOffered(appToggleOn = true, hardwareReady = true, hasStoredPassword = true)
        )
    }

    @Test
    fun `every missing precondition withholds the prompt`() {
        for (toggle in listOf(false, true)) for (hw in listOf(false, true)) for (pw in listOf(false, true)) {
            if (toggle && hw && pw) continue
            assertFalse(
                "toggle=$toggle hw=$hw pw=$pw",
                secureBiometricOffered(appToggleOn = toggle, hardwareReady = hw, hasStoredPassword = pw)
            )
        }
    }
}
