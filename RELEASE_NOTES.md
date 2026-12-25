# Release Notes - Casio G-Shock Smart Sync v42.9.50 — December 25, 2026

## Highlights

### ⚡ BLE Usage & Connection Optimizations
* **GShockAPI 2.1.0 Upgrade**: Upgraded core `gshockapi` dependency to `2.1.0`, optimizing Bluetooth Low Energy (BLE) connection sequences, background device discovery, and companion device pairing (`CompanionDeviceCoordinator`, `BluetoothStateReceiver`).
* **Background Connection Reliability**: Refined Bluetooth state handling and background reconnection logic in `GShockApplication` and `BluetoothStateReceiver` to reduce battery usage and improve connection speed.

---

# Release Notes - Casio G-Shock Smart Sync v42.9.48 — December 23, 2026

## Highlights

### 🎤 Non-Blocking Voice Permission & Microphone Graceful Fallback
* **Optional Voice Commands**: Separated the microphone permission (`RECORD_AUDIO`) from mandatory app initialization permissions in `CheckPermissions`. Declining microphone access now gracefully disables voice commands without blocking app startup, accompanied by a status toast and persistent decline tracking (`voicePermissionDeclined`).
* **Audio Permission State Check**: Updated `TimeViewModel` to verify `RECORD_AUDIO` permission status alongside recognition availability before enabling voice command features.

### ⚡ GShockAPI 2.0.8 & Connection Enhancements
* **GShockAPI 2.0.8 Upgrade**: Upgraded core `gshockapi` library dependency to `2.0.8` (including local `:api` module integration), improving connection confirmation robustness (`confirmsConnection = true`) and BLE exchange stability.
* **Notification Forwarding Polish**: Enhanced phone notification forwarder and policy handling (`PhoneNotificationForwarder`, `NotificationMonitorService`).

---

# Release Notes - Casio G-Shock Smart Sync v42.9.46 — December 22, 2026

## Highlights

### 🏃 ABL-100 Step Counter & History Integration
* **ABL-100 History Mapping**: Added dedicated history mapping (`HistoryMapper.stepsOnly`) and step session caching for ABL-100 and step-counter watch models, allowing step reads to populate history records and sync with Health Connect / plugins automatically.
* **Plugin Health & Stability**: Resolved compilation and runtime reference issues for `PluginHealth` and `PluginHealthBoard`, ensuring robust health status tracking in Settings > Plugins.

---

# Release Notes - Casio G-Shock Smart Sync v42.9.38 — December 4, 2026

## Highlights

### ⚡ Actions Screen Immediate Scratchpad Sync & Instant Save
* **Instant Scratchpad Updates**: Selecting or deselecting any action switch (Set Time, Reminders, Find Phone, Flashlight, Voice Assist, Next Track, Play/Pause, Prayer Alarms, Photo, Phone Dial, or Plugin Actions), changing camera orientation, or modifying phone numbers now updates the watch scratchpad (`0x22`) over Bluetooth and persists locally to `LocalDataStorage` instantly.
* **Save Button Removed**: Removed the "Save" button from the bottom of the Actions screen for a seamless, real-time configuration experience.

### 🏃 Health Data Sync Reliability
* **Background Health Read Fixes**: Enhanced background health data update handling (`BackgroundHealthRead`, `BackgroundReadPolicy`, `LastReadStore`) to ensure consistent health data polling and accurate last-read timestamps.

### ⌚ Smart Alarm Locale Time Formatting
* **12-Hour / 24-Hour Smart Alarm**: Updated the Smart Alarm card on the Alarms screen to format time dynamically according to system locale settings (12-hour AM/PM vs. 24-hour), matching the time formatting of standard watch alarms.

### 📱 Pre-Connection Watch List Layout & Scrollable Cards
* **Full-Height Watch List Card**: Repositioned the paired watch list card on the pre-connection screen to start directly below the watch graphic (`0.78f`) and extend to the bottom of the screen.
* **Internal Card Scrolling**: Enabled smooth vertical scrolling inside the watch list card with increased entry spacing (`8.dp`), accommodating collections with multiple paired watches.

### 🏃 Health Screen Polish & Pedometer Refinements
* **Anchored Profile Button**: Re-styled the Exercise Profile button on the Health screen to use a standard capsule `ButtonsRow` layout anchored cleanly at the bottom of the screen.
* **ABL-100 Header Cleanup**: Resolved a duplicate "Today" section header on the ABL-100 step counter card.

### 🛡️ GShockAPI & Protocol Engine Hardening
* **GShockAPI 2.0.4 Upgrade**: Upgraded core `gshockapi` library dependency to `2.0.4` for enhanced BLE communication stability and decoupled `:api` dependency.
* **BLE Notification Queueing Stability**: Optimized GATT notification subscription queueing during watch initialization, preventing descriptor write collisions (`status=-3`).
* **Complete Raw Setting Notification Handlers**: Registered missing H5600 setting notification handlers for codes `0x41` (65 / Heart Rate), `0x42`, `0x51`, and `0x54` in `WatchProtocol.kt`, eliminating unregistered notification warnings.
* **Raw Settings Retry Resilience**: Enhanced `RawSettingIO` read retries (`TRIES = 3`) to prevent basic settings (`0x13`) timeouts during early connection setup.

---

# Release Notes - Casio G-Shock Smart Sync v42.9.30 — November 23, 2026

## Highlights

### 🏃 DW-H5600 Watch Support, Watch Face Customization & LifeLog Health
* **DW-H5600 Model Support**: Added native support for the DW-H5600 (G-SQUAD series), including custom Watch Face layout settings, display customization dialog, and dedicated connection handling.
* **LifeLog & Health Integration**: Integrated DW-H5600 LifeLog step counts, calories/energy expenditure estimates, heart rate data, activity times, and hourly breakdown with session caching and real-time loading feedback.
* **Always-Connected Watch Connection Management**: Added per-watch connection control switches ("Allow connection") keyed by address and a 2-minute "Set up watch" window for background-syncing watch models.

### 🌊 Oceanus OCW-S400 Watch Support & Dynamic Feature-Gating
* **Oceanus OCW-S400 Model Support**: Added native support for the Oceanus OCW-S400 (Manta series), including custom vector watch graphics and specific pairing instructions ("Hold (A) for 2.5 s").
* **Capability Feature-Gating (`WatchFeatureManager`)**:
  * **Alarms & Actions Tabs**: Dynamically hides the Alarms tab for models without alarm registers (`alarmCount == 0`) and the Actions tab for models without configurable scratchpad storage (`WatchInfo.hasScratchpad`).
  * **Timer & Watch Settings**: Dynamically hides the Timer view and AUTO settings configuration button for models that do not support timer registers or basic watch settings, preventing invalid BLE calls (`0x18`, `0x13`).
  * **Prayer Alarms Safety**: Automatically gates prayer alarm execution on watch models that do not support alarms.

### ⚡ Dependencies & Core Engine
* **GShockAPI 1.9.0 Upgrade**: Upgraded core `gshockapi` library dependency to `1.9.0` for enhanced MIP/DW-H5600 protocol handling, watch face API support, and hardware synchronization stability.

---

# Release Notes - Casio G-Shock Smart Sync v42.9.28 — November 13, 2026

## Highlights

### 💾 Smart Baseline Change Tracking (`ChangeTracker`)
* **Accurate Pending Save Detection**: Introduced `ChangeTracker<T>` across feature ViewModels (`Alarms`, `Settings`, `Events`, `Timer`, `Actions`). Instead of marking a screen modified permanently on any click, the app now compares current values against a baseline (the values last read from, or sent to, the watch).
* **Revert-to-Baseline Auto-Clear**: Changing a value (e.g. an alarm time or a setting toggle) and changing it back to its original state automatically clears the pending save mark and disables the "Send to Watch" button.
* **Failure Safety**: Sending values to the watch temporarily updates the baseline. If a transmission fails, the previous baseline is restored so the "Send to Watch" button remains enabled for retry.

### ⚙️ Settings State & Immutability Hardening
* **Immutable State Updates**: Refactored `SettingsViewModel` and setting models (`Light`, `OperationSound`, `Locale`, `TimeAdjustment`, `Font`, `PowerSavingMode`) to use immutable property updates (`.copy(...)`).
* **State Preservation**: Fixed a bug where toggling Auto-Light or Operational Tone and pressing "Send to Watch" caused values to revert to default states. Setting values are now preserved and updated atomically.

### ⚡ Actions Screen Draft Management
* **In-Memory Drafts (`ActionsDraft`)**: Refactored `ActionViewModel`, `PhoneView`, and `PhotoView` to maintain a clean draft state of pending action changes.
* **Smart Action Buttons**: The "Send to Watch" button on the Actions screen now activates only when draft modifications differ from the persisted action configuration.

### 📅 Calendar & Reminders Persistence
* **Enabled Flag Preservation**: `EventViewModel` now preserves user-selected enabled/disabled toggle states for existing reminders when re-reading calendar events (`keepEnabledFlags`), preventing background calendar refreshes from resetting user preferences.

---

# Release Notes - Casio G-Shock Smart Sync v42.9.25 — November 11, 2026

## Highlights

### 🔌 Unified Watch Connection Session
* **One Source of Truth**: Introduced a connection `Session` that represents each watch connection from the first connection attempt until it ends. Screens, actions, and background services now read the connection state from the session instead of each listening to low-level Bluetooth events.
* **Fresh Session per Connection**: Every connection gets its own session, and a closed session is never reused, so a reconnect can no longer pick up state left over from the previous connection. Late or duplicate disconnect events for a different watch are ignored, and the first reason a session closes is the one that is kept.
* **Connection Button in the Session**: The button or trigger that started the connection (Normal, From Action, Automatic Sync, Find Phone, or Always Connected) is now read once, kept for the whole session, and used to choose which actions to run and which screen to open.
* **Connection Phases**: A session moves through Connecting, Ready, and Closed, and remembers why it closed, including whether it ended in an error.

### 🧭 Navigation Driven by the Session
* **Derived Screens**: The screen to show is now derived from the session state: the pre-connection screen while connecting, the Time, content selector, or run-actions screen once ready, and back to the start screen after a disconnect. The imperative navigation handlers were removed from `MainEventHandler`, and `IScreenManager` is gone.
* **Run Actions Without a Timer**: The Run Actions screen is now driven by the session and closes when the actions have been started, replacing the fixed 3-second delay. Unlocking the cover screen is also tracked in the session.
* **Unified Error Handling**: Errors close the session, release the connection, and show the message in a snackbar. Alarm loading failures now report through the same path instead of broadcasting an event.
* **Connection Spinner**: The spinner now shows whenever the session is connecting, so it is correct even when the screen opens in the middle of a connection attempt. The workaround for replayed events is gone.

### 📱 Reliability Fixes
* **Phone Finder**: Ringing now stops when the watch session ends. Fixed a bug where only the first ring registered its disconnect listener, which kept a stale context and reacted to unrelated disconnects.
* **Notification Forwarding**: The notification listener checks the session state at the moment a notification arrives, so it no longer depends on the service instance having seen the connection event.
* **Per-Connection Reloads**: The Settings and Events screens now reload once when a connection finishes setup, instead of twice. The watch name and address now flow through the session to the connection screen and local storage.
* **Actions Data**: `ActionContainer` loads its stored data once per session, as soon as the session is ready.

### 🧹 Event System Cleanup
* **Handle-Based Subscriptions**: Added `ProgressEvents.subscribe`, which returns a handle that cancels the subscription. It replaces named subscriptions, the `subscribeToProgressEvents` wrapper, and `Utils.AppHashCode()`. This also fixes the Settings screen never unsubscribing, and the snackbar host keeping a stale subscription after the screen was recreated.
* **Testable Seams**: The session layer now depends on small `ConnectionGateway` and `EventSource` interfaces, so it can be tested without the Bluetooth API.
* **Unit Tests**: Added about 60 JVM tests covering the session lifecycle, the connection button for every trigger, stale disconnects, pending-save clearing, close hooks, the event bridge, and the screen derived from the session. New test dependencies: `kotlinx-coroutines-test` and `mockk`.

---

# Release Notes - Casio G-Shock Smart Sync v42.9.24 — November 6, 2026

## Highlights

### ❤️ Dedicated Health Screen & Navigation
* **New Health Screen**: Extracted the step counter and exercise profile settings out of the Time screen into a dedicated, full-screen **Health** tab.
* **Heart Icon Navigation**: Added a Health tab featuring a heart icon in the bottom navigation bar, positioned directly alongside Time, Alarms, Events, Actions, and Settings.
* **Hardware-Gated Tab**: The Health screen tab is dynamically displayed only when connected to a watch model equipped with a step counter (`WatchInfo.hasStepCounter`).

### 🏃 Enhanced Fitness & Exercise Profile Dashboard
* **Inline Exercise Profile Card**: Replaced the popup dialog with a first-class, inline Exercise Profile card on the Health screen for configuring Step Goal, Height, and Weight with automatic locale unit detection (`cm`/`in`, `kg`/`lb`).
* **Expanded Activity Display**: Removed the step goal slider to give full focus to the step progress ring, distance (km/mi), calorie estimates, and hourly/daily activity charts.
* **Decoupled Architecture**: Introduced a dedicated `HealthViewModel` to independently handle step polling, activity metrics, and profile reads/writes, keeping the Time screen lightweight.
