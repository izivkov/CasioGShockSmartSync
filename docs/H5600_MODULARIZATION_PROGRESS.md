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

### Step 10: the history database moves into the module (not yet validated)

Decision (yours): Room lives in the module.

Moved to `h5600-support/.../h5600/history/`: `HistoryDb` (the `@Database`, the migrations 1 to 2 and 2 to 3, the per-watch file naming), `HistoryDao`, `HistoryExport`, `WorkoutExport`. Room is processed in the module now: `kotlin-kapt` plugin, `api(room-runtime)`, `room-ktx`, `kapt(room-compiler)` and `gson` in `h5600-support/build.gradle`. The app no longer runs the Room compiler (`kapt(libs.room.compiler)` removed from `app/build.gradle`; nothing else in the app has Room annotations). `exportSchema` is still false, so there is no schema directory to move. The unused `room-common` catalog entry from Step 5 is removed.

Seam: the database needs two things only the app knows, which watch is current and where each watch's file name is kept. The module defines `HistoryFiles` (get, put, isLegacyOwner) and `HistoryWatches` (`currentKey`, `files`). `HistoryDb.get(context)` and `forWatch(context, watch)` keep their signatures. `HistoryDb.watches` is set once by `GShockApplication.onCreate` to `AppHistoryWatches` (new, `watch/AppHistoryWatches.kt`, which also adapts `WatchStore` with `asHistoryFiles()`). If it is not set, the first database call fails with a clear `IllegalStateException`; the stores run only after `Application.onCreate`, so this cannot happen in the app. `HistoryDb.fileFor` now takes `HistoryFiles`.

Tests: `HistoryDbFilesTest` (module, 6 tests) covers the file naming without Android. In the app, `WatchStoreTest` wraps its store with `asHistoryFiles()`, and `WorkoutStoreTest` installs `AppHistoryWatches` itself (the only test that opens the database through the stores). The Room and Robolectric tests (`HistoryDbTest`, `WorkoutDbTest`, `HistoryMigrationTest`, `DayHeartRateTest`) stay in the app and run against the module's classes, because they share `HistoryTestData` and `WorkoutTestData`.

Still in the app: `HistoryStore`, `WorkoutStore`, `LastReadStore` (`AppLog`, `Timber`, `AppStores`, `WatchKeys`).

Watch for: Room's annotation processing now runs in a library module with `correctErrorTypes`; `HistoryDb_Impl` is generated in the module. Existing installs keep their database files: names, versions and migrations are unchanged.

### Step 11: the stores move into the module (not yet validated)

Phase 3 (data and history) is now in the module apart from its tests. The app has no `history` package in `src/main` any more.

Moved to `h5600/history/`: `HistoryStore`, `WorkoutStore`, `LastReadStore`.

Seams (all installed by `GShockApplication.onCreate`):

- Logging: new `H5600Log` (`warn` for the developer log, `failure(area, message, error)` for the person's app log) with `H5600LogArea` (`HEALTH`, `WORKOUTS`) and the holder `H5600Logging.log`, which is silent until the app installs `AppH5600Log` (`log/AppH5600Log.kt`: Timber and `AppLog`). The stores make the same two calls as before at the same places. The module has no Timber.
- Watches: `HistoryWatches` gained `connectedKey()` (the old `CurrentWatch.key()`) and `keyOf(address)` (`WatchKeys.of`); `HistoryFiles.put` gained an optional `atMs` (the one-time migration of the old SharedPreferences values stores them with time 0, as before). `HistoryDb.installedWatches()` (module-internal) is what `LastReadStore` asks; `AppHistoryWatches` implements it all on the app's `WatchStore`.

Tests: new `LastReadStoreTest` (app, Robolectric, 8 tests; it had none): round trip, a watch never read, values per watch, no connected watch (the last one is shown, nothing saved), a read without a goal keeps the earlier goal, the one-time move of the values of older versions to the legacy owner (with time 0), another watch never takes them, no installed watches (nothing stored, nothing throws). `WorkoutStoreTest` is unchanged apart from its import.

Tests that stay in the app for now: `HistoryDbTest`, `WorkoutDbTest`, `HistoryMigrationTest`, `DayHeartRateTest`, `WorkoutStoreTest`, `LastReadStoreTest`, and the mapper, series and export tests. They share `HistoryTestData` and `WorkoutTestData` (`internal` to the app's tests) and the Room ones need Robolectric. Moving them needs a Robolectric setup and shared fixtures in the module; that is optional clean-up, not a blocker.

Behavior notes:

- `H5600Logging.log` is silent by default, so a test or tool that does not install it logs nothing instead of failing.
- `WorkoutStore.onDownloaded` (the Home Assistant push) is still wired by `PluginHub`.

## Decisions

- Room (`HistoryDb`, `HistoryDao`, the stores) lives in `:h5600-support` (Step 10, Step 11).
- `AlwaysConnectedAllow` and the `CompanionDeviceCoordinator` policy stay in the app. The module sees them only through `BackgroundReadHost` (`switchedOn`, `isSwitchOn`, `sessionActive`) and `H5600BackgroundRead.mayStart`.
- `H5600SessionGateway` from the plan is replaced by `BackgroundReadHost`; there is no other consumer of a session gateway yet.
- A stale result of an ended connection is dropped, not recorded in history (Step 7).
- The model the library resolves decides what an H5600 is, so `GBD-H2000` gets the family entries (Step 13).
- Open: a public name-to-model lookup in `WatchInfo` for the background read (Step 13).
- Shared UI widgets for module screens: a `:ui-common` module, package names unchanged (Step 12).

### Step 12: `:ui-common` module (not yet validated)

Decision (yours): option A, a small shared-widgets module, so that H5600 screens in `:h5600-support` can use the app's widgets. The app depends on the module; the module depends on nothing of the app.

Moved to `ui-common/src/main/java/` with their packages unchanged (so none of the 68 importing files changed):

- Widgets (`org.avmedia.gshockGoogleSync.ui.common`): `AppButton`, `AppCard`, `AppSubScreen`, `AppTimePicker`, `ButtonRow` (`ButtonData`, `ButtonsRow`), `ScreenTitle`.
- Widgets in the default package: `AppText`, `AppTextLarge`, `AppTextExtraLarge`, `AppSwitch`.
- The theme (`org.avmedia.gshockGoogleSync.theme`: `Color`, `Shape`, `Theme`, `Type`), because `AppSubScreen` wraps its content in `GShockSmartSyncTheme`. It had no resources and no app imports.

This is exactly the closure of what the H5600 screens use, found by following references from the widgets they import. Not moved (app-specific, resources or `SessionManager`): `AppConnectionSpinner`, `AppIconFromResource`, `AppIntegerSelectionDialog`, `AppPhoneInputDialog`, `AppSnackbar`, `AppSwitchWithText`, `AppTextLink`, `AppTextVeryLarge`, `HorizontalSeparator`, `InfoButton`, `ItemList`, `ItemView`, `WatchFeature`, `WatchFeatureManager`.

Resources: `AppSubScreen` and `AppTimePicker` use three strings (`ok`, `cancel`, `navigate_up`). They are copied into `ui-common/src/main/res` with every translation the app has (10 locales; `navigate_up` has no translations in the app either). The app keeps its own copies, which it uses itself; the two are identical and the app's wins when merged. The two files import the module's own `R` (`org.avmedia.gshockGoogleSync.uicommon.R`). The `PreviewButtonRow` preview used two alarm strings; it now uses plain text.

Gradle: `settings.gradle` includes `:ui-common`; `app/build.gradle` depends on it; new `androidx-activity-compose` catalog entry (version 1.10.1, `BackHandler` in `AppSubScreen`; the app got it transitively before). If the app already resolves a newer activity-compose, Gradle keeps the newer one.

`:h5600-support` does not depend on `:ui-common` yet; the first screen that moves adds it.

Tests: none added or changed. The app's Robolectric and screenshot tests (`SubScreenBackTest`, `SmartAlarmScreenshotTest`, `ActionsScreenshotTest`) run against the module's classes and are the check.

Watch for: the module is a new Compose library; `Theme.kt` uses `WindowCompat` and dynamic colors, which come from `core-ktx` and Material 3 in the module's dependencies.

### Step 13: the library's model decides what an H5600 is (not yet validated)

Decision (yours): the type of watch is determined by the model `WatchInfo` resolves it to, not by a list of names in the app.

- `H5600WatchFacts` is one fact now, `isH5600` (the connected watch's model is `DW_H5600`). Every `H5600Feature` follows it, with an exhaustive `when` so that a new entry must be classified. The old split (family names for the settings rows and the smart alarm, model for the Health screen) is gone.
- All four names of the library's family list (`DW-H5600`, `DW-GH5600`, `GM-H5600`, `GBX-H5600`) resolve to `DW_H5600`, so no watch loses an entry. `GBD-H2000`, which the list did not contain, now gets the Settings rows (watch face, tide, watch health, notifications, workouts) and the smart alarm, as the Health screen already treated it.
- Call sites that asked the name list now ask `WatchInfoH5600Features`: `isH5600Watch()` (Settings rows, `PluginHub`, `WatchVariables`, plugin `Capabilities`) and `smartAlarmShown()` (Alarms tab, replaces `smartAlarmShownFor(name)`). The Health screen and `HealthViewModel` already used the model; they move with Phase 5.
- Exception: `BackgroundHealthRead.mayStart(address, name)` decides from a device name seen in an advertisement, before any connection, when `WatchInfo.model` is not set. `WatchInfo` has no public name-to-model lookup (`resolveModel` is private), so `WatchInfoH5600Features.isH5600Name(name)` still asks the library's family list. A `GBD-H2000` is therefore not read in the background until the library gets the lookup. A test pins this gap and says so.

Library change that closes the gap (in `WatchInfo.kt`, `GShockAPI`; needs a release and a version bump in `libs.versions.toml`):

```kotlin
/** True when the exact device name resolves to the DW-H5600 model; no watch needs to be connected. */
fun isH5600(watchName: String): Boolean = resolveModel(watchName) == WatchModel.DW_H5600
```

Then `isH5600Name` becomes `WatchInfo.isH5600(watchName)`, `isH5600Family` and its name list can be removed from the library, and the gap test is updated.

Tests: `H5600CapabilitiesTest` (module) is the single-fact mapping. `H5600ShadowMappingTest` (app) now checks that every DW-H5600 model watch gets every entry, other watches none, that the Settings rows, the smart alarm and the registry agree, a reconnect, and the name gap. `SmartAlarmCardTest` sets the watch through `WatchInfo` instead of passing names.

### Step 14: the watch face screen moves into the module, with Hilt (not yet validated)

Phase 5 starts. The first screen, and everything the watch-health screens share, moved to `h5600-support/src/main/java/` with their packages unchanged (`org.avmedia.gshockGoogleSync.ui.watchhealth` and `.watch`), so the screens still in the app compile without import changes.

Moved:

- `WatchFaceScreen`, `WatchFaceViewModel` (still a `@HiltViewModel`; the screen still calls `hiltViewModel()`).
- `WatchSettingsAccess` (the one reader and checked writer of watch settings: `@Singleton @Inject constructor()`, `NOT_UNDERSTOOD`, `SettingWriteResult.text`, `SettingRequests`, `isH5600Watch()`). It is used by the watch-health ViewModels, `SmartAlarmViewModel` and `PluginHub`, which stay in the app and keep injecting it.
- `WatchHealthWidgets` (`ValueRow`, `SwitchRow`, `ChoiceDialog`, `NumberDialog`, `TimeDialog`, `hhmm`, `WatchHealthLinks`), shared by every watch-health screen.
- `WatchInfoH5600Features` (package `org.avmedia.gshockGoogleSync.watch`), so the module decides H5600 itself; it only needs `WatchInfo`.

Seam: `WatchSettingsAccess` told the app's `RawSettings` cache to forget a code after a write. That is now `WatchSettingsAccess.onWritten` (a settable hook, default does nothing); `GShockApplication.onCreate` sets it to `RawSettings.shared.forget`. The constructor is unchanged, so `SingleSettingsPathTest` still builds `WatchSettingsAccess()`.

Visibility: `WatchFaceContent` was `internal`; it is public now, because the app's Robolectric and screenshot tests call it from another module. Nothing else in the moved files was `internal` or `private` at top level.

Gradle: `h5600-support` gets the Hilt plugin, `hilt-android`, `kapt(hilt-compiler)`, `hilt-navigation-compose`, `lifecycle-viewmodel-ktx` and `project(':ui-common')`. The app provides no new binding: `WatchSettingsAccess` is injectable from the module.

Source-scanning tests: `SingleSettingsPathTest`, `OneLifeLogReaderTest`, `AlwaysConnectedSourceTest` and `HaAppWiringTest` read the app's sources as text; each now also scans `../h5600-support/src/main/java`, so moved code stays covered. `SingleSettingsPathTest` reads `WatchFaceViewModel.kt` from its new path. The module has no match for any of their needles today.

Still in the app, in `ui/watchhealth`: `TideScreen`/`TideViewModel` (uses `LocalDataStorage`), `NotificationSettings*`, `WatchHealthSettings*`, `WorkoutSettings*`, `ProfileSection`, `BodyUnits`. They use only what moved plus `LocalDataStorage` and the library, so each can follow.

Watch for: this is the first Hilt code in the module. If the app fails with a missing binding or a duplicate, check that the Hilt plugin is applied to `h5600-support` and that the app's `hilt-compiler` and the module's agree on the version. Not tested here: the screens' behavior is unchanged, and `SubScreenBackTest`, `WatchFacesPerModelUiTest` and `MainScreensUiTest` (Robolectric) are the check.

### Step 15: the other watch-health screens move (not yet validated)

Same pattern as Step 14, nothing new in it. Moved to `h5600-support/.../ui/watchhealth/` (package unchanged): `NotificationSettingsScreen` and `NotificationSettingsViewModel`, `WatchHealthSettingsScreen` and `WatchHealthSettingsViewModel`, `WorkoutSettingsScreens` and `WorkoutSettingsViewModels` (list and per-activity), `ProfileSection`, `BodyUnits`.

None of them imports anything from the app. Four `internal` content functions that the app's Robolectric and screenshot tests call from another module are public now: `NotificationSettingsContent`, `WatchHealthSettingsContent`, `WorkoutSettingsListContent`, `WorkoutActivityContent` (their parameter types were already public). Every other `internal` or `private` declaration stays as it was.

Left in the app: `TideScreen` and `TideViewModel`. The ViewModel keeps the names of the user's own tide points in `LocalDataStorage` (app preferences). Moving it needs a small seam for that storage, with the same preference keys so existing names survive.

After this step the app's `ui/watchhealth` has only the tide screen. `SettingsScreen`, the navigation graph and the plugin code reach the moved screens by the same names as before.

### Step 16: the tide screen moves, with a name-store interface (not yet validated)

Moved to `h5600-support/.../ui/watchhealth/`: `TideScreen` and `TideViewModel`. With them the app has no code left in `ui/watchhealth`; the whole watch-health group is in the module.

The one app dependency was `LocalDataStorage` (the names of the three own tide points, which the watch cannot hold). It is a DataStore-backed singleton, so the module cannot have a second copy: DataStore allows one instance per file. Instead:

- `TideNameStore` (module): `name(n)` and `setName(n, name)`. `TideViewModel` takes it instead of a `Context`.
- `di/TideNamesModule.kt` (app): `LocalTideNameStore` implements it on `LocalDataStorage` and a Hilt `@Binds` provides it. The key is still `tide_point_name_<n>` and `put` is still asynchronous, so names saved by earlier versions are found and nothing about saving changed.

`TideContent` was `internal`; it is public now (the Robolectric and screenshot tests call it from the app). `TIDE_CREDIT_LINE` and everything else stay as they were.

Tests: `LocalTideNameStoreTest` (app, Robolectric, 4 tests): the keys are those of earlier versions, an unnamed point has an empty name, a name stored by an earlier version is found, a saved name lands under the old key. `TideScreenTest`, `TideScreenshotTest` and `SubScreenBackTest` still cover the screen.

### Step 17: the history and workout screens move (not yet validated)

Moved to `h5600-support/.../ui/health/history/` (package unchanged), all 12 files: the history section (`HistorySection`, `HistoryContent`, `HistoryViewModel`, `HistoryModels`, `HistoryShare`), the workouts section (`WorkoutsSection`, `WorkoutsContent`, `WorkoutsViewModel`, `WorkoutModels`, `WorkoutShare`) and the charts (`HistoryChart`, `ChartAxes`).

None of them imports anything from the app, uses a string resource, or depends on the rest of `ui/health`; the reverse holds: `StepCounterView` and `HeartRateDay` (still in the app) draw with `HistoryChart`, `ChartKind`, `ChartSeries`, `ChartLabels` and `ChartMark`, which are public. The two ViewModels are `@HiltViewModel`s like the watch-health ones, so `HealthScreen` still calls `HistorySection()` and `WorkoutsSection()` unchanged.

Visibility: `summary(...)` (the chart caption text) was `internal`; it is public now because `HistorySeriesTest` calls it from the app. The other `internal` functions (`niceStep`, `chartScale`, `chartTicks`, `tickText`, `paceText`, `chartFraction`, `chartRange`, `dayLines`, `nightLines`, `HistoryShare`, `WorkoutText`, `WorkoutShare`) are used only inside the group and stay internal.

`HistoryShare` and `WorkoutShare` create the share URI with the app's file provider (`"${context.packageName}.healthlog"`, declared in the app manifest with `res/xml/health_log_paths.xml`); that works from module code at run time because the authority is built from the package name. The manifest and the paths file stay in the app.

Also removed: the comment-only `app/.../ui/common/InfoButton.kt` left behind when `InfoButton` moved into `:ui-common`.

Tests are unchanged and are the check: `HistoryScreenshotTest`, `WorkoutsScreenshotTest`, `HistorySeriesTest`, `BodyLinesTest`.

What is left of Phase 5 is the Health screen itself (`ui/health`: `HealthScreen`, `HealthViewModel`, `StepCounterView`, `HeartRateDay`, `BodyLines`, `DwH5600LifeLogCard`, `ExerciseProfileCard`, `ProfileDialog`, `HealthLogShare`, `HealthOpenRead`, `StepSession`). It is generic as well as H5600: it shows the step counter of the other watches too, and it carries the string resources. That needs its own look before it moves.

### Step 18: the DW-H5600 LifeLog card moves, with its strings (not yet validated)

Correction to the Step 17 note: `ExerciseProfileCard` and `ProfileDialog` are not H5600 pieces. They have no H5600 code and `HealthScreen` shows `ProfileDialog` only when the model is not `DW_H5600`; they serve the other watches' exercise profile and stay in the app with the generic Health host (`HealthScreen`, `HealthViewModel`, `StepCounterView`, `HealthOpenRead`, `StepSession`, `HealthLogShare`).

Moved to `h5600-support/.../ui/health/` (package unchanged): `DwH5600LifeLogCard`, `HeartRateDay` (`HeartRateDayChart`) and `BodyLines`.

The card used to take the generic `HealthViewModel` and read two things from its state. It is now stateless: `DwH5600LifeLogCard(data: StepCounterData, lifeLogLoading: Boolean, modifier)`, and `HealthScreen` passes `state.stepCounterData` and `state.lifeLogLoading`. It still shows nothing for a watch without a LifeLog (the same `data.h5600 == null` rule), so `HealthScreen` still calls it for every watch. `BodyLines` was `internal`; it is public because `BodyLinesTest` calls it from the app.

Strings: the card's 14 strings (`activity_summary`, `card_activity`, `card_heart_rate`, `card_status`, `energy_estimate`, `heart_rate_day`, `heart_rate_recent`, `lifelog_status`, `loading_lifelog`, `new_data_waiting`, `resting_heart_rate`, `synced_at`, `up_to_date`, `workouts_status`) were used by nothing else, existed only in the default locale (no translations), and moved from `app/src/main/res/values/strings.xml` to `h5600-support/src/main/res/values/strings.xml`. The card imports the module's own `R` (`org.avmedia.gshockGoogleSync.h5600.R`). Unlike the three strings of Step 12 they are not duplicated in the app, so there is no second copy to drift.

Not moved on purpose: `HealthLogShare` (the app log's export helper, used by `AppLogScreen` and `GShockApplication`).

What is left of H5600 in `ui/health` is the H5600 branching inside the generic host: `HealthViewModel` (41 mentions: the LifeLog read, the H5600 average profile, the watch goal) and `HealthScreen` (the model checks for the history sections and the profile button). That is Phase 6 work (the call sites ask the registry), and it needs the ViewModel split before the registry can replace the checks.

### Step 19: the H5600 part of the Health ViewModel moves, the Health screen stays (not yet validated)

The Health screen, `HealthViewModel`, `StepCounterView`, `ProfileDialog` and `ExerciseProfileCard` stay in the app: they serve every watch that counts steps, the ABL-100 first. This step only takes the H5600 data and logic out of the ViewModel.

Tests first (`HealthViewModelTest`, app, Robolectric, 9 tests; no production change): they pin what the ViewModel does for each kind of watch. ABL-100: it reads its steps when the screen opens, shows the steps of this connection without reading again, polls every five minutes while shown, does not read when the step counter feature is unsupported, reads its exercise profile from the watch. DW-H5600: it never reads the watch from the screen (no `getStepCount`, no `getExerciseProfile`, no poll), shows what the connection delivered (with the goal from the watch), shows nothing new when nothing was delivered, and has a fixed average profile that cannot be saved.

The split: new `H5600Health` in the module with `averageProfile`, `sessionData()` (`H5600Session.data`) and `storedDay(context)` (the last stored day from the history database, failures logged through `H5600Logging`). `HealthViewModel` calls them in the places where it used `H5600Session.data`, the private average-profile constant and the inline database read. The branching stays in the ViewModel as `isDwH5600()` (its text is checked by `HealthOpenReadTest`, `StepSessionTest` and `BackgroundHealthReadWiringTest`), and it already asks the registry. A watch that is not an H5600 reaches none of the new code.

`H5600HealthTest` (app, Robolectric, 5 tests): the average profile, session data, no stored day when nothing is stored, the last stored day with its steps, an unreadable database gives no day and no crash.

Also in this step (found in your push):

- `h5600-support` still depended on the JitPack `libs.gshockapi` while the app uses `project(':api')`: two copies of `org.avmedia.gshockapi` on the classpath. It uses `project(':api')` now.
- `WatchInfo.isH5600(watchName)` is new in `api` (`resolveModel(name) == DW_H5600`; pure, needs no connection). The background read's `mayStart` decides from an advertised name through it, so a `GBD-H2000` is read in the background like the other DW-H5600 models. The family name list and `isH5600Family` stay in `api` unused by the app. The module's `isH5600Family` parameters are renamed `isH5600`.
- Phase 6 call sites: you already moved `Capabilities`, `PluginHub`, `HealthScreen`, `HealthViewModel`, `SettingsScreen` and `WatchVariables` to the registry.

The build-time switch is Step 21.

Addendum to Step 19, found when the module compiled against `:api`: the local library renamed the sixth activity value, `ActivitySeconds.unnamedSeconds` to `stillSeconds` (the version `2.0.4` had it the other way round, with `stillSeconds` as a deprecated alias). The decoder fills it from the same value, so stored rows and the `stillSec` database column are unchanged. `StoredHealth` and `HistoryMapper` (module) and two test fixtures (`HistoryTestData`, `HealthVariablesTest`) use `stillSeconds` now. A comparison of the whole library tree between `2.0.4` and the local `:api` shows only this rename, the decoder line that follows from it, and `WatchInfo.isH5600`.

### Step 20: the H5600 value mappings move (not yet validated)

Phase 7 starts. Moved to `h5600-support/.../watchvalues/` (package unchanged): `HealthVariables`, `SleepVariables`, `HeartRateDayVariables` and `WorkoutVariables`. They turn the LifeLog data (the day, the sleep night, the heart rate of the day, the newest workout) into the plain name-to-value maps the plugin host publishes (`health.*`, `workout.*`). They have no plugin API type in them, no app import, and only private members, so no visibility changed and none of their consumers (`WatchVariables`, `PluginHub`, the tests in the same package) needed an edit.

Not moved on purpose: `WatchSettingVariables`. It is plugin-facing (it imports `ValueType` and `DataUse` from the plugin API and uses `ValueMeta`, `WatchSettingRegistry`, `RawSettings` and `WatchDecoders`), and the plan says plugin API logic does not go into `:h5600-support`. It stays with the registry in the app.

The rest of the plugin side stays in the app as well: `WatchVariables` and `ValueMeta` (the registrations and their descriptions), `PluginHub`, `HistoryRecords`, `HostSettingsWriter`, `Capabilities`, `AccessGuard`. The H5600 knowledge they still hold is whether the watch is an H5600 (the registry) and which `health.*` names exist (the `NAMES` and `DESCRIPTIONS` of the moved objects).

Checked after the move: no identifier defined only in the app is used by the moved files; the source-reading tests that scan the module's sources (`HaAppWiringTest`, `SingleSettingsPathTest`, `OneLifeLogReaderTest`, `AlwaysConnectedSourceTest`) cover them. `NoScreenStartTest` still scans only the app's sources; the module has the share-sheet code of the history and workout screens (user-initiated `startActivity`), which it did not before the Step 15 move.

Tests are unchanged: `HealthVariablesTest`, `WorkoutVariablesTest`, `SleepAndSettingVariablesTest`, `HeartRateCurveAndModelTest`, `WatchSettingRegistryTest` and the SPI tests run against the module's classes.

### Step 21: the build-time switch for the H5600 health functions (not yet validated)

What it is: a build setting that leaves the DW-H5600's health out of the app. The watch still connects and everything else works as before: time, alarms, the smart alarm, the watch face, tide, notification settings, battery, temperature and firmware. Only the health is gone. Other watches, the ABL-100 first, are not touched at all.

How to use it. The setting is `h5600.health.enabled`; the default is `true` (health on). To build without the H5600 health:

- one build, on the command line: `./gradlew assembleGithubRelease -Ph5600.health.enabled=false` (or `assemblePlayStoreRelease`, `assembleGithubDebug`, any variant);
- every build on your machine: add `h5600.health.enabled=false` to `~/.gradle/gradle.properties`;
- every build of the project, for everyone: add `h5600.health.enabled=false` to the project's `gradle.properties`.

The value must be `false` to turn it off; anything else, or no setting, means on. Check the result in the generated `BuildConfig.java` of the variant (`app/build/generated/source/buildConfig/<variant>/org/avmedia/gshockGoogleSync/BuildConfig.java`): `H5600_HEALTH_ENABLED = false`. Changing the setting needs a rebuild; Gradle notices it. In Android Studio, put it in `gradle.properties` and sync.

How it works: `app/build.gradle` turns the property into `BuildConfig.H5600_HEALTH_ENABLED`, `GShockApplication.onCreate` sets `WatchInfoH5600Features.healthEnabled` from it first, and the contract has two facts now: `isH5600` (the library resolves the watch to the DW-H5600 model) and `healthEnabled`. `H5600Feature` classifies each entry: the health entries (`HEALTH`, `WATCH_HEALTH_SETTINGS`, `WORKOUT_SETTINGS`) need both facts; the others (`WATCH_FACE`, `TIDE`, `SMART_ALARM`, `NOTIFICATION_SETTINGS`, and the new `DEVICE_INFO`) need the model only. `DEVICE_INFO` is what the watch reports about itself over the H5600 channel (battery, temperature, firmware); the plugin values for them were gated on the health entry before and are not any more.

What disappears with the switch off, all through the one registry: the Health tab's LifeLog (and so the history and workout sections and the LifeLog card), the "Watch health settings" and "Activity settings" rows, the background LifeLog read (`isHealthReadName`), the plugin health values (`health.*`, the newest workout) and the plugin capabilities for health and steps. The Settings rows now appear one by one, each by its own entry (`WatchHealthLinks` takes a flag per row).

An H5600 must not be read as a step counter. With health off the library still reports a step counter for the DW-H5600, and the generic step reads (the Health screen, the `health.steps_today` plugin value, clearing the step history) would call `getStepCount()`, which on this watch starts a LifeLog transfer of up to three minutes. `isHealthDisabledH5600()` turns off the `time.step_counter` feature in `WatchFeatureManager`, the one gate those paths share: no Health tab, no step card, no `STEPS` capability. The test below checks that this is the only feature that differs.

Tests: `H5600CapabilitiesTest` (module) is the mapping for both facts. `H5600SwitchTest` (app, Robolectric, 7 tests): with health off a DW-H5600 is still an H5600 and has every entry except the health ones; the only features of the real `WatchFeatureManager` that differ from health on are `time.step_counter` and `step_counter_card` (ids read from its source, so a new one cannot be missed); the background read does not start but the name is still an H5600; the plugins get no health or steps but keep the firmware and alarms; the real `HealthViewModel` never calls `getStepCount()` for a connected DW-H5600; an ABL-100 is not touched at all (same entries, still a step counter, still read); with health on nothing changes; the application sets the flag from `BuildConfig.H5600_HEALTH_ENABLED` and the setting exists, on by default.

Known limits: the module's code is still in the APK (the app imports module types in many places), so this removes the behavior, not the code. The plugin settings that belong to health (the heart-rate and body settings) still exist for the plugin host as watch settings; they are settings of the watch, not health data. The H5600's `FIRMWARE_INFO` plugin capability moved out of the health capabilities so that it stays.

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

## Phase 5 survey

Measured on the current branch, before any screen moves.

- `ui/common` is 24 files, 1,195 lines, imported by 68 app files. Six of its files are in the default package (`AppText*`, `AppSwitch`, `AppTextLink`). It depends on 9 app string and drawable resources, on `GShockSmartSyncTheme`, and (one file) on `SessionManager`.
- The H5600 UI groups import `ui.common` in 17 files (`ui/watchhealth` 6, `ui/health` 8, `ui/health/history` 2, `SmartAlarmCard` 1).
- `ui/watchhealth` (14 files, about 1,700 lines) uses no `R.*` resource at all (its strings are in the code) and few app imports: `ui.common` widgets, `WatchSettingsAccess`, `RawSettings`, `WatchDecoders`, `LocalDataStorage`.
- `ui/health` and `ui/health/history` use 26 distinct string resources, which would have to move into the module with their translations.
- Every H5600 screen reads colors and typography from `MaterialTheme`, so the theme can stay in the app.

Order that follows from this: shared widgets first, then `ui/watchhealth`, then the history screens, then the main Health screen last (it carries the resources).

## Next Extraction Slice

1. Phase 5 is done: the watch-health screens, the history screens and the LifeLog card are in the module. The Health host stays in the app.
2. Phase 6: the call sites ask the registry (Step 9) instead of checking the model; the `GBD-H2000` question first; the build-time switch then.
3. Phase 7: plugin exposure through normalized values.

Do not move UI, settings, or watch-health screens before the real-watch checks in plan section 18 pass for what is already moved.

## Rollback

This work is reversible. To undo only this refactoring state, reset to the baseline branch state only after preserving unrelated work:

```bash
git --no-pager diff
git add -A
git status --short
```

Do not use `git reset --hard` or `git checkout --` unless the user explicitly approves a destructive rollback.

The code move can be rolled back package-by-package: restore `H5600Session` and its test to `ui/health`, remove the module dependency, then remove `:h5600-support` from `settings.gradle`.
