# CHANGELOG

## Unreleased

### Improved

- Deleting single history entries.

### Fixed

- History no longer shows a force-stop as a device reboot on Android 15+ (#239).

## 2.2.5

Hotfix release.

### Fixed

- The notification no longer shows the app update time as the time the charger was unplugged.

## 2.2.4

### Improved

- Edge-to-edge support around system bars and camera cutouts on Android 15 and later (#267).
- Diagnostics distinguish reported charging limits from measured battery power.
- CSV now exports the current source, the selected multiplier and corrected current.
- Warning when remaining charge stays frozen.
- Added translations for Danish, Finnish, Indonesian, Korean, Norwegian, Swedish, Thai, Ukrainian, and Vietnamese.

### Fixed

- Detecting charging limit on plugged-in Pixels with GrapheneOS without root or Shizuku.
- The charging status no longer flickers at the device’s charging limit.
- Faulty charge counter could show 0% and trigger alarm too early.

## 2.2.3

### New

- Added prompt for rating the app (only for Google Play installs).

### Improved

- Better detection of charging limits and battery protection on various devices. Thanks to everyone who shared diagnostic reports!
- Charging diagnostics now identify adaptive charging.

### Fixed

- Notifications, Live Updates and widgets now show when the charging target is reached, even if Android still reports charging.

### Development

- Ensure build reproducibility to avoid issues with F-Droid.

## 2.2.2

### Improved

- Native support for popular Shizuku forks.
- App icon is now showing a fuller battery to be less confusing (#244).
- Clearer status for missing component energy readings.
- Support for older CPU power profiles.
- More battery readings on OnePlus devices with compatible Qualcomm fuel gauges.
- Prepared app package for new Google Play Product Requirements (#241).
- Updated 3rd party dependencies to the latest versions.

### Fixed

- Diagnostics could open scrolled to the bottom.
- Component energy detection could get stuck after a timeout.
- Incorrect battery health estimates and false zero readings for remaining charge.

## 2.2.1

### Improved

- Level-based battery colors (can be turned off in Settings) in Current State and widgets (#177).
- OEM-specific data readings.
- Warn when remaining charge looks incorrect (#172).
- Added system discharge prediction to Diagnostics (#203).
- Rewritten triggering auto export to avoid issues on Android 17 (#166).
- Different notification icon for each category (#208).

## 2.2.0

### New

- Privileged access using user-granted ADB permissions (#157).
- Components power monitor and profile readings (#192, #217).

### Improved

- Improve Shizuku and root readings reliability (#197).
- Reading OEM-specific battery data (#204).

### Fixed

- Notification icon support in Android 17+.
- Remaining time display format in expanded notification.

## 2.1.2

This release focuses only on fixing failing F-Droid build. It doesn't add any new features, nor fixes anything. If you're installing from GitHub, there's no need to update from 2.1.1.

## 2.1.1

### Improved

- Notification audio channel change reliability.
- Small UI improvements for alarm settings dialog.
- Added battery power to notification's vital signs and Live Update (#202).
- Enforce showing notification icon on Android 17+.
- Added body to notifications to ensure proper behavior on Xiaomi wearables (#207).

### Fixed

- Support for monochrome system color palette and color contrast fix (#199).
- Multiplier support in full-screen charts (#195).
- Navigation sidebar partially visible in horizontal mode (#209).

## 2.1.0

### New

- Possibility to configure separate alarm settings for each threshold (#181).

### Improved

- Alarms can now have a repeated sound, if specified (#96).
- Configurable audio channel for alarms.

### Fixed

- Dismissing low battery alarm now also works with discharging target alarm.

## 2.0.1

### Improved

- Added full privacy policy as a link to the website.
- Moved FAQ to the website.

### Fixed

- Settings highlights for target alarms (#179).
- Point selection on comparison full-screen charts.
- Default target screen for the history widget is now History.

## 2.0.0

### New

- New UI based on Material Design (#44 and all sub-issues).
- Charts in history view (#62).
- Diagnostics screen for detailed stats, instead of an Advanced tab (#48).
- New, configurable widgets (#8, #16, #17).
- Battery power measurement (#158).

### Improved

- Possibility to change app theme, including true black for AMOLED screens (#55).
- Using system color palette on supported Android versions (#55).
- Redesigned and simplified alarms (#26, #24).
- Searchable settings (#50).
- Accessibility.

### Fixed

- Expandable details for Live Updates (#165).

## 1.7.3

### Improved

- Main notification is now expandable with vital signs details (#129, thanks @LiberiFatali).

## 1.7.2

### Improved

- More reliable voltage reading (#142).

### Fixed

- Notifications opening Alarms instead of Current State (#139, thanks @matiamb).

## 1.7.1

1.7.0 was the last feature-oriented release before version 2.0 (October/November). The next releases will be less frequent and will consist only of bug fixes and small improvements.

### Fixed

- Fixed battery time estimates becoming incorrect after charging or discharging with custom prediction targets enabled.
- Reset potentially corrupted cached long-term discharge estimates after updating.

## 1.7.0

This is the last feature-oriented release before version 2.0 (October/November). The next releases will be less frequent and will consist only of bug fixes and small improvements.  

### New

- Possibility to set charging and discharging targets for time estimations (#72).
- Automated detection of charging limits on supported devices.
- Alarms for charging and discharging limits (#144).

### Improved

- Reorganized settings.
- Show day count for time higher than 24 hours (#71).

### Development

- Release PGP signing.

## 1.6.0

### New

- App backup and restore.
- Alarms backup (#69).
- Existing logs import (#80).
- Scheduled automatic logs export (#34).
- App diagnostics screen (#128).

### Improved

- Ability to append new logs to the existing ones (#83).
- Possibility to only export logs that haven't been exported yet (#79).
- Better handling of DB errors and service restart (#117).

## 1.5.0

### New

- Battery remaining charge display in the main screen, notification and chip (#87).
- Notification's "Vital Signs" content customization.
- Status bar chip content customization with new options (#104).
- Added a FAQ section to the help.

### Improved

- Shizuku permission handling (#105).
- Removed hiding status bar icon settings on modern Androids (#89).

## 1.4.0

### New

- Modernized and simplified battery current measurement (#52).
- Battery current multiplier auto detector.

### Improved

- Reorganized settings.

### Fixed

- Use localized decimal separator in notifications.
- Wrong time formatting on Samsung phones (#95).

### Development

- Refactored project structure.

## 1.3.2

### Development

- Refactored the whole app from Java to Kotlin (#7).
- Refactored unit tests to JUnit and moved them to Gradle.

## 1.3.1

### Improved

- Added timestamp to settings backup export file name.
- More reliable way for running background service to better prevent aggressive optimization (#59).
- Added manufacturer and model to log file name (#81).

### Fixed

- "1 min until drained" prediction while the plugged device stopped charging (#58).
- Low-severity security issues.
- Clearing "Advanced" tab contents on refresh (#57).

### Development

- Updated Gradle and dependencies to the latest versions.
- Replaced deprecated APIs with current ones.
- Refactored live updates to rely only on NotificationCompat.

## 1.3.0

### New

- Added system (Android 13+) language chooser in settings (#56, thanks @Aga-C).
- Added importing and exporting app settings (#51, thanks @Hirdaya-Shrestha).

### Fixed

- Using localized unit strings instead of hardcoded English ones (#63, thanks @Hirdaya-Shrestha).
- Rewritten live updates to use NotificationCompat, to ensure it works well with API 36.
- Turned off force refresh of battery data in OS in the Advanced tab, which could cause issues with some battery drivers.

## 1.2.0

### New

- Added the "Advanced" tab showing battery data accessible by root/Shizuku (#27).

### Improved

- Changed font in icons to narrower, so digits are bigger now (#18).

### Fixed

- The default file name for export now contains the current app name (thanks @Aga-C).
- Long names in setting are now wrapped to the new line (#40, thanks @Aga-C).

### Development

- Removed unused black icon variant.

## 1.1.0

### New

- Added an option to keep logs until they are manually removed (#25, thanks @lrcstars).
- Notification bar icons redesign with new settings (#18).

### Improved

- Chinese translations (thanks @lrcstars).
- Dutch translations (thanks @ltguillaume).
- CSV now exports time with seconds (#19, thanks @lrcstars).

### Fixed

- Fixed the untranslated app name on the launcher (#31, thanks @Aga-C).

### Development

- Rebuilt an icon generation script for new icon types.
- Removed legacy image assets.
- Reordered all localized strings to match order in English (#23).

## 1.0.4

### Improved

- Changed "Good Health" to "Healthy" in notification (#11, thanks @ltguillaume)

### Fixed

- Separated live updates channel from the main notification channel (#10)

## 1.0.3

### Fixed

- Disabled Android dependency metadata in release.

## 1.0.2

### Fixed

- Added missing metadata required for F-Droid release.

## 1.0.1

### Fixed

- Replaced old icon in live updates with the current one.

## 1.0.0

### New

- Added live updates (Android 16+) with a dedicated settings screen.
- Added showing temperature on a notification icon.
- Added support for Android's per-app language chooser.

### Improved

- Rebranded the app from BatteryBot Pro to Battery Monitor.
- Added automated translations for missing strings.
- Human-made Polish translations (thanks @Aga-C).
- Possibility to set custom values for battery alarms (charge levels, temperature).
- Removed unnecessary text from notifications.

### Fixed

- Fixed Android 16 compatibility issues (UI, crash during DND).
- Fixed notification reliability on older Android versions.
- Fixed random timeout crashes.
- Fixed hardcoded strings to use string resources for better localization.

### Development

- Updated target SDK to 37 and upgraded SDK/Gradle toolchain.
- Added release GitHub Action.
- Cleaned up unused resources.
