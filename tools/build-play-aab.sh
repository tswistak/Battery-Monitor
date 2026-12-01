#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 || ! ${1:-} =~ ^[0-9]+\.[0-9]+\.[0-9]+([-+][0-9A-Za-z.-]+)?$ ]]; then
    printf 'Usage: %s <release-tag> (e.g. 2.1.1)\n' "$0" >&2
    exit 2
fi

tag="$1"
repo=$(cd -- "$(dirname -- "$0")/.." && pwd)
if ! tag_object=$(git -C "$repo" show-ref --verify --hash "refs/tags/$tag" 2>/dev/null); then
    printf 'Local release tag not found: %s\n' "$tag" >&2
    exit 1
fi

export JAVA_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"

build_dir=$(mktemp -d "${TMPDIR:-/tmp}/battery-monitor-aab.XXXXXX")
staged_aab=
trap 'rm -rf -- "$build_dir"; if [[ -n "$staged_aab" ]]; then rm -f -- "$staged_aab"; fi' EXIT

git -C "$repo" archive "$tag_object" | tar -xf - -C "$build_dir"
(
    cd -- "$build_dir"
    ./gradlew --no-daemon --max-workers=2 \
        '-Dorg.gradle.jvmargs=-Xmx4g -XX:MaxMetaspaceSize=1g' \
        "-PciVersionName=$tag" :app:bundleRelease
)

bundle="$build_dir/app/build/outputs/bundle/release/app-release.aab"
if ! verification=$("$JAVA_HOME/bin/jarsigner" -J-Duser.language=en -verify "$bundle") ||
    ! grep -Fxq 'jar verified.' <<< "$verification" ||
    grep -Fq 'unsigned entries' <<< "$verification"; then
    printf '%s\nRelease bundle signature verification failed. Check your Gradle release signing settings.\n' "$verification" >&2
    exit 1
fi

output="$repo/.local/battery-monitor-$tag.aab"
mkdir -p -- "$repo/.local"
if [[ -L "$output" || ( -e "$output" && ! -f "$output" ) ]]; then
    printf 'Output path is not a regular file: %s\n' "$output" >&2
    exit 1
fi
staged_aab=$(mktemp "$repo/.local/.aab.XXXXXX")
cp -- "$bundle" "$staged_aab"
mv -f -- "$staged_aab" "$output"
printf 'Signed AAB saved to %s\n' "$output"
