#!/usr/bin/env bash
set -euo pipefail

launcher="$(cd "$(dirname "$0")" && pwd)/gradle.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
export JAVA_HOME="$work/java home" TMPDIR="$work/temp dir"
mkdir "$TMPDIR"

cat > gradlew <<'SH'
#!/usr/bin/env bash
set -eu
echo run >> calls
if [[ ! -e first ]]; then
    printf '%s\n' "$@" > first
    cat failure >&2
    exit "$initial"
fi
[[ ${@: -2:1} == --init-script && -s ${!#} ]]
printf '%s\n' "${@:1:$#-2}" | diff first -
cat failure >&2
exit "$retry"
SH
chmod +x gradlew

check_gradle() {
    # Expected attempts, expected exit, first exit, retry exit, Gradle log, command arguments.
    local attempts=$1 expected=$2 status=0
    export initial=$3 retry=$4
    echo "$5" > failure
    shift 5
    rm -f first calls
    bash "$launcher" "$@" > output 2>&1 || status=$?
    if [[ $status != "$expected" || $(wc -l < calls) -ne $attempts || -n $(ls -A "$TMPDIR") ]]; then
        cat output >&2
        echo "Expected $attempts attempt(s) and exit $expected, got exit $status" >&2
        exit 1
    fi
}

central="Could not GET 'https://repo.maven.apache.org/maven2/org/robolectric/sdk.jar'.
    > Received status code 429 from server: Too Many Requests"
plugin="Could not HEAD 'https://repo.maven.apache.org/maven2/dev/detekt/dev.detekt.gradle.plugin/2.0.0-alpha.8/dev.detekt.gradle.plugin-2.0.0-alpha.8.pom'.
    > Received status code 429 from server: Too Many Requests"
check_gradle 1 0 0 1 "$central" :app:assembleDebug
check_gradle 1 17 17 0 'Detekt failed' detekt
check_gradle 1 17 17 0 "${central/429/500}" :app:lintDebug
check_gradle 1 17 17 0 "${central/repo.maven.apache.org/other.example}" :app:bundleRelease
check_gradle 1 17 17 0 "${central/429/404}
${central/repo.maven.apache.org/other.example}" :app:assembleDebug
check_gradle 2 0 17 0 "$central" :app:testDebugUnitTest
grep -Fxq -- "-Dorg.gradle.java.home=$JAVA_HOME" first
check_gradle 2 23 17 23 "$plugin" --continue -p tools/code-quality spotlessCheck detekt
check_gradle 2 0 17 0 "$central" -- "$work/gradlew" -I "release settings.gradle" assembleRelease
printf '%s\n' -I "release settings.gradle" assembleRelease | diff first -
