# WearDo Persistent Coding & Architecture Rules

These rules apply to all contributors and AI agents working in `c:\Users\Aral\source\repos\WearDo`.

---

## 1. Toolchain & Gradle Build Rules

- **Windows Build Environment**: Always export `JAVA_HOME` to Android Studio's JBR (`OpenJDK 25.0.4.1`) before invoking Gradle:
  ```powershell
  $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
  .\gradlew.bat :shared:model:test :shared:caldav:test :shared:data:testDebugUnitTest :shared:sync:testDebugUnitTest :mobile:feature:testDebugUnitTest :mobile:testDebugUnitTest :mobile:assembleDebug :wear:feature:testDebugUnitTest :wear:testDebugUnitTest :wear:assembleDebug :e2e:core:testDebugUnitTest :e2e:mobile:testDebugUnitTest :e2e:wear:testDebugUnitTest :e2e:crossapp:testDebugUnitTest --no-daemon --max-workers=1 "-Dorg.gradle.jvmargs=-Xmx1536m -Dfile.encoding=UTF-8"
  ```
- **AGP 9.5.3 Built-in Kotlin**: AGP 9.x includes built-in Kotlin support.
  - **NEVER** apply `org.jetbrains.kotlin.android` or `org.jetbrains.kotlin.kapt`.
  - For Compose modules, apply `org.jetbrains.kotlin.plugin.compose` and set `buildFeatures { compose = true }`.
  - For Room annotation processing, apply `com.google.devtools.ksp` (`2.3.6`) with `room.schemaLocation` exported.
- **JVM Target Alignment**: Explicitly set `JavaVersion.VERSION_17` and `JvmTarget.JVM_17` across **all** modules (`:shared:model`, `:shared:caldav`, `:shared:data`, `:shared:sync`, `:mobile:feature`, `:mobile`, `:wear:feature`, `:wear`, `:e2e:core`, `:e2e:mobile`, `:e2e:wear`, `:e2e:crossapp`) so pure-JVM and Android modules resolve cleanly under the Java 25 Gradle daemon (`toolchainVersion=25`).
- **Centralized Dependencies**: Declare all dependency versions, library coordinates, and plugin aliases in `gradle/libs.versions.toml`. Do NOT add `material-icons-extended`; use the vendored Apache-2.0 `WatchIcons.kt` / `CompanionIcons.kt` subsets and keep full R8 (`isMinifyEnabled = true`, `isShrinkResources = true`) enabled on release builds. Expose manifest-registered Service base libraries (`wear.tiles`, `watchface.complications*`, `play.services.wearable`) via `api(...)` in `:wear:feature` and `:mobile:feature` so `lintVitalRelease` and IDE scans resolve `Service` superclasses cleanly.
- **Android SDK Levels**: `compileSdk = 37` (`compileSdkMinor = 2`, required by Compose BOM `2026.11.01`), `minSdk = 31`, `targetSdk = 37`.
- **Aligned Application ID**: Both `:mobile` (`WearDoCompanion/app`, namespace `org.aralozkaya.weardocompanion`) and `:wear` (`WearDoWatch/app`, namespace `org.aralozkaya.weardo`) use `applicationId = "org.aralozkaya.weardo"` to support Wear OS Play multi-APK matching, Data Layer, and `RemoteActivityHelper` install prompts.

---

## 2. Module Boundaries & Shared-Utility Extraction

- `:shared:model` (Pure Kotlin JVM): Platform-agnostic `VTODO` domain models (`TodoTask`, `TaskStatus`, `TaskPriority`, `RecurrenceRule`, `TaskReminder`, `CalDavDirectory`, `SyncConfig`, `AppSettings`, `TaskFilter`) and pure-Kotlin utilities (`DateTimeUtils`, `TaskValidation`, `EtagUtils`, `PriorityStatusUtils`).
- `:shared:caldav` (Pure Kotlin JVM): `IcsCodec` (`biweekly:0.6.8`) and `CalDavClient` (`OkHttp` + `DocumentBuilderFactory`). Zero Android framework dependencies.
- `:shared:data` (Android Library): Room offline database (`WearDoDatabase`, outbox tombstones), DataStore Preferences (`1.3.0`), `CredentialStore` (`datastore-tink:1.3.0`), `TaskRepository`, and `SettingsRepository`.
- `:shared:sync` (Android Library): WorkManager sync workers, DAVx⁵ (`org.dmfs.tasks`) bridge, Direct CalDAV sync engine, Wearable Data Layer relay.
- `:mobile:feature` (Android Library): Phone companion Jetpack Compose Material 3 Expressive screens, ViewModels, `.ics` import/export, watch-install coordinator, and phone reminder alerts.
- `:mobile` (Android Application): Thin phone companion application shell hosting `MainActivity`, `WearDoCompanionApplication`, manifest permissions, and `WearDoCompanion` packaging.
- `:wear:feature` (Android Library): Standalone Wear OS Compose Material 3 screens, ViewModels, Tiles (`Material3TileService`), Watch Face Complications, and watch reminder alerts.
- `:wear` (Wear OS Application): Thin Wear OS application shell hosting `MainActivity`, `WearDoWatchApplication`, manifest permissions, and Tile/Complication declarations.
- `:e2e:core`, `:e2e:mobile`, `:e2e:wear`, `:e2e:crossapp` (Android Libraries): Opaque-box E2E test suites verifying shared invariants, phone UI, watch UI/Tiles/Complications, and cross-app end-to-end flows.
- **Deduplication Rule**: Never duplicate date/time formatting, ETag normalization, task filtering/sorting, validation, or RFC 5545 logic in `:mobile` or `:wear`. Extract shared helpers into `:shared:model`, `:shared:caldav`, or `:shared:data`.

---

## 3. Jetpack Compose & Material 3 Expressive Rules

- **Phone (`:mobile`)**: Use Material 3 Expressive (`androidx.compose.material3:material3:1.5.0+` via Compose BOM `2026.11.01`) with `MaterialExpressiveTheme`, `MotionScheme.expressive()`, default `MaterialExpressiveTheme` shapes, true edge-to-edge (`SystemBarStyle.auto(TRANSPARENT, TRANSPARENT)`, `isNavigationBarContrastEnforced = false`, applying bottom system-bar + FAB padding inside scrollable list/column content rather than clipping outer containers), flexible top bars (`.ics` import/export lives in Settings only; no internal CalDAV/RFC 5545 labels or subtitles in user-facing UI), first-launch Onboarding Wizard (`OnboardingScreen`, persisted via `AppSettings.onboardingCompleted`), **DAVx⁵ Companion Bridge Mode** (`SyncMode.isCompanionBridgeOnly()` disables phone To-Do UI, search, FAB, `.ics`, and phone reminders so the phone app strictly bridges DAVx⁵ to `WearDoWatch`), default `FloatingActionButton` (no shape/color overrides, no floating toolbar) opening task creation as a full-screen modal (`TopAppBar` with `Close` + `TextButton("Save")` and `pinnedScrollBehavior()`), `SharedTransitionLayout` + `sharedBounds` Container Transform (with `OverlayClip` and `SharedTransitionDefaults`) for shallow list hero transitions (`FAB → New Task` modal and main-list `Task Card → Edit Task`; leave `sharedBoundsKey = null` on nested subtasks and search overlay cards), horizontal sliding `NavHost` transitions (`slideIntoContainer`/`slideOutOfContainer` with default specs) for Settings / Sync Setup / nested subtask navigation, and untouched built-in predictive back gestures (`android:enableOnBackInvokedCallback="true"` — do not override `predictivePopEnterTransition`/`predictivePopExitTransition` or animation speeds/vectors), clickable M3 `Card(onClick = ...)` so ripples match card corner radii (never attach `.clickable(...)` outside `Card`), destructive bottom `Delete Task` `Button` (`MaterialTheme.colorScheme.error`/`onError`) on edit screens (no bottom save button, no wavy progress indicator above the completion `Slider`), full-screen `SearchBar` + `ExpandedFullScreenSearchBar`, a single connected `ToggleButton` group for built-in categories paired with an M3 Expressive `DropdownMenuPopup` + `DropdownMenuGroup(shapes = MenuDefaults.groupShape(...))` + selectable `SelectableDropdownMenuItem(shapes = MenuDefaults.itemShape(...))` Sort menu (no stacked button groups), `PullToRefreshBox` gated so collapsed `MediumFlexibleTopAppBar` expands first (`scrollBehavior.nestedScrollConnection` inside `PullToRefreshBox`, `enabled = collapsedFraction < 0.01f`, no manual sync button), and dynamic color where enabled.
- **Errors & Loading Indicators (`:mobile` & `:wear`)**:
  - **Errors as Snackbars or Modal Dialogs ONLY**: Never append error messages inline into the view body/root; present errors exclusively via Material 3 `SnackbarHost` (Phone) or modal `AlertDialog` (Phone/Watch).
  - **In-Button Loading Indicators**: Any button triggering an async action MUST display its loading indicator **inside the triggering button** (compact `CircularProgressIndicator`), never in the activity/screen view hierarchy. Any exception (such as gesture-driven pull-to-refresh indicators) requires explicit user approval on a case-by-case basis.
- **Watch (`:wear`)**: Use Wear Compose Material 3 (`androidx.wear.compose:compose-material3:1.7.2`) with `AppScaffold`, `ScreenScaffold(scrollState, edgeButton = ...)` so curved `EdgeButton`s animate in only at the bottom, `TransformingLazyColumn` with bezel-safe `rememberWatchListContentPadding` (`5.2%`, `>= 10.dp` horizontal padding on round screens) on round and square screens (pair `.transformedHeight(this, transformationSpec)` ONLY with components that also receive `transformation = SurfaceTransformation(transformationSpec)` to prevent scroll overlap), tight card-to-card spacing (`4.dp` on task list / option lists, `6.dp` on editor / detail / settings) with preserved header padding via `WatchFieldLabel` (`enabled` flag for disabled state) and `watchSectionHeader` (`isFirst = true` for leading headers), no `"Watch Settings"` title header, `"Auto sync"` `SwitchButton` (no `"Every ..."` secondary label) above a friendly `"Sync every ..."` period `Slider` (disabled/grayed out when Auto sync is off), `"Description (Optional)"` placeholder, chained Date+Time pickers for Start and Due rows (no separate Time row), Categories sub-screen with a single text input + trailing `FilledIconButton(Add)` (no duplicate button label), task detail screen where tapping the summary card opens Edit, bottom `EdgeButton` toggles Complete/Reopen, and a full-row `Add subtask` button sits above `Delete`, default `WatchQuickFilter.OPEN` (filter controls completed visibility; no "Show completed" toggle in Watch Settings), a single compact current-filter button navigating to `WatchFilterScreen` (`RadioButton` list), shared `WatchOptionListScreen` `RadioButton` sub-screens for all multi-option pickers (Status, Parent, Sort Order, Theme Mode, Tile Layout, Complication Option), dedicated Categories and Reminders sub-screens in the watch editor, native Wear Compose M3 `Slider`s instead of `-`/`+` `ButtonGroup`s, Play Store-style pill-shaped compact task cards (`RoundedCornerShape(28.dp)`, tight padding), `SwipeToReveal`, `Picker`/`DatePicker`/`TimePicker`, visually separated outlined bottom `Settings` `OutlinedButton` with visible label, plain informative bottom sync status text (no card background) on both task list and Watch Settings, interactive damped pull-to-refresh (`WearPullToRefreshBox`, determinate-to-indeterminate `CircularProgressIndicator`, no manual sync button), rotary scroll support, native predictive back (`android:enableOnBackInvokedCallback="true"`), standard default Compose animations (avoid manual `animationSpec` overrides), and 4 Wear OS Tiles (`CompactSummary`, `SplitNextTasks`, `FullPageTaskList` with previous/next paging, and card-less compact `SimpleTaskList` with 4 rows on `227dp` / 3 on `192dp`, no page indicators, leading completion circles, top **Sort & Filter** launching `WidgetConfigActivity` + **+** Add task launching `MainActivity` editor, and bottom `"+N more"` / `"Open"`) with circular-safe margins (`8%` side / `9%` bottom, `12.5%` bottom when paging) and independent per-widget filters/sort orders.
- **Architecture & Testability**:
  - Strictly follow **Unidirectional Data Flow (UDF)**: state flows down via immutable UI state data classes; events flow up via callbacks/`ViewModel` intents.
  - Inject `CoroutineDispatcher`s (no hardcoded `Dispatchers.IO`/`Dispatchers.Main` inside repositories or ViewModels) so unit/Robolectric tests remain deterministic.
  - Attach stable `Modifier.testTag("...")` identifiers to all interactive controls, task items, toggles, dialogs, and navigation targets.

---

## 4. Offline-First Storage, Outbox & CalDAV `VTODO` Invariants

- **Local Source of Truth**: All UI reads observe Room `Flow`s in `:shared:data`. Mutations write inside `database.withTransaction` and enqueue/coalesce records in `PendingMutationEntity`:
  - Repeated local `UPDATE`s coalesce into an existing `PENDING_CREATE` (preserving `CREATE`) or `PENDING_UPDATE`.
  - Deleting an unsynced `PENDING_CREATE` cancels both task and outbox entry.
  - Deleting a synced task hides it from active queries and keeps a `PENDING_DELETE` tombstone with `expectedEtag` for `If-Match` remote deletion.
  - `applyRemoteSyncResult` MUST NOT overwrite tasks currently in `PENDING_CREATE`, `PENDING_UPDATE`, `PENDING_DELETE`, or `CONFLICT`.
  - HTTP `412 Precondition Failed` marks `SyncState.CONFLICT` without silently discarding local edits.
- **Full `VTODO` Round-Trip (`IcsCodec`)**:
  - Preserve `UID`, `SUMMARY`, `DESCRIPTION`, `STATUS`, `COMPLETED`, `PRIORITY` (`0..9`), `DTSTART`, `DUE` (prioritized over `DURATION`; compute `DTSTART + DURATION` if `DUE` absent), `PERCENT-COMPLETE` (`0..100`), `CATEGORIES` (flattened across lines & commas), `RRULE`, `EXDATE`, `RDATE`, `RELATED-TO` (omitted `RELTYPE` defaults to `PARENT` per RFC 5545 §3.8.4.5; ignore self-parent; preserve non-`PARENT` `RELATED-TO`), `VALARM` (`DISPLAY`/`AUDIO`, relative & absolute triggers), `DTSTAMP`, `LAST-MODIFIED`, `SEQUENCE`, and unknown `X-*` properties (name, value, parameters).
  - Throw `IcsParseException` on blank/empty input, unclosed `VCALENDAR`/`VTODO`, or malformed standard date/recurrence properties (including properties `biweekly` demotes to `experimentalProperties` as `RawProperty`). Never re-emit failed standard properties as `X-*`.
  - Ignore `VEVENT`/`VJOURNAL` components cleanly (a `VEVENT`-only `VCALENDAR` returns `emptyList()`).
- **CalDAV Client (`CalDavClient`)**:
  - Configure OkHttp with `followRedirects(false)` and handle `301`/`302`/`307`/`308` manually preserving the HTTP method (`PROPFIND`/`REPORT` must never downgrade to `GET`).
  - Use JDK `DocumentBuilderFactory` with Android Harmony-safe XXE hardening (`isNamespaceAware = true`, `try/catch (UnsupportedOperationException, AbstractMethodError)` around `isXIncludeAware = false` and `isExpandEntityReferences = false`, and `try/catch (ParserConfigurationException, UnsupportedOperationException, AbstractMethodError)` around optional Xerces flags).
  - In `PROPFIND` Depth:1 directory discovery, inspect only `200 OK` `<D:propstat>` blocks, require `<C:calendar/>` in `<D:resourcetype>` (excluding `schedule-inbox`, `schedule-outbox`, and home root), treat omitted `<C:supported-calendar-component-set>` on `<C:calendar/>` as `supportsVTodo = true` (RFC 4791 §5.2.3), exclude `VEVENT`-only collections, include mixed `VEVENT`+`VTODO` collections, and allow empty `VTODO`-capable collections without error.

---

## 5. Third-Party Licensing & Attribution Rules

- **Permissive Licenses ONLY**: Use Apache-2.0, MIT, BSD-2-Clause, BSD-3-Clause, or EPL-1.0 (test-only) libraries.
- **Strictly Forbidden**: Never add GPLv3 / AGPLv3 dependencies (e.g., `ical4android`, `dav4jvm`, `davx5-ose`).
- **Attribution Ledger**: Whenever a library is added or upgraded in `gradle/libs.versions.toml`, update `docs/THIRD_PARTY_NOTICES.md` with its exact coordinate, version, SPDX license, copyright notice, and transitive compile/runtime dependencies.

---

## 6. Testing & Verification Rules

- **No Shortcuts**: Never hardcode test expectations or write stub/facade production logic to pass tests.
- **Robolectric on JDK 25 / SDK 37**: All Android unit-test configurations must set `isIncludeAndroidResources = true` and pass `--add-opens=java.base/jdk.internal.access=ALL-UNNAMED` (plus `java.lang`, `java.util`, `java.io`, `java.net`, `java.security`, `java.text`, `java.awt.font`).
- **Mocked Network & In-Memory Room**: Test `CalDavClient` with `MockWebServer` and `:shared:data` repositories with Robolectric + Room `inMemoryDatabaseBuilder` + an in-memory `CredentialStore` test double.
