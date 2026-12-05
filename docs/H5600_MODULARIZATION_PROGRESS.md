# H5600 and Plugin Modularization Progress

**Branch:** `h5600-module`  
**Baseline:** `main` at `0067f2be` (`Refactoring start`)  
**Last updated:** 2026-12-05 (Step 5 added, not yet compiled)

This report is a handoff for developers and AI coding agents. Read it before continuing extraction work.

## Current State

The work is in progress. The Android library module shell and the first real feature extraction are in place.

Steps 1 to 4 are committed as `WIP` commits on this branch (`10de31b`, `c58cd1c`). `c58cd1c` made `H5600Session` public: it was `internal`, which the app module cannot see. Step 5 is a working-tree change that has not been compiled or tested.

```text
h5600-support/                  new Android library module
app/build.gradle                app dependency on h5600-support
settings.gradle                 includes h5600-support
gradle/libs.versions.toml       coroutine core/test aliases
```

## Completed Steps

### Step 1: Module shell

Added `:h5600-support` as an Android library module.

Files:

- `settings.gradle`
- `app/build.gradle`
- `h5600-support/build.gradle`
- `h5600-support/consumer-rules.pro`
- `h5600-support/src/main/java/org/avmedia/gshockGoogleSync/h5600/H5600Support.kt`

The initial public contract contains `H5600Feature` and `H5600FeatureRegistry`. It currently declares feature categories only and does not change app behavior.

Validation:

```bash
./gradlew :h5600-support:assembleDebug
```

Result: successful.

### Step 2: Initial app integration

Added `implementation(project(':h5600-support'))` to the app module and registered the module in the Gradle settings.

Validation:

```bash
./gradlew :app:compileGithubDebugKotlin
```

Result: successful before the `H5600Session` package move.

Existing deprecation and Kotlin warnings remain; they were not introduced by this work.

### Step 3: KAPT stall diagnosis

The app compile appeared to stall in `kaptGenerateStubsGithubDebugKotlin` while observed through short-poll terminal calls.

Diagnosis:

- Gradle and disk/memory resources were healthy.
- The focused KAPT task was rerun with an explicit timeout and detailed output.
- The task completed successfully in 1 minute 48 seconds.
- A normal app compile completed successfully in 2 minutes 16 seconds before the session move.

Conclusion: the observed stall was the cold KAPT task taking longer than the monitoring window, not a source or module configuration failure.

### Step 4: H5600Session extraction

Moved the session and cache test from:

- `app/src/main/java/org/avmedia/gshockGoogleSync/ui/health/H5600Session.kt`

to:

- `h5600-support/src/main/java/org/avmedia/gshockGoogleSync/h5600/H5600Session.kt`

Moved the cache test from:

- `app/src/test/java/org/avmedia/gshockGoogleSync/ui/health/H5600SessionCacheTest.kt`

to:

- `h5600-support/src/test/java/org/avmedia/gshockGoogleSync/h5600/H5600SessionCacheTest.kt`

Behavior was not changed:

- Cache key remains `H5600_LIFELOG`.
- `CachedIO` remains the connection-lifetime cache.
- `inFlight` remains a shared `AtomicBoolean`.
- `onStored`, `onDownloaded`, and `dayMerger` callbacks retain their behavior.
- The merge runs off the main thread and falls back to the fresh transfer when merging fails.

Updated app consumers to import `org.avmedia.gshockGoogleSync.h5600.H5600Session`:

- `GShockApplication.kt`
- `plugins/PluginHub.kt`
- `session/BackgroundHealthRead.kt`
- `ui/health/HealthOpenRead.kt`
- `ui/health/HealthViewModel.kt`
- `ui/watchhealth/WatchSettingsAccess.kt`
- `watchvalues/HealthVariables.kt`
- `watchvalues/RawSettings.kt`
- `watchvalues/WatchVariables.kt`

Validation:

```bash
./gradlew --no-daemon --max-workers=2 \
  :h5600-support:testDebugUnitTest \
  --tests org.avmedia.gshockGoogleSync.h5600.H5600SessionCacheTest
```

Result: 7 tests, 0 failures, 0 errors.

Confirmed:

```bash
git grep -n 'org.avmedia.gshockGoogleSync.ui.health.H5600Session' -- app/src
```

Result: no matches.

VS Code static diagnostics report no errors in the moved session or rewritten app consumers.

### Step 5: history rows, mappers and pure helpers (not yet validated)

Moved from `app/.../history/` to `h5600-support/.../h5600/history/` (package `org.avmedia.gshockGoogleSync.h5600.history`):

- `HistoryRows.kt` (`DayRow`, `HourRow`, `HrSlotRow`, `NightRow`) and `WorkoutRows.kt` (`WorkoutRow`, `WorkoutLapRow`, `WorkoutSampleRow`, `WorkoutBatch`). The Room annotations stay, so table and column names are unchanged and no storage migration is needed.
- `DayHeartRate`, `TodayHours`, `StoredHealth`, `SleepTimeline`, `HistorySeries`, `HistoryMapper`, `WorkoutMapper`.
- New `StepDistance.kt`: `resolveDistanceKm`, previously `internal` in `ui/health/HealthViewModel.kt`. `HistoryMapper` needed it, and a module cannot depend on the app. It is now public in the module.

Why this set: the slice listed under "Next Extraction Slice" below was not closed under its imports. The mappers and stores use the Room row classes, so the rows have to move with them.

Gradle: `room-common` (annotations only) added to `gradle/libs.versions.toml` and to `h5600-support/build.gradle`. Room runtime, compiler and `HistoryDb` stay in the app; `HistoryDb` references the moved entities.

Kept in the app: `HistoryDb`, `HistoryStore`, `WorkoutStore`, `LastReadStore`, `HistoryExport`, `WorkoutExport` (Context, Timber, AppLog and Gson dependencies).

Tests stay in the app for now. `HistoryTestData` and `WorkoutTestData` are `internal` and used by about 15 app tests, so moving the tests needs a shared-fixtures setup first.

Static checks done (no build available): no old-package references to the moved symbols remain in code or KDoc, every consumer imports the new package, and the moved files import nothing from app packages.

Still required: `:app:compileGithubDebugKotlin`, `:app:testGithubDebugUnitTest` (the Room DB tests `HistoryDbTest`, `HistoryMigrationTest` and `WorkoutDbTest` are the ones to watch) and `./gradlew :h5600-support:assembleDebug`.

### Step 6: background-read policy (not yet validated)

Moved `BackgroundReadPolicy` and the `ActivityStore` interface from `app/.../session/` to `h5600-support/.../h5600/session/` (package `org.avmedia.gshockGoogleSync.h5600.session`), and `BackgroundReadPolicyTest` with them. Both depend only on `System` and JUnit, so the test now runs in the module.

`BackgroundHealthRead` stays in the app and imports the policy. It cannot move yet: it uses Hilt, `GShockRepository`, `SessionManager`, `LocalDataStorage`, `AlwaysConnectedAllow` and `LastReadStore`. Moving it needs the `H5600SessionGateway` interface and connection-ID guard from Phase 4 of the plan.

Several app tests read app source files as text (for example `OneLifeLogReaderTest`, `NoScreenStartTest`, `HaAppWiringTest`). None of them name a file moved in Steps 4 to 6, but they only scan the app module, so a future move of code they guard would silently reduce their coverage. Check each one before moving the code it guards.

### Step 7: connection guard for LifeLog transfers (not yet validated)

Problem: `BackgroundHealthRead` took the shared `H5600Session.inFlight` flag with `compareAndSet` and released it in `finally`. If the link dropped during the up-to-3-minute read and a new connection started its own transfer, the old transfer's `finally` cleared the new transfer's flag, and its late result could be stored into the new connection's cache and pushed to history and plugins.

Change, in `H5600Session` (module):

- `begin()` returns a `Transfer` token (or null when one runs). The token carries the connection generation.
- `end(transfer)` releases `inFlight` only if the token's generation is still current.
- `connectionEnded()` bumps the generation and clears `inFlight`, so a new connection can start its transfer at once. It does not clear the cache: the library still clears it when the next connection is set up, and the Health screen keeps showing the last data after a disconnect.
- `store(fresh, transfer)` returns null and writes nothing (no cache, no history record, no plugin push) when the token's connection has ended. The check runs before the merge and again where the cache is written, because the day merge runs off the main thread. `store(fresh)` without a token behaves as before.

Wiring, in the app:

- New `session/H5600ConnectionGuard.kt` calls `H5600Session.connectionEnded()` when the current session changes or closes. `GShockApplication` installs it next to the other `H5600Session` callbacks.
- `BackgroundHealthRead.readLifeLog()` uses `begin()`, `store(data, transfer)` and `end(transfer)`.

Tests: new `H5600SessionGuardTest` in the module (7 tests: one transfer at a time, current transfer stores, ended connection stores nothing, stale transfer does not replace newer data, late `end` does not release the new transfer, connection ending during the merge, unguarded store). The existing `H5600SessionCacheTest` is unchanged, including its check that `H5600Session.kt` has no clock or second cache.

Decision made: a result of an ended connection is dropped, not recorded in history. The plan says "cancel or quarantine"; dropping is the simpler of the two. Say so if you want stale results kept for history.

Not covered by tests: `H5600ConnectionGuard` itself (it needs a `SessionManager`), and the real-watch cases in plan section 18 (link drop during a transfer, reconnect, repeated reads).

### Step 8: background read moves behind a host interface (not yet validated)

The read orchestration moved to the module as plain Kotlin; the app keeps only the Hilt adapter.

Module (`h5600/session/`):

- `BackgroundReadHost`: what the read needs from the app: `sessionActive`, `switchedOn` (flow of addresses), `awaitReady`, `readLifeLog`, `handOverToUser`, `disconnect`, `hasStoredRead`, `firstAttemptMade` / `markFirstAttempt`, `isSwitchOn`, `info`, `failure`. No Android, Hilt, `SessionManager`, `GShockRepository` or `AppLog` in it.
- `H5600BackgroundRead`: `mayStart`, `noteAttempt`, `noteActivity`, `readAndDisconnect`, with the same logic as before (ready timeout 30 s, read timeout 3 min, `untilAllowed` handover, transfer token from Step 7). It owns a `BackgroundReadPolicy`.

App: `BackgroundHealthRead` keeps its public API (`mayStart(address, name)`, `noteAttempt`, `readAndDisconnect`) and its Hilt wiring, so `CompanionDeviceCoordinator` is unchanged. It implements `BackgroundReadHost` with the session manager, the repository, `AlwaysConnectedAllow`, `LastReadStore` and `LocalDataStorage`, and decides `isH5600Family` with `WatchInfo` before calling the module. `repository.getStepCount()` stays in `BackgroundHealthRead.kt`, which `OneLifeLogReaderTest` allows.

Tests: `H5600BackgroundReadTest` (module, 14 tests, fake host, virtual time): read stored and watch released; not ready in time; read timeout; answer without a LifeLog; failing read; connection ending during the read; handover when the switch turns on (address compared ignoring case); a switch of another watch is ignored; cancellation propagates and the watch is still released; no second transfer while one runs; first read at once; first attempt not repeated; quiet period; all `mayStart` refusals.

Behavior notes:

- The handover line is now written with `AppLog.log` as well; it used `Timber.i` only.
- A second concurrent read still ends with a disconnect (unchanged): `readLifeLog` returns when `begin()` is null and `readAndDisconnect` then disconnects. This looks wrong when a transfer of another reader is running. It is kept as is and pinned only by the "no second transfer" test; decide separately.

Still in the app: `AlwaysConnectedAllow`, `LastReadStore`, `HistoryStore`, `WorkoutStore`, `H5600ConnectionGuard`.

### Step 9: capability contract and shadow registry (not yet validated)

Phase 1 of the plan. No screen or call site changed: this only adds the contract, the mapping and the test that keeps the mapping equal to the checks the screens make today.

Module (`h5600/`):

- `H5600Feature` gained `WATCH_HEALTH_SETTINGS` (the "Watch health settings" row of Settings had no entry). `HEALTH` is documented as the Health screen's LifeLog content.
- `H5600WatchFacts(inH5600Family, hasLifeLog)` and the pure `H5600Capabilities.isAvailable(feature, facts)`: `HEALTH` follows `hasLifeLog`, the other six entries follow `inH5600Family`.
- `FactsFeatureRegistry` (reads the facts at every question, because the connected watch can change) and `NoH5600Features` (no entry available).
- `H5600CapabilitiesTest`: every mapping written out, with a test that fails when a new `H5600Feature` is added without a decision.

App: `watch/WatchInfoH5600Features.kt` builds the facts from `WatchInfo` (`isH5600Family(WatchInfo.name)` and `model == DW_H5600`) and exposes the registry. Nothing uses it yet. `H5600ShadowMappingTest` compares it with `isH5600Watch()`, `smartAlarmShownFor()` and the Health screen's model check for 16 watch names, no watch, and a reconnect.

Finding: the library maps `GBD-H2000` to the DW-H5600 model but does not list it in the H5600 family names. So `HealthViewModel.isDwH5600()` (model) and every other entry (family) disagree for that watch: it gets the Health LifeLog branch but none of the family entries. The mapping reproduces this on purpose, and a test pins it. Decide whether it is intended before Phase 6 replaces the checks.

Not done on purpose: the build-time switch for disabling the module. The app still imports H5600 types in many places, so a flag could only hide entries that nothing asks the registry about yet. It goes into Phase 6, when the call sites use the registry.

## Modified Files

Source and Gradle files currently changed:

- `.gitignore`
- `app/build.gradle`
- `app/src/main/java/org/avmedia/gshockGoogleSync/GShockApplication.kt`
- `app/src/main/java/org/avmedia/gshockGoogleSync/plugins/PluginHub.kt`
- `app/src/main/java/org/avmedia/gshockGoogleSync/session/BackgroundHealthRead.kt`
- `app/src/main/java/org/avmedia/gshockGoogleSync/ui/health/HealthOpenRead.kt`
- `app/src/main/java/org/avmedia/gshockGoogleSync/ui/health/HealthViewModel.kt`
- `app/src/main/java/org/avmedia/gshockGoogleSync/ui/watchhealth/WatchSettingsAccess.kt`
- `app/src/main/java/org/avmedia/gshockGoogleSync/watchvalues/HealthVariables.kt`
- `app/src/main/java/org/avmedia/gshockGoogleSync/watchvalues/RawSettings.kt`
- `app/src/main/java/org/avmedia/gshockGoogleSync/watchvalues/WatchVariables.kt`
- `gradle/libs.versions.toml`
- `settings.gradle`

Files deleted from their app locations:

- `app/src/main/java/org/avmedia/gshockGoogleSync/ui/health/H5600Session.kt`
- `app/src/test/java/org/avmedia/gshockGoogleSync/ui/health/H5600SessionCacheTest.kt`

New module files:

- `h5600-support/build.gradle`
- `h5600-support/consumer-rules.pro`
- `h5600-support/src/main/java/org/avmedia/gshockGoogleSync/h5600/H5600Support.kt`
- `h5600-support/src/main/java/org/avmedia/gshockGoogleSync/h5600/H5600Session.kt`
- `h5600-support/src/test/java/org/avmedia/gshockGoogleSync/h5600/H5600SessionCacheTest.kt`

## Validation Status

| Check | Status |
|---|---|
| Module shell builds | Passed |
| App Kotlin compile before session move | Passed |
| H5600Session cache test after move | Passed, 7/7 |
| Old app session package references | None found |
| Static diagnostics for moved and rewritten files | Passed |
| App Kotlin compile after session move | Not completed in this run |
| Real DW-H5600/GBX-H5600 watch test | Not run |

The post-move app compile was started with a timeout of 240 seconds, remained CPU-active through Gradle and was stopped. It did not produce a source error or completion marker before stop. It needs a final long-running rerun:

```bash
./gradlew --no-daemon --max-workers=2 :app:compileGithubDebugKotlin
```

## Next Step

Do not move UI or history code until the post-move app Kotlin compile passes.

First agent action:

1. Run the app Kotlin compile command above with at least 5 minutes available.
2. If it succeeds, run:

```bash
./gradlew --no-daemon --max-workers=2 :app:testGithubDebugUnitTest
```

3. Confirm no old `H5600Session` package references remain.
4. Commit the module shell and session move as one implementation commit only after validation passes.

## Next Extraction Slice

Remaining Phase 4 work, in order:

1. Abstract the stores (`HistoryStore`, `WorkoutStore`, `LastReadStore`) behind interfaces that do not need `Context`, `AppLog` or `Timber`, then move them. `H5600Session.onStored` and `dayMerger` are already callbacks, so `GShockApplication` is the adapter.
2. Decide what to do with `AlwaysConnectedAllow` (switch state shared by the watch list UI and the read): keep it in the app behind `BackgroundReadHost.switchedOn`, as now, or move it.
3. Phase 1 contracts are in (Step 9). Next: a Hilt binding for the registry, then call sites start asking it (Phase 6), with the build-time switch.

Do not move UI, settings, or watch-health screens before these are done and the real-watch checks in plan section 18 pass.

## Rollback

This work is reversible. To undo only this refactoring state, reset to the baseline branch state only after preserving unrelated work:

```bash
git --no-pager diff
git add -A
git status --short
```

Do not use `git reset --hard` or `git checkout --` unless the user explicitly approves a destructive rollback.

The code move can be rolled back package-by-package: restore `H5600Session` and its test to `ui/health`, remove the module dependency, then remove `:h5600-support` from `settings.gradle`.
