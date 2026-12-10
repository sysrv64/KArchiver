## Summary

-

## Linked issue

Closes #

## Changes

- App (Kotlin / Compose):
- Rust core:
- Tests / CI / docs:

## Testing

- [ ] `./gradlew :app:testDebugUnitTest :app:assembleDebugAndroidTest -x cargoBuild`
- [ ] `python3 tests/test_icons.py && python3 -m unittest discover -s tests -p "test_*.py" -v`
- [ ] `cd rust && cargo test --locked -- --skip benchmark_all_core_formats`
- [ ] Verified APK / AndroidTest on a device or emulator

Commands and results:

```text

```

## Impact

- [ ] Touches archive write paths (add, rename, delete, extract)
- [ ] Touches file deletion, copy, move, or Undo/Redo
- [ ] Touches storage access (SAF, elevation, ChromeOS user 10)
- [ ] Touches CI, signing, or release attestation
- [ ] UI / localization only, no behavior change
- [ ] User-visible change (update [Wiki](https://github.com/sysrv64/KArchiver/wiki) if needed)

## Checklist

- [ ] Diff is scoped to the stated change
- [ ] No hardcoded local paths, private IPs, keystores, or tokens
- [ ] All EN / RU / ZH string resources are in sync (`tests/test_localization.py`)
- [ ] Release signing configuration and existing secrets were left untouched
