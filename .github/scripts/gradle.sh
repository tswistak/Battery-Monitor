#!/usr/bin/env bash
set -euo pipefail

# Use the standard CI limits, or accept an existing Gradle command after --.
if [[ ${1:-} == -- ]]; then
    shift
else
    set -- ./gradlew --no-daemon --max-workers=2 '-Dorg.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=1g' \
        "-Dorg.gradle.java.home=$JAVA_HOME" "$@"
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
if "$@" 2>&1 | tee "$work/gradle.log"; then
    exit 0
else
    status=$?
fi

# Match the status immediately after the failing request, even with multiple repositories.
if ! grep -EA1 "Could not (GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/" "$work/gradle.log" |
    grep -F 'Received status code 429 from server:' >/dev/null; then
    exit "$status"
fi

echo 'Maven Central rate-limited Gradle. Retrying once with the Google Cloud mirror.'
# Keep the mirror out of the application's scanned Gradle files and shared Gradle homes.
cat > "$work/mirror.init.gradle" <<'GRADLE'
def mirrorCentral = { repositories ->
    repositories.withType(MavenArtifactRepository).all { repo ->
        if (repo.url?.host == 'repo.maven.apache.org') {
            repo.url = 'https://maven-central.storage-download.googleapis.com/maven2/'
        }
    }
}
gradle.beforeSettings { settings ->
    mirrorCentral(settings.buildscript.repositories)
    mirrorCentral(settings.pluginManagement.repositories)
    mirrorCentral(settings.dependencyResolutionManagement.repositories)
}
gradle.beforeProject { project ->
    mirrorCentral(project.buildscript.repositories)
    mirrorCentral(project.repositories)
}
GRADLE
"$@" --init-script "$work/mirror.init.gradle"
