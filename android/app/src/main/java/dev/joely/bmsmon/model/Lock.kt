package dev.joely.bmsmon.model

/** How long the lock/unlock icon must be held (ms) before the action commits. */
const val LOCK_HOLD_MS = 1500L

/** Progress (0f..1f) of a press-and-hold given how long it has been held. */
fun lockHoldFraction(elapsedMs: Long): Float =
    (elapsedMs.toFloat() / LOCK_HOLD_MS).coerceIn(0f, 1f)

/** True once the hold has lasted long enough to commit the lock/unlock. */
fun lockHoldComplete(elapsedMs: Long): Boolean = elapsedMs >= LOCK_HOLD_MS

/** What a completed hold on the lock icon does (spec: docs/superpowers/specs/2026-12-03-lock-unlock-auth-design.md). */
enum class LockToggle { LOCK, UNLOCK, AUTHENTICATE }

/**
 * Locking never asks. Unlocking asks for the phone's unlock only when the setting is on AND the
 * phone has a screen lock to check against; with none (removed after the setting was turned on)
 * the hold unlocks as before, so the setting can never leave the owner without a way out.
 */
fun lockToggleStep(locked: Boolean, requireAuth: Boolean, authAvailable: Boolean): LockToggle = when {
    !locked -> LockToggle.LOCK
    requireAuth && authAvailable -> LockToggle.AUTHENTICATE
    else -> LockToggle.UNLOCK
}

/** What an error from the unlock prompt means for locked mode. */
sealed interface AuthOutcome {
    data object Unlock : AuthOutcome

    /** Stay locked; [message] is shown to say why (null: the person cancelled, say nothing). */
    data class StayLocked(val message: String?) : AuthOutcome
}

// android.hardware.biometrics.BiometricPrompt error codes (LockTest pins them to the platform's).
private const val ERROR_CANCELED = 5
private const val ERROR_USER_CANCELED = 10
private const val ERROR_NO_DEVICE_CREDENTIAL = 14

/** A cancel stays locked quietly; no screen lock unlocks (as [lockToggleStep]); anything else stays locked and says why. */
fun authErrorOutcome(code: Int, message: String?): AuthOutcome = when (code) {
    ERROR_CANCELED, ERROR_USER_CANCELED -> AuthOutcome.StayLocked(null)
    ERROR_NO_DEVICE_CREDENTIAL -> AuthOutcome.Unlock
    else -> AuthOutcome.StayLocked(message?.takeIf { it.isNotBlank() } ?: "error $code")
}

/** The settings row: turning it on needs a screen lock to check against; turning it off never needs anything. */
fun requireAuthToggleEnabled(on: Boolean, authAvailable: Boolean): Boolean = on || authAvailable
