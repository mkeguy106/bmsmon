# Lock-mode unlock via the phone's credential: implementation plan

**Goal:** leaving locked mode asks for Android's unlock when the setting is on.
**Spec:** docs/superpowers/specs/2026-12-03-lock-unlock-auth-design.md
**Execution:** native, in this session (owner's standing choice).

## Global constraints
- Default off. Never affects monitoring. Never unlock on cancel / failure; unlock only on success
  or when the phone has no screen lock.
- Platform `android.hardware.biometrics.BiometricPrompt`, API 30+, no new dependency.

## Review focus
1. Setting on, then the screen lock removed: the hold must still unlock (no dead end).
2. Prompt error (lockout, HW unavailable): stays locked, toast says why; `op lock-off` recovers.
3. Cancel / back / tap outside: stays `LOCKED`, pin unchanged.
4. `op lock-off` while the app is not running: persisted, so the next start is unlocked.
5. Locking (unlocked → locked) never prompts.

## Task 1: pure decision (model/Lock.kt)
- `enum class LockToggle { LOCK, UNLOCK, AUTHENTICATE }`
- `fun lockToggleStep(locked: Boolean, requireAuth: Boolean, authAvailable: Boolean): LockToggle`
  (not locked → LOCK; locked && requireAuth && authAvailable → AUTHENTICATE; else UNLOCK)
- `sealed interface AuthOutcome { Unlock; StayLocked(message: String?) }` and
  `fun authErrorOutcome(code: Int, message: String?): AuthOutcome`
  (user/system cancel, negative button → StayLocked(null); no device credential → Unlock;
  anything else → StayLocked(message ?: "error $code"))
- Tests: `model/LockTest.kt` (extend or create).

## Task 2: recovery op (agent/)
- `parseAgentOp("lock-off", _)` → `AgentOp.LockOff`; receiver persists `locked=false` (goAsync)
  and emits on `LockRequests.off` (process SharedFlow) that the ViewModel collects → `setLocked(false)`.
- Test: `AgentSessionTest.lockOffParses`.

## Task 3: setting + prompt + UI
- `SettingsStore`: `lock_require_auth` (default false), `Persisted.lockRequireAuth`, setter.
- `UiState.lockRequireAuth`, `vm.setLockRequireAuth`, `LockActions.onSetLockRequireAuth`.
- `ui/UnlockAuth.kt`: `unlockAuthAvailable(context)`, `requestUnlockAuth(activity, onUnlock, onStay)`.
- `App.kt` onToggleLock routes through `lockToggleStep`.
- Settings › Lock screen: "Unlocking" section, toggle row; disabled text when unavailable.
- Verify: unit suite green, `assembleDebug`.

## Task 4: on device + docs
- Install with the lock-task procedure; enable the setting; hold-to-unlock shows the prompt; BACK
  leaves `LOCKED`; `op lock-off` unlocks. Success path is the owner's to try (needs their finger/PIN).
- CLAUDE.md (Android: lock section + agent ops list; "The other half" receiver ops), pixel-agent
  CLAUDE.md receiver op list, Obsidian note.
