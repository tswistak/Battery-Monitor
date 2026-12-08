# Contributing

Thanks for your interest in contributing.

To keep incoming work reviewable and aligned with the project direction, please follow these rules:

- Raise an issue before starting work on a bug or feature request. The only exceptions are obvious critical bugs that need an immediate action and translations.
- Only issues labeled `open for contribution` can be developed by anyone. If an issue does not have that label, do not start work on it. I don't assign anyone to issues unless I want to work on a specific task.
- One issue per pull request.
- LLM-generated code is allowed, BUT you are expected to review the code carefully and test all changes manually before submitting them.
- Do not add Claude, Codex, or any other agent as a co-author. You are fully responsible for every line of code you submit.
- `good first issue` doesn't mean that anyone here will teach you how to do Android development. It's a good first issue for newcomers to the project, not for people who have no idea about programming. Project uses straightforward Android configuration taught in every Android tutorial.

Following these rules makes triage, review, and maintenance much easier.

## Formatting in your editor

Format one Kotlin or Java file with the same Spotless rules CI uses.

```sh
./gradlew -p tools/code-quality spotlessApply "-PspotlessIdeHook=/absolute/path/to/File.kt"
```

In Android Studio, use **Gradle > Link Gradle Project** to attach `tools/code-quality/build.gradle` separately with JDK 21. If [Spotless Daemon](https://plugins.jetbrains.com/plugin/29287-spotless-daemon) recognizes the linked build, enable **Settings > Tools > Actions on Save > Reformat code** and select **Whole file**.

If your IDE offers [File Watchers](https://www.jetbrains.com/help/idea/using-file-watchers.html), add one under **Settings > Tools > File Watchers** for each of Kotlin and Java.

| Field                   | Value                                                                                    |
|-------------------------|------------------------------------------------------------------------------------------|
| Program                 | `$ProjectFileDir$/gradlew` on macOS and Linux, `$ProjectFileDir$/gradlew.bat` on Windows |
| Arguments               | `-p tools/code-quality spotlessApply "-PspotlessIdeHook=$FilePath$"`                     |
| Working directory       | `$ProjectFileDir$`                                                                       |
| Output paths to refresh | `$FilePath$`                                                                             |

Use JDK 21. Disable **Auto-save edited files**, **Trigger on external changes**, **Create output file from stdout**, and built-in formatting and import optimization for those file types. If neither integration is available, use the command above.

See the [E2E guide](E2E.md#formatting-and-linting) for Biome and the [profiling guide](profiling.md#python-formatting-and-linting) for Ruff.

## Detekt

Fix new findings at their source. To update a baseline after a rule or source change, format the sources, review the Detekt reports, run `./gradlew -p tools/code-quality detektBaseline`, and review the XML diff.

For optional type-aware analysis of the debug app, run both commands from the repository root.

```sh
./gradlew -I tools/code-quality/detekt/android-classpath.init.gradle :app:exportDetektDebugClasspath
./gradlew -p tools/code-quality detektAndroidDebug
```

Use `detektBaselineAndroidDebug` to update the debug baseline separately.
