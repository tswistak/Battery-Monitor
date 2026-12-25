#!/usr/bin/env bash
# Invoked by build.py in a disposable checkout, either on the host or in buildserver-trixie.
set -eo pipefail
ci=false
if [[ ${1:-} == --ci ]]; then
    ci=true
    shift
fi
if [[ $# != 3 || ! $1 =~ ^(github|fdroid|buildserver)$ || ! -d $2 ]]; then
    echo "Use build.py to prepare a disposable release checkout." >&2
    exit 2
fi
profile=$1
out=$2
version=$3
if [[ $profile == buildserver ]]; then
    source /etc/profile.d/bsenv.sh
    export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
    export PATH="$JAVA_HOME/bin:$PATH"
    export GRADLE_USER_HOME=/home/vagrant/.gradle
    cp -R /source /tmp/battery-monitor
    cd /tmp/battery-monitor
fi
set -u
root=$PWD
cat > "$root/environment.gradle" <<'EOF'
gradle.projectsEvaluated {
    println "Build JVM: ${System.getProperty('java.runtime.version')} ${System.getProperty('java.vendor')}"
    println "Build Gradle: ${gradle.gradleVersion}, workers: ${gradle.startParameter.maxWorkerCount}, processors: ${Runtime.runtime.availableProcessors()}"
    println "Build locale: ${Locale.default}, timezone: ${TimeZone.default.ID}"
}
EOF
args=(--no-daemon --no-build-cache --no-configuration-cache --no-watch-fs --rerun-tasks -Pkotlin.incremental=false -I "$root/environment.gradle")
if [[ $profile == github ]]; then
    export CI_VERSION_NAME="$version"
    gradle=("$root/gradlew" --max-workers=2 '-Dorg.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=1g')
    tasks=(clean :app:assembleRelease)
else
    # F-Droid consumes numeric tags only. Stable builds must read both values from the file.
    if [[ $version == *[-+]* ]]; then export CI_VERSION_NAME="$version"; fi
    printf '%s\n' 'org.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=768m' 'kotlin.daemon.jvmargs=-Xmx3g' > gradle.properties
    sed 's/maven-central.storage-download.googleapis.com/repo.maven.apache.org/' build.gradle > build.gradle.tmp
    mv build.gradle.tmp build.gradle
    gradle=("$root/gradlew")
    if [[ $profile == buildserver ]]; then
        rm -f gradle/wrapper/gradle-wrapper.jar
        gradle=(/usr/local/bin/gradlew-fdroid)
    fi
    cd app
    tasks=(assembleRelease)
fi

{
    echo "Profile: $profile, version: $version, revision: $(git rev-parse HEAD)"
    uname -sm
    echo "Command: ${gradle[*]} ${args[*]} ${tasks[*]}"
    if [[ $profile != github ]]; then cat ../gradle.properties; fi
    grep -E "classpath '.*:(gradle|kotlin-gradle-plugin):" "$root/build.gradle"
} > "$out/environment.txt"
if [[ $ci == true ]]; then
    gradle=(bash "$root/.github/scripts/gradle.sh" -- "${gradle[@]}")
fi
"${gradle[@]}" "${args[@]}" "${tasks[@]}" </dev/null | tee "$root/gradle.log"
grep -E '^Build (JVM|Gradle|locale):|^BUILD SUCCESSFUL' "$root/gradle.log" >> "$out/environment.txt"
cd "$root/app/build/outputs"
cp apk/release/*.apk "$out/app.apk"
cp apk/release/output-metadata.json "$out/"
cp mapping/release/{mapping,configuration}.txt "$out/"
grep -E '^# (compiler_version|pg_map_id):' "$out/mapping.txt" >> "$out/environment.txt"
