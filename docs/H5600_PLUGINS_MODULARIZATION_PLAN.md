# H5600 and Plugin Modularization Plan

**Status:** implementation guide

This document is the execution plan for separating H5600 support and plugin integrations from the generic Casio G-Shock app. It is written for developers and AI coding agents. Each phase is shippable, reversible, and must pass a validation gate before the next phase starts.

The plan does not propose resetting the repository to an old commit. Current fixes for sessions, reconnect behavior, plugins, and H5600 health reads must be preserved.

## 1. Goals

The target architecture has three boundaries:

1. **Generic app**
   - Connection orchestration.
   - Navigation and bottom tabs.
   - Generic alarms, time, events, settings, and actions.
   - Plugin host lifecycle and security enforcement.

2. **H5600 feature module**
   - H5600 health, LifeLog, history, workout, watch-face, smart-alarm, and H5600 watch-settings behavior.
   - H5600 session state and background transfer coordination.
   - H5600-specific Compose screens and ViewModels.

3. **Plugins**
   - Compiled integration libraries for Home Assistant, Health Connect, TRMNL, and future destinations.
   - Data delivery through the existing `plugin-api` and `PluginHost` interfaces.
   - No direct dependency on app UI classes or H5600 internals.

The desired dependency direction is:

```text
H5600 module -> GShockAPI + feature contracts
Generic app -> feature contracts + H5600 module
Plugin host -> plugin-api + normalized app services
Plugins -> plugin-api only
```

The generic app must not contain model-specific branches such as `if (WatchInfo.model == DW_H5600)`.

## 2. Non-goals

Do not initially:

- Move `GShockAPI` protocol implementations into this app's Android modules.
- Make plugins perform raw BLE commands or inspect GATT services.
- Convert the app to dynamic plugin downloads or runtime code loading.
- Reintroduce every H5600 branch by model name in generic UI code.
- Delete the plugin host while plugins are still bundled in the app.
- Reset or squash existing history.
- Change generic watch behavior while extracting H5600 code.

Dynamic loading remains inappropriate: plugins are compiled into the app and reviewed source because the existing plugin API is a host interface, not a sandbox.

## 3. Baseline policy

Before implementation:

1. Record the current commit, release tag, and a clean `git status`.
2. Create a branch named `modularize/h5600-plugin-support`.
3. Create a baseline tag only if this exact commit will be used for a comparison release:
   `git tag -a before-h5600-modularization -m "..."`.
4. Do not run `git reset --hard`, `git checkout --`, or force-push.
5. Preserve work-in-progress commits instead of rewriting history.

Do not use `a329d69d` as the branch base merely because it contains an earlier H5600 implementation. It is a point inside the H5600/plugin transition and does not contain later fixes.

Use `main` unless another baseline is selected after reviewing release behavior and real-watch test evidence.

## 4. Required module contracts

Create a small shared contract package outside the H5600 implementation. The generic app must depend on contracts, while the H5600 module implements them.

Suggested contracts:

```kotlin
interface H5600Support {
    val screens: H5600ScreenRegistry
    val session: H5600SessionGateway
}

interface H5600ScreenRegistry {
    fun isAvailable(feature: H5600Feature): Boolean
}

sealed interface H5600Feature {
    data object Health : H5600Feature
    data object WatchFace : H5600Feature
    data object Tide : H5600Feature
    data object SmartAlarm : H5600Feature
    data object WorkoutSettings : H5600Feature
    data object NotificationSettings : H5600Feature
}
```

Use capabilities instead of model names when the generic app decides whether to offer a screen.

The initial contract should expose only operations the app genuinely needs:

- Whether a feature is available for the connected watch.
- Navigation entry composables or route names.
- Session state needed to render Health.
- Health/history/workout read services.
- Setting read/write services.
- Lifecycle hooks for connection loss and reconnect.

Do not put Android `NavController`, `GShockAPI`, BLE classes, or plugin internals in the shared contract.

## 5. Module structure

Add a Gradle Android library module:

```text
:h5600-support

src/main/java/org/avmedia/gshockGoogleSync/h5600/
  H5600SupportImpl.kt
  H5600FeatureRegistry.kt
  H5600ModuleEntry.kt

  health/
    H5600Session.kt
    HealthScreen.kt
    HealthViewModel.kt
    LifeLogCard.kt

  history/
    HistoryMapper.kt
    HistoryStore.kt
    HistoryScreenModels.kt

  settings/
    WatchFaceScreen.kt
    WatchFaceViewModel.kt
    WatchHealthScreen.kt
    NotificationSettingsScreen.kt
    WorkoutSettingsScreens.kt
    WorkoutSettingsViewModels.kt

  session/
    BackgroundHealthRead.kt
    BackgroundReadPolicy.kt

  data/
    StoredHealth.kt
    WorkoutStore.kt

src/test/java/org/avmedia/gshockGoogleSync/h5600/
```

Update `settings.gradle`:

```groovy
include ':app', ':h5600-support'
```

Make `app/build.gradle` depend on the module:

```groovy
implementation(project(':h5600-support'))
```

The module may depend on:

- `GShockAPI`.
- AndroidX Compose and Lifecycle.
- Hilt.
- Room or DataStore if retained by the app's existing services.
- Shared app contracts, but not app implementation packages.

The module must not depend on `app/src/main/java/org/.../plugins`.

## 6. Phase 0: inventory and characterization

**Deliverables**

- A source inventory of every H5600 reference.
- A producer/consumer table for H5600 data.
- Characterization tests for connection, reconnect, and LifeLog behavior.
- A baseline test command recorded in the migration guide.

**Inventory commands**

Run targeted searches, but do not use `grep` when `rg` is available:

```bash
git grep -n -i h5600 -- app/src/main app/src/test
rg -n "H5600|h5600" app/src/main app/src/test docs
```

Create a table with columns:

| File | Package owns | Watch API | UI | Storage | Plugin exposure | Direct model checks |

The current source areas to inventory are:

- `ui/health`
- `ui/watchhealth`
- `ui/alarms/SmartAlarmCard.kt`
- `history`
- `session/BackgroundHealthRead.kt`
- `session/BackgroundReadPolicy.kt`
- `watchvalues/HealthVariables.kt`
- `watchvalues/WatchSettingRegistry.kt`
- `watchvalues/WatchVariables.kt`
- `plugins/PluginHub.kt`
- `plugins/HostSettingsWriter.kt`
- `plugins/AppPluginHost.kt`
- `GShockApplication.kt`
- `BottomNavigationBarWithPermissions.kt`
- `SettingsScreen.kt`

**Characterization tests**

Before moving code, add or confirm tests for:

- DW-H5600 versus GBX-H5600 feature availability.
- LifeLog read while connected.
- Background LifeLog read policy.
- Watch-list switch behavior.
- Link drop and reconnect behavior.
- The link staying open during H5600 setup.
- Watch face count and allowed face items.
- Smart alarm visibility.
- Stored history merging.
- Workout storage and newest-workout selection.
- Plugin host setting-write readiness.

**Gate**

Phase 0 is complete when:

- The inventory has no unexplained H5600 file.
- Every direct H5600 call is classified as protocol, session, UI, storage, or plugin exposure.
- At least the existing unit suite passes from the baseline.

## 7. Phase 1: shared contracts and capability mapping

**Deliverables**

- Shared feature and H5600 session interfaces.
- A capability mapper backed by `GShockAPI`/`WatchInfo`.
- A shadow implementation that delegates to current app code.

**Agent steps**

1. Add the contract module or package.
2. Add H5600 capability values for LifeLog, health history, workouts, watch face, tide, smart alarm, and notification settings.
3. Replace only new registrations with the capability API.
4. Do not yet change navigation or remove existing H5600 checks.
5. Add JVM tests for every capability mapping.

**Example requirement**

A generic Settings screen may ask:

```kotlin
featureRegistry.isAvailable(H5600Feature.WatchFace)
```

It must not ask for `WatchInfo.name` or parse `"H5600"`.

**Gate**

- Existing UI behavior is unchanged.
- Shadow mapping produces the same entries as current model checks.
- All old and new tests pass.

## 8. Phase 2: Gradle module shell

**Deliverables**

- `:h5600-support` Android library module.
- Empty public entry registry.
- Hilt and Compose configuration.
- Module unit-test target.

**Agent steps**

1. Update `settings.gradle`.
2. Add `h5600-support/build.gradle` with the Android library plugin and matching compile SDK.
3. Add Kotlin, Compose, Hilt, and test dependencies used by moved code.
4. Add `implementation(project(':h5600-support'))` to the app.
5. Compile both variants.

Do not configure module-specific application IDs or duplicate `GShockApplication`.

**Gate**

- `./gradlew :h5600-support:assemble` passes.
- `./gradlew :app:assembleGithubDebug` passes.
- `./gradlew testGithubDebugUnitTest` passes.

## 9. Phase 3: move pure H5600 data and history code

Start with code that has no Compose or navigation dependency.

**Move first**

- H5600 health mapping.
- Sleep, blood oxygen, heart-rate, activity, and daily-summary mappers.
- History mapping and merge helpers.
- Workout mapping and storage interfaces.
- Stored-health DTO conversion.
- Pure watch-face and setting codecs only if ownership is moving with them.

**Keep in `GShockAPI`**

- Raw LifeLog parsing.
- Raw BLE protocol frames.
- Watch-face/setting codec primitives that are general library capabilities.

**Adapter rule**

The module should receive normalized app types or existing `GShockAPI` DTOs. It should not receive `NavController`, Compose UI state, or app ViewModels.

**Agent steps**

1. Copy, do not delete, the first pure slice.
2. Make both old and new implementations compile during the shadow period.
3. Change one test or consumer to import the module implementation.
4. Delete the old implementation only after all consumers move.
5. Keep git commits small: one package or responsibility per commit.

**Gate**

- Mapper output is identical between old and new implementations.
- Round-trip and merge tests pass.
- No app package imports the module's internals.

## 10. Phase 4: move H5600 session state and background reads

This phase owns the highest hardware risk.

**Move**

- `H5600Session`.
- Cached LifeLog state.
- `H5600HealthIO` lifecycle callbacks.
- Background-read policy.
- Armed-sync and watch-initiated connection policy.
- Stored day merge behavior.
- Workout transfer callbacks.

**Lifecycle requirements**

- The session must survive the Health screen not being created.
- The background transfer must remain active independently of Compose.
- A disconnected connection must not let stale transfer completion mutate a new session.
- A link drop must cancel or quarantine the old session result.
- Cache lifetime must match connection lifetime exactly.

**Interface**

The module should expose an Android-independent session gateway to app services:

```kotlin
interface H5600SessionGateway {
    val state: StateFlow<H5600SessionSnapshot>
    val inFlight: Boolean
    suspend fun readIfNeeded(): H5600ReadResult
    fun clearForConnection(connectionId: String)
}
```

`GShockApplication` or the app session coordinator wires callbacks into this gateway. No ViewModel owns the gateway.

**Agent steps**

1. Move pure session snapshots and policy first.
2. Add a connection-ID guard.
3. Add callback adapters in `GShockApplication`.
4. Move `BackgroundHealthRead` and its policy into the module.
5. Expose `isActive` to generic plugin read/write scheduling until plugin/UI adapters are complete.

**Gate**

- Unit tests for policy and stale-session cancellation pass.
- Existing session cache tests pass in the module.
- Real-watch tests cover initial read, repeated read, reconnect, link drop, and switch-off/watch-initiated behavior.

## 11. Phase 5: move H5600 ViewModels and Compose screens

**Move**

- H5600 Health screen and LifeLog cards.
- H5600 history and workout screens.
- Watch-face screen and ViewModel.
- Watch-health settings screens and ViewModels.
- Notification and tide settings screens.
- Smart-alarm card, if it remains in a model-specific UI module.

**Register navigation**

Keep route ownership in the app initially:

- `H5600Health` route can render the H5600 implementation.
- `WatchFace`, `Tide`, `WatchHealth`, `NotificationSettings`, and workout routes remain app navigation routes for now.

The module exposes public composables:

```kotlin
@Composable
fun H5600HealthScreen(onBack: (() -> Unit)? = null)

@Composable
fun H5600WatchFaceScreen(onBack: () -> Unit)
```

The app's `NavHost` imports these entry composables:

```kotlin
composable(Screens.Health.route) {
    if (h5600FeatureRegistry.isAvailable(H5600Feature.Health)) {
        H5600HealthScreen()
    } else {
        GenericHealthScreen()
    }
}

composable(Screens.WatchFace.route) {
    H5600WatchFaceScreen(onBack = { navController.popBackStack() })
}
```

The route remains owned by generic navigation. The feature implementation remains in the module.

**Agent steps**

1. Move one screen at a time, beginning with watch face or smart alarm.
2. Replace direct H5600 ViewModels and storage with module APIs.
3. Preserve app theme, `AppSubScreen`, link bar, and content padding from the app host.
4. Run Compose screenshot tests after each screen move.
5. Move the main Health screen after history and session extraction are stable.

**Gate**

- Desktop/unit and Robolectric screenshot tests pass.
- Module resources resolve.
- Back behavior and tab navigation are unchanged.
- Generic watches do not enter H5600 composables.

## 12. Phase 6: remove H5600 branches from generic code

After the module owns H5600 UI and state, search generic app packages for direct model decisions.

Allow direct H5600 references only in:

- The H5600 module.
- A capability adapter that translates watch capabilities.
- Library integration code such as `GShockRepository`.

Replace generic branches with registries or capabilities:

```kotlin
if (watchCapabilities.supports(WatchCapability.LifeLog))
```

For Settings, the app asks the feature registry whether rows exist. It must not format H5600 names or inspect protocol classes.

For bottom navigation, the generic Health tab remains generic and delegates to the Health screen's selected implementation.

**Gate**

- `rg -n "H5600|h5600|DW_H5600" app/src/main/java/org/avmedia/gshockGoogleSync` yields only approved adapters or intentional compatibility code.
- Generic ViewModels have no H5600-specific state or storage imports.
- All watches retain the generic path.

## 13. Phase 7: normalize plugin exposure

The H5600 module must expose normalized data to the app plugin host. The plugin host should not inspect H5600 internals.

Create adapter services in the generic app or a small shared feature package:

- `H5600ValueAdapter`
- `H5600HistoryAdapter`
- `H5600SettingAdapter`
- `H5600HealthReadAdapter`

They map module state into existing plugin structures:

- `WatchVariables`
- `HistoryRecords`
- `WatchSettingRegistry`
- `WatchEvent`
- `PluginHost.lastValues/history/settings/command`

**Keep these restrictions**

- Plugins never receive raw LifeLog frames unless they explicitly declare a raw setting/data access already supported by policy.
- Plugins never read H5600 state outside `PluginAccess` declarations.
- Plugin setting writes use the existing readiness and command scheduler.
- H5600 session activity blocks plugin writes in the same way generic health transfers do.

**Gate**

- Existing `PluginHub` tests pass.
- AccessGuard still fails closed.
- Settings writes remain all-or-nothing and round-robin queued.
- Plugin events preserve serial ordering.

## 14. Plugin module separation

The existing plugins remain external compiled Gradle dependencies for now.

Do not move Home Assistant or plugin API logic into `:h5600-support`.

Future plugin repository structure:

```text
smartsync-plugins/
  plugin-api/
  plugins/
    homeassistant/
    healthconnect/
    trmnl/
```

For each plugin:

1. Depend on `plugin-api`.
2. Keep Android UI and storage inside the plugin module.
3. Declare access narrowly.
4. Add `else ->` handling for future enum and API values.
5. Add fake-host unit tests.
6. Test plugin activation and deactivation.
7. Update the app dependency only after plugin compatibility is verified.

The app plugin host remains responsible for discovery and enforcement.

## 15. Dependency and Hilt rules

`GShockApplication` is not allowed to reach module internals directly after extraction. Inject or register a small interface instead.

Do not create circular Hilt dependencies:

```text
h5600-support -> GShockRepository contract
GShockApplication -> H5600Support implementation
PluginHost -> H5600 adapter
```

The app may install H5600 Hilt modules. The module should expose public entry points only for required services.

Rules:

- A module ViewModel may use app-level repository interfaces.
- The module must not import app package-private UI state.
- Generic app code must not construct H5600 module ViewModels manually; use Hilt.
- Plugin code must not use Hilt from the app.

## 16. Storage migration

Preserve existing key names and data locations.

Before moving a store:

1. Record the exact shared-preference/DataStore/Room key.
2. Record the watch identifier used by the key.
3. Determine whether migration is required.
4. Implement a read adapter that retains old keys.
5. Add a one-way migration test.
6. Do not delete old data in the first release.

Current H5600-adjacent stores include:

- `H5600_LIFELOG` cache behavior.
- Alarm and workout stores.
- History day/hour/night/heart-rate rows.
- Legacy Home Assistant watch keys.
- Plugin per-watch storage.

During extraction, storage ownership may move while key names remain unchanged.

## 17. Testing matrix

### JVM unit tests

At every phase, run:

```bash
./gradlew testGithubDebugUnitTest
```

The module should also run:

```bash
./gradlew :h5600-support:testDebugUnitTest
```

Required test categories:

- Capability mapping.
- H5600 LifeLog mapping.
- Sleep and body readings.
- Heart-rate curve merging.
- History merge and export.
- Workout mapping and newest-workout selection.
- Background-read policy.
- Link readiness and setting-write readiness.
- Watch-face and setting validation.
- Smart-alarm visibility.
- Plugin access enforcement.
- Storage migration compatibility.

### Screenshot tests

Run affected Compose screenshot tests after moving each UI slice:

```bash
./gradlew :app:recordRoborazziGithubDebug
./gradlew :app:verifyRoborazziGithubDebug
```

Screenshot tests must cover:

- DW-H5600 Health loading and loaded state.
- GBX-H5600 Health state.
- Generic watch Health state.
- Watch-face choices per model.
- H5600 Settings entries.
- Smart-alarm card.
- Plugin cards and details.

### Lint and build

Run:

```bash
./gradlew :h5600-support:lintDebug
./gradlew :app:lintGithubDebug
./gradlew :app:assembleGithubDebug
./gradlew :app:assemblePlayStoreDebug
```

## 18. Real-watch validation gates

The following require a real DW-H5600 or GBX-H5600 and must not be marked complete by unit tests.

### Connection and session

- Initial connect from pre-connection screen.
- Watch-initiated connect behavior.
- Always-connected switch on and off.
- Link drop and reconnect.
- Connection setup completing after 47 01.
- Repeated LifeLog reads.
- Background read while app UI is not open.
- Opening Health while a background transfer is active.
- Closing and reopening Health after transfer completion.

### Health and history

- Steps, hourly steps, calories, and step goal.
- Heart rate, sleep, blood oxygen, cardio, and stairs where decoded.
- Stored history remains merge-safe across a new transfer.
- Workout capture and newest-workout display.
- Export and share output.

### Settings and UI

- Watch-face read and write.
- Custom face items.
- Tide availability only on supported models.
- Workout activity list order and toggles.
- Smart alarm read and write.
- Notification settings and supported characteristic detection.
- Settings remain unavailable or hidden for unsupported models.

### Plugins

- Plugin activation and permission flow.
- Plugin event during connected state.
- Plugin event across a reconnect.
- Setting writes blocked during a health transfer.
- Setting writes sent after readiness.
- Plugin queue behavior on failed or dropped watches.

## 19. Rollback rules

Every phase must leave a clean rollback point.

Before moving a package:

- Commit or stash all changes for that package.
- Record the old file set in the commit message.
- Validate the baseline on the same device and build flavor.

If a gate fails:

1. Stop further extraction.
2. Keep the failing commit available for diagnosis.
3. Remove or disable the adapter registration.
4. Revert only the current phase's changes.
5. Rerun that phase's gate before retrying.

Do not revert unrelated user changes.

## 20. Definition of done

The modularization is complete when:

- `:h5600-support` owns H5600 UI, ViewModels, session state, H5600 storage, history, and watch-settings implementations.
- Generic app navigation registers H5600 screens through public feature entry points.
- Generic app code no longer imports H5600 session internals or checks raw H5600 model names.
- `GShockAPI` remains responsible for BLE and protocol implementation.
- Plugin host exposes normalized values and history, never H5600 internals.
- Existing plugin implementations remain independently reviewed library dependencies.
- H5600 behavior is covered by unit, screenshot, and real-watch checks.
- Storage key compatibility has been verified.
- Release builds for GitHub and Play Store pass.
- The app can run without H5600 code loaded in the first version if the module is disabled by build configuration.

## 21. Execution order for the first implementation session

The first session should not move UI or plugins. It should prove the boundary.

1. Create the baseline branch and inventory.
2. Add capability contracts.
3. Add `:h5600-support` with no behavior.
4. Move `H5600Session` and pure cache/policy code first.
5. Point one existing consumer at the module implementation.
6. Run the focused H5600 session tests.
7. Stop and assess real-watch risk before moving Compose screens.

Recommended stopping point after the first vertical slice:

```text
app session/background reader
  -> :h5600-support session gateway
  -> existing H5600 data types
  -> PluginHost value adapter
```

This proves that the feature module can own data and lifecycle without owning the app navigation or plugin runtime.
