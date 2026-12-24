# KArchiver Test Mode

Test Mode runs the complete KArchiver app with additional developer controls. Use a disposable device or emulator when testing file operations. The browser, shared storage permissions, archive operations, elevation settings and Live task controls are real.

## Build

From the repository root with the regular Android and native build prerequisites installed, run

```sh
./gradlew :app:assembleDebug -Pkarchiver.testMode=true
./gradlew :app:testDebugUnitTest -Pkarchiver.testMode=true --tests '*ProcessSimulationTest' --tests '*FixturesTest'
```

Install **KArchiver Test** (`com.kerneldroid.karchiver.testmode`). It has its own preferences, databases, app storage and provider authorities. Complete the regular onboarding, then open **Test Mode** at the top of the navigation drawer. The first launch enables all drawer destinations. Reorder or remove them normally. **Restore hidden tabs** adds missing destinations without sorting existing ones.

## Files

Choose a list size of 12, 100 or 500. Optional switches add a copy of the installed base APK and record sample visits and Trash entries. With both switches enabled, allow room for two APK copies. Choose **Create and open samples** to start a fresh session. The browser opens the generated folder. Reopen the panel for shortcuts to the current folder, grid and list views, archives and library screens.

| Check | Procedure |
| --- | --- |
| Browser | Open Empty, Long list and the nested path under Documents. Try pull details, quick filters, multi-selection and sorting. Toggle hidden files to reveal `.hidden.txt`. |
| Copy and move | Copy or cut `duplicate.txt` from Copy from into Paste here. Check the confirmation, conflict options, clipboard dock and cancellation. |
| Glimpse | Inspect the PNG, SVG, silent test video and optional APK. With library seeding enabled, compare Files, Recents, Visited and Trash. Toggle Glimpse and confirm that video and PNG previews remain available. |
| Sift | Search for `content:karchiver-fixture-739` with archive search enabled. Compare the nested text file and the entry inside Sample.zip. |
| Archives | Preview Sample.zip and Damaged.zip. Extract a generated archive to Output. Only use disposable copies for Molt because it permanently shrinks the input. |

Each session uses a unique directory under the test app’s external files directory. Existing folders are never reset. Recents scans the latest sample tree until you switch off **Recents · samples only** or restart the app. Other screens retain their ordinary data sources. The optional library switch passes only copies to the real Trash repository. Empty those test entries individually before uninstalling if needed. Shared-volume Trash files can outlive the installation.

## Appearance and components

Change the text scale (system, 1.3, 1.6, 2.0) and RTL direction for the main Compose interface. **Restore system scale and direction** clears these session overrides. Theme, animations, shape and icon preferences use the actual test app settings and persist. Separate activities use their own Android configuration.

Use **Components** to exercise the production folder-creation and batch-rename dialogs without writing files. Try the existing folder name Documents. Step through verification progress, password request, wrong password, damaged and valid archive states. Use dummy text. Bridge previews cover a fit, a 4096-byte shortfall and a stale estimate. Cycle through disabled scope, missing path, permission, wrong-type and I/O errors. Open Elevation goes to the real settings page. The scope switch is visible when an elevation backend is enabled.

## Backend

**Run backend checks** creates fresh archives under the private cache, runs the production ZIP listing, integrity check, archive content search, deep text search and two Molt inspections, then removes the temporary test directory. The checks use no user archive and perform no destructive extraction. Each result is reported independently. A missing native implementation can fail a check. The component previews use controlled inputs and do not count as backend checks.

## Processes

Open **Processes** in the drawer. Tap **Test Mode** in the toolbar to configure the queue. Opening the controls freezes the simulated clock. Simulated jobs never enter the archive service. Switch to **Live** to see and control actual tasks separately.

| Control | Behavior |
| --- | --- |
| Scenario | MIXED shows every status, including an indeterminate progress bar. QUEUE starts pending jobs. FAILURE shows ENOSPC. EMPTY displays the normal empty state. |
| Tasks | Cycle through 7, 25 and 100 rows. Changing the count or scenario rebuilds the list. |
| Tick | Choose 500 ms, 100 ms or manual stepping. Each running job advances by 1 MiB per tick once its size is known. |
| Actions | Advance one tick, inject EIO, requeue paused tasks or reset the scenario. The regular row controls pause, cancel and remove simulated tasks. |
| Bridge | Tap to alternate between 64 and 65 MiB of available space. The production planner budgets a 64 MiB file plus 4096 bytes of metadata. Expect NO_FIT then PRIMARY. |

The screen uses the production task ordering, concurrency limit and Compose rows. Progress and failures are synthetic. The Bridge check performs no filesystem operations. Recreating the screen rebuilds its queue.

## Packaging

The flag defaults to false. Ordinary debug builds and every release use the live entry point. Only flagged debug builds compile the dashboard, fixtures, simulator and their resources. Unit fixtures belong to the flagged debug test source set. To check packaging, inspect the debug APK for `ProcessSimulation` and `lab_probe` with Android Studio APK Analyzer, then rebuild without the flag and verify both are absent.
