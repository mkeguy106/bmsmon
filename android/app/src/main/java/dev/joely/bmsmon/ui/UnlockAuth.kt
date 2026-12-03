package dev.joely.bmsmon.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.util.Log
import dev.joely.bmsmon.model.AuthOutcome
import dev.joely.bmsmon.model.authErrorOutcome

/**
 * Leaving locked mode with the phone's own unlock (spec:
 * docs/superpowers/specs/2026-12-03-lock-unlock-auth-design.md). Android's prompt, drawn by
 * SystemUI over the pinned app: fingerprint or the phone PIN. bmsmon stores nothing.
 */

/** Android 11+ (fingerprint-or-PIN in one prompt) and a screen lock to check against. */
fun unlockAuthAvailable(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        runCatching { context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true }.getOrDefault(false)

/**
 * Shows the prompt. [onUnlock] on success (or when the phone turns out to have no screen lock);
 * [onStay] with a reason to show when it cannot run, null when the person cancelled.
 */
fun requestUnlockAuth(activity: Activity, onUnlock: () -> Unit, onStay: (String?) -> Unit) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return onUnlock()
    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onUnlock()

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
            Log.i(TAG, "unlock prompt error $errorCode: $errString")
            when (val o = authErrorOutcome(errorCode, errString?.toString())) {
                AuthOutcome.Unlock -> onUnlock()
                is AuthOutcome.StayLocked -> onStay(o.message)
            }
        }
    }
    try {
        BiometricPrompt.Builder(activity)
            .setTitle("Unlock bmsmon")
            .setSubtitle("Leave lock mode")
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()
            .authenticate(CancellationSignal(), activity.mainExecutor, callback)
    } catch (t: Throwable) {
        Log.w(TAG, "unlock prompt failed to start", t)
        onStay(t.message ?: "the unlock prompt could not start")
    }
}

private const val TAG = "UnlockAuth"
