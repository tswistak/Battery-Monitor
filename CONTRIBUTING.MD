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

From the repository root, format one Kotlin or Java file with the same Spotless rules CI uses.

```sh
./gradlew -p tools/code-quality spotlessApply "-PspotlessIdeHook=/absolute/path/to/File.kt"
```

For format-on-save in Android Studio, install the [File Watchers plugin](https://plugins.jetbrains.com/plugin/7177-file-watchers). Under **Settings > Tools > File Watchers**, add a **Custom** watcher for each file type (**Kotlin** and **Java**).

| Field                   | Value                                                                                    |
|-------------------------|------------------------------------------------------------------------------------------|
| Program                 | `$ProjectFileDir$/gradlew` on macOS and Linux, `$ProjectFileDir$/gradlew.bat` on Windows |
| Arguments               | `-p tools/code-quality spotlessApply "-PspotlessIdeHook=$FilePath$"`                     |
| Working directory       | `$ProjectFileDir$`                                                                       |
| Output paths to refresh | `$FilePath$`                                                                             |
| Environment variables   | `JAVA_HOME` pointing to your JDK 21 installation                                         |

In **Advanced Options**, clear **Auto-save edited files to trigger the watcher**, **Trigger the watcher on external changes**, and **Create output file from stdout**.

Under **Tools > Actions on Save**, exclude Kotlin and Java from **Reformat code**. Exclude XML as well to preserve Detekt baseline IDs.

See the [E2E guide](E2E.md#formatting-and-linting) for Biome and the [profiling guide](profiling.md#python-formatting-and-linting) for Ruff.

## Detekt

To see Detekt findings on save in Android Studio, use the **Battery Monitor** project inspection profile and update the **Kotlin** watcher above. Keep the Java watcher unchanged.

- Set **Arguments** to `-p tools/code-quality spotlessApply "-PspotlessIdeHook=$FilePath$" detektIde --rerun --console=plain --continue`.
- Add an **Output filter** named `Detekt` with the expression `[ewi]: .*:$LINE$:$COLUMN$ $MESSAGE$`.

The watcher formats the saved file first, then checks it with the same Detekt configuration, Compose rules and source group baseline as CI. **File Watcher Problems** shows findings in the editor. The profile disables Kotlin destructuring suggestions that can exceed Detekt’s entry limit or introduce syntax the pinned ktlint version rejects.

Run `./gradlew --continue -p tools/code-quality spotlessCheck detekt` for the full CI check, including files you haven't edited.

Fix new findings at their source. To update a baseline after a rule or source change, format the sources, review the Detekt reports, run `./gradlew -p tools/code-quality detektBaseline`, and review the XML diff.

For optional type-aware analysis of the debug app, run both commands from the repository root.

```sh
./gradlew -I tools/code-quality/detekt/android-classpath.init.gradle :app:exportDetektDebugClasspath
./gradlew -p tools/code-quality detektAndroidDebug
```

Use `detektBaselineAndroidDebug` to update the debug baseline separately.
