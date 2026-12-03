# Leaving lock mode asks for the phone's unlock

Date: 2026-12-03. Status: approved by the owner 2026-12-03 (short design); built and verified on device 2026-12-03.

## Why

Locked mode is left by holding the lock icon for 1.5 s, which anyone at the chair can do. The owner
wants leaving it to need the phone's own unlock (fingerprint or phone PIN), switchable in bmsmon's
settings.

## Approaches

- **Android's own unlock prompt (chosen by the owner).** Platform `BiometricPrompt` with
  `BIOMETRIC_STRONG | DEVICE_CREDENTIAL` (API 30+): fingerprint or the phone PIN, drawn by SystemUI
  over bmsmon. No second PIN to remember, nothing stored by bmsmon, no new library.
- A bmsmon PIN stored hashed in settings. Rejected by the owner for the cheaper option.
- `KeyguardManager.createConfirmDeviceCredentialIntent`: opens an activity in the Settings app,
  which lock-task mode would very likely block. Not used.

## Design

- Settings › Lock screen: "Require phone unlock to leave lock mode", default **off**. It can be
  turned on only when the phone has a screen lock (`KeyguardManager.isDeviceSecure`) and runs
  Android 11+; otherwise the row says why and stays off. Turning it off needs no check (Settings is
  only reachable unlocked).
- With it on, completing the 1.5 s hold while locked shows Android's prompt. Success turns locked
  mode off. Cancel or a wrong attempt leaves it locked (monitoring is never affected).
- Locking is unchanged (hold, no prompt). Alert acknowledgements, agent sessions (`op start`) and
  RE-PIN NOW are unchanged.
- **No screen lock at unlock time** (removed after the setting was turned on): the hold unlocks as
  before; there is nothing to check against.
- **Prompt cannot run for another reason** (hardware error, lockout that offers no credential):
  stays locked and says why on screen (a toast). The way out is adb (below).

## Builder's calls (owner may correct)

- **Recovery op.** An agent session lifts the pin but leaves locked mode on, so a broken prompt
  would leave no way to the settings. A new DUMP-guarded `op lock-off` on the agent receiver turns
  locked mode off (persisted, and applied to the running app). Same trust boundary as `op start`.
- The prompt reads "Unlock bmsmon" / "Leave lock mode".

## First step: prove the premise

Before the rest is trusted, check on the chair Pixel (Android 17, device owner, lock-task `LOCKED`)
that the prompt appears over the pinned app and that cancelling it leaves bmsmon `LOCKED`. If it
does not appear, stop and return to the owner.
