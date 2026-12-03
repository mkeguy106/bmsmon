package dev.joely.bmsmon.model

import android.hardware.biometrics.BiometricPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File
import org.junit.Test

class LockTest {

    @Test fun lockingNeverAsks() {
        assertEquals(LockToggle.LOCK, lockToggleStep(locked = false, requireAuth = true, authAvailable = true))
        assertEquals(LockToggle.LOCK, lockToggleStep(locked = false, requireAuth = false, authAvailable = false))
    }

    @Test fun unlockAsksOnlyWhenRequiredAndPossible() {
        assertEquals(LockToggle.AUTHENTICATE, lockToggleStep(locked = true, requireAuth = true, authAvailable = true))
        assertEquals(LockToggle.UNLOCK, lockToggleStep(locked = true, requireAuth = false, authAvailable = true))
    }

    /** Screen lock removed after the setting was turned on: nothing to check against, so no dead end. */
    @Test fun noScreenLockUnlocksDirectly() =
        assertEquals(LockToggle.UNLOCK, lockToggleStep(locked = true, requireAuth = true, authAvailable = false))

    @Test fun cancelStaysLockedQuietly() {
        for (code in listOf(
            BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
            BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
        )) assertEquals(AuthOutcome.StayLocked(null), authErrorOutcome(code, "x"))
    }

    @Test fun noCredentialUnlocks() =
        assertEquals(AuthOutcome.Unlock, authErrorOutcome(BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL, "x"))

    @Test fun otherErrorsStayLockedAndSayWhy() {
        assertEquals(
            AuthOutcome.StayLocked("Too many attempts"),
            authErrorOutcome(BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT, "Too many attempts"),
        )
        assertEquals(AuthOutcome.StayLocked("error 1"), authErrorOutcome(BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE, null))
    }

    /** Without it the prompt never shows (SecurityException; seen on the device 2026-12-03). */
    @Test fun manifestDeclaresUseBiometric() {
        val manifest = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml")
            .map(::File).first { it.isFile }.readText()
        assertTrue(manifest.contains("android.permission.USE_BIOMETRIC"))
    }

    /** Turning it on needs a screen lock; turning it off never needs anything (spec), so it can't come back on by itself. */
    @Test fun requireAuthRowCanAlwaysBeTurnedOff() {
        assertEquals(true, requireAuthToggleEnabled(on = true, authAvailable = false))
        assertEquals(true, requireAuthToggleEnabled(on = true, authAvailable = true))
        assertEquals(true, requireAuthToggleEnabled(on = false, authAvailable = true))
        assertEquals(false, requireAuthToggleEnabled(on = false, authAvailable = false))
    }
}
