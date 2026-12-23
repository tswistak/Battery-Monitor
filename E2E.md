# E2E execution guide

Run these commands from the repository root. E2E execution is separate from the ordinary instrumented suite.

## Requirements and emulator setup

Use JDK 21, `unzip`, the Android SDK command-line tools, and Node.js and npm versions that satisfy `engines` in [e2e/package.json](e2e/package.json). Set `ANDROID_HOME` and put `platform-tools`, `emulator` and the command-line tools' `bin` directory on `PATH`. The commands below install the compilation platform and a full AOSP API 35 emulator. Accept SDK licenses with `sdkmanager --licenses`.

On Linux with an Intel or AMD processor, or on an Intel Mac, run these commands.

```sh
sdkmanager "platform-tools" "emulator" "platforms;android-37.2" "build-tools;37.0.0" "system-images;android-35;default;x86_64"
avdmanager create avd --name battery-monitor-tests --package "system-images;android-35;default;x86_64" --device pixel_2
emulator -avd battery-monitor-tests -memory 4096 -cores 2 -wipe-data -no-snapshot -no-boot-anim -noaudio
```

Keep the emulator running and use a second terminal for tests. On Apple Silicon, replace `x86_64` with `arm64-v8a` in both commands. Linux requires working KVM acceleration and access to `/dev/kvm`. Use English (United States) for stable application and DocumentsUI labels. Select one emulator with `ANDROID_SERIAL` if other devices are connected.

Use the full AOSP (`default`) image to avoid unrelated Google background applications. ATD images remove SystemUI, Settings and launcher components needed by these workflows.

**E2E wipes application data and changes emulator battery state. Use a dedicated test emulator, never your personal installation.** Physical devices are rejected. The suite also sets the emulator timezone to Europe/Warsaw for historical CSV timestamps and locks portrait rotation.

## Run E2E

```sh
npm ci --prefix e2e
E2E_ALLOW_WIPE=true npm run e2e --prefix e2e
```

`npm ci` installs Appium, WebdriverIO and the Android UiAutomator2 driver. WebdriverIO starts the local Appium server automatically. You don't need a global Appium installation.

To run one scenario, use WebdriverIO's standard spec selection:

```sh
E2E_ALLOW_WIPE=true npm run e2e --prefix e2e -- --spec ./specs/released-upgrade-running.e2e.ts
```

Add `--logLevel debug` for detailed runner output. Each scenario is a separate TypeScript file under `e2e/specs/`, with its steps and expected results in the test itself.

The E2E command prepares the pinned APK inputs and disposable signing, then runs Gradle against the current checkout before WebdriverIO starts the tests. Each run builds the latest application and helper APKs automatically. Generated APKs remain under `app/build/`, `e2e/helper/build/` and `e2e/build/`. `E2E_ALLOW_WIPE=true` explicitly acknowledges the destructive test setup.

The test build retains the released application ID, `codes.swistak.batterymonitor`, rather than the normal `.debug` suffix. It uses the disposable signing identity and increases the configured version code by one for an ordered upgrade. No production signing secret is required. Re-signing changes the historical APK's signing envelope; the harness verifies that its actual non-signature payload remains unchanged, then checks both APKs' IDs, signatures, version ordering and legacy manifest/provider contracts.

To supply a local original APK:

```sh
HISTORICAL_APK=/absolute/path/battery-monitor-1.7.3.apk E2E_ALLOW_WIPE=true npm run e2e --prefix e2e
```

Its SHA-256 and size must match `e2e/fixtures.json`. Use `npm run prepare:apks --prefix e2e` to diagnose download/signing/build preparation separately. SDK Build Tools must include `aapt2` and `apksigner`.

## Obfuscated release and 2.2.1 upgrades

The [Quality checks workflow](.github/workflows/pr-checks.yml) runs the full E2E suite twice in parallel whenever Android checks apply. Both runs must pass. If one fails, the other continues and uploads its own diagnostics.

| CI check                        | Upgrade baseline           | API 35 image                   | Report artifact       |
|---------------------------------|----------------------------|--------------------------------|-----------------------|
| Critical E2E regression tests   | 1.7.3 → debug              | AOSP                           | `e2e-test-reports`    |
| R8 release E2E regression tests | 2.2.1 → obfuscated release | Google APIs without Play Store | `e2e-test-reports-r8` |

Each job prepares its own APKs with a disposable signing key. The release job sets `E2E_RELEASE=true` for both preparation and WebdriverIO. Its report includes `r8.json` and the results of both running and stopped upgrades.

The default run tests the debug build and the 1.7.3 migration. Set `E2E_RELEASE=true` to run the same suite against the non-debuggable release build. This mode pins [2.2.1](https://github.com/tswistak/Battery-Monitor/releases/tag/2.2.1) as the last release before the R8 compliance changes. Both modes use the original 1.7.3 backup files for import tests.

Use a disposable emulator with `su` available to the shell, such as the API 35 Google APIs image without Play Store. Release tests use the installed app's UID to read preferences and SQLite files and to stop the owner process in the recovery test. They never enable debugging on the app. Set `ANDROID_SERIAL` to the emulator's serial.

```sh
# Full release suite
E2E_RELEASE=true E2E_ALLOW_WIPE=true npm run e2e --prefix e2e

# Only the running and explicitly stopped upgrades
E2E_RELEASE=true E2E_ALLOW_WIPE=true npm run e2e --prefix e2e -- \
  --spec ./specs/released-upgrade-running.e2e.ts \
  --spec ./specs/released-upgrade-stopped.e2e.ts
```

For offline use, point `HISTORICAL_APK` at the original 2.2.1 APK. Preparation verifies its pinned size and SHA-256 in `e2e/prepare.ts`, re-signs it and builds the release APK and bundle with the disposable E2E key. These build outputs are for testing only. Preparation checks that R8 enabled shrinking, optimization and obfuscation and that all APK DEX checksums match the bundle's `r8.json`. The report directory contains a copy of that metadata.

Each upgrade completes onboarding in 2.2.1 and seeds data through that release's own code. The tests replace the APK in place, observe history before launching the updated activity and verify widgets, retained data and changelog acknowledgement. They also parcel a settings order item in 2.2.1 and restore it using the updated app's class loader. For other scenarios the helper carries an uninstalled debug APK from the same checkout so fixture setup can use original constructor names and settings definitions. App actions and verification run against the installed release.

## Formatting and linting

Run `npm ci --prefix e2e` to install Biome. It checks E2E TypeScript, JavaScript, and JSON. Fixtures, their manifest, the lockfile, and generated files are excluded.

| Command from the repository root    | Action                                                    |
|-------------------------------------|-----------------------------------------------------------|
| `npm run format --prefix e2e`       | Format maintained files.                                  |
| `npm run format:check --prefix e2e` | Check formatting.                                         |
| `npm run lint --prefix e2e`         | Run the linter.                                           |
| `npm run lint:fix --prefix e2e`     | Apply safe lint fixes.                                    |
| `npm run check --prefix e2e`        | Check formatting, lint and imports.                       |
| `npm run check:fix --prefix e2e`    | Format files, organize imports and apply safe lint fixes. |
| `npm run check:ci --prefix e2e`     | Run CI checks without writing files and fail on warnings. |

From `e2e/`, run `npm exec -- biome format --write <file>` to format one file. CI also runs type checking and preparation tests. Check the Android helper with `./gradlew -Pe2e :e2eHelper:lintDebug`.

File-specific exceptions cover Mocha callbacks, literal `dumpsys` spacing, validated ADB and seeded-row assertions, and the imported-alarm selector's `JSON.stringify` fragment.

In JetBrains IDEs, use the official Biome plugin with `e2e/node_modules/.bin/biome`. Enable format on save. Safe fixes and import sorting are optional save actions. [Biome editor setup](https://biomejs.dev/configuration/editors/#intellij)

## Fixture inputs

The five immutable backup fixtures under `e2e/fixtures/historical-1.7.3/` were captured from the actual 1.7.3 exporters. Their provenance manifest pins the source APK and each file's SHA-256. Changed or missing bytes fail the normal suite. Never regenerate historical fixtures with the current exporter.

## Reports and troubleshooting

Reports are collected under `e2e/build/reports/`: WebdriverIO JUnit XML in `junit/`, JSON reports in `json/`, Appium server logs in `appium/`, and failure screenshots, UI XML, logcat and package information in `diagnostics/`. Inspect the failing assertion and its accompanying diagnostics. APK preparation records metadata in `e2e/build/apks.json`, build output in `e2e/build/reports/preparation-build.txt` and build duration in the console output. CI uploads the metadata with the reports.

Missing prerequisites, failed assertions and empty test runs return a nonzero exit code. Type-check the TypeScript code and test preparation logic without an emulator:

```sh
npm run typecheck --prefix e2e
npm run test:preparation --prefix e2e
```

For signature/version failures, inspect APK metadata first. The default E2E command prepares signing and builds with `-Pe2e` automatically; an ordinary debug APK has a different package ID. Never work around a failed upgrade by clearing data or uninstalling between versions, or by supplying production signing secrets.

If a low-memory Gradle build repeatedly stalls in garbage collection, use `--max-workers=2 '-Dorg.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=1g'`. The E2E builder and Android CI APK build steps use these limits.

JVM reports live under `app/build/reports/tests/` and `app/build/test-results/`; native AndroidJUnitRunner reports live under `app/build/reports/androidTests/` and `app/build/outputs/androidTest-results/`. See [README test commands](README.md#tests) for those suites.
