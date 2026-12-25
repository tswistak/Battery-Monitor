"""Build a pair of production APKs. Run verify.py on the resulting app.apk files."""

import argparse
import concurrent.futures
import json
import os
import re
import shutil
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
COMPILE = Path(__file__).with_name("compile.sh")
# buildserver-trixie used by F-Droid job 19280706338 (linux/amd64).
IMAGE = (
    "registry.gitlab.com/fdroid/fdroidserver@sha256:dee12d536b891127ee984a699ce6542486f652b740f9f8ed56a9fa5b9c8a2bf2"
)
SIGNING = ("RELEASE_STORE_FILE", "RELEASE_STORE_PASSWORD", "RELEASE_KEY_ALIAS", "RELEASE_KEY_PASSWORD")


def checkout(source, revision, patch):
    # AGP embeds the Git revision in the APK. An archive alone loses it. Never copy
    # the original .git/config, ignored gradle.properties, keystores or build outputs.
    subprocess.run(["git", "init", "-q", source], check=True)
    git = ["git", "-C", source]
    subprocess.run([*git, "fetch", "-q", "--depth=1", "--no-tags", ROOT, revision], check=True)
    subprocess.run([*git, "checkout", "-q", "--detach", revision], check=True)
    if patch:
        subprocess.run([*git, "apply", "-"], input=patch, check=True)


def task_report(output, status):
    # Allowlist task names and a few failure categories. Arbitrary Gradle output
    # can include local paths, command arguments or environment values.
    lines = (output / "build.log").read_text(errors="replace").splitlines()
    report = [
        line
        for line in lines
        if re.fullmatch(r"> Task [:\w.-]+(?: [A-Z-]+)?|BUILD (?:FAILED|SUCCESSFUL) in [\dhms .]+", line)
    ]
    if any(line.startswith("Maven Central rate-limited Gradle.") for line in lines):
        report.append("Retried Gradle with the Maven Central mirror after HTTP 429")
        print(f"{output.name}: {report[-1]}", flush=True)
    if status:
        for category in (
            "Could not resolve",
            "Could not download",
            "OutOfMemoryError",
            "Compilation error",
            "Gradle build daemon disappeared",
            "SDK location not found",
            "Cannot connect to the Docker daemon",
        ):
            if any(category in line for line in lines):
                report.append(category)
        report.append(f"Build exit code {status}")
        print("\n".join(report[-10:]), flush=True)
    (output / "tasks.txt").write_text("\n".join(report) + "\n")


def build(profile, options, revision, patch):
    output = options.output / profile
    output.mkdir()
    with tempfile.TemporaryDirectory(prefix=f"battery-{profile}-") as work:
        source = Path(work) / "source"
        checkout(source, revision, patch)
        if profile == "fdroid":
            for name in ("e2e", "website"):
                if (source / name).is_dir():
                    shutil.rmtree(source / name)
        env = {
            k: os.environ[k]
            for k in (
                "PATH",
                "HOME",
                "JAVA_HOME",
                "ANDROID_HOME",
                "ANDROID_SDK_ROOT",
                "LANG",
                "LC_ALL",
                "TZ",
                "TMPDIR",
                "DOCKER_HOST",
            )
            if k in os.environ
        }
        # Both isolated builders receive only this flag, never the runner's environment.
        ci_flags = ["--ci"] if os.environ.get("GITHUB_ACTIONS") == "true" else []
        if profile == "fdroid" and not options.local:
            # Only this disposable checkout and its empty output directory cross
            # the container boundary. No host Gradle home, signing files or env.
            command = [
                "docker",
                "run",
                "--rm",
                "-i",
                "--platform=linux/amd64",
                "-v",
                f"{source}:/source:ro",
                "-v",
                f"{output}:/out",
                IMAGE,
                "bash",
                "-s",
                "--",
                *ci_flags,
                "buildserver",
                "/out",
                options.version,
            ]
        else:
            env["GRADLE_USER_HOME"] = str(Path(work) / "gradle")
            if profile == "github" and options.signed:
                env.update({key: os.environ[key] for key in SIGNING})
            command = ["bash", "-s", "--", *ci_flags, profile, output, options.version]

        print(f"Building {profile} at {revision}", flush=True)
        with (output / "build.log").open("wb") as log:
            result = subprocess.run(
                command, cwd=source, env=env, input=COMPILE.read_bytes(), stdout=log, stderr=subprocess.STDOUT
            )
        task_report(output, result.returncode)
        if result.returncode:
            raise RuntimeError(f"{profile} build failed. See {output / 'build.log'}")
        for name in ("app.apk", "mapping.txt", "configuration.txt", "environment.txt"):
            if not (output / name).stat().st_size:
                raise RuntimeError(f"Empty {profile} output {name}")
        metadata = json.loads((output / "output-metadata.json").read_text())
        (apk,) = metadata["elements"]
        if (
            metadata["variantName"] != "release"
            or apk["versionName"] != options.version
            or apk["versionCode"] != options.code
        ):
            raise RuntimeError(f"Unexpected {profile} release metadata: {apk}")
        print((output / "environment.txt").read_text(), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="new directory outside the source checkout")
    parser.add_argument("--version", help="release tag or release PR version (default from F-Droid)")
    parser.add_argument("--local", action="store_true", help="simulate F-Droid with the local JDK and wrapper")
    parser.add_argument("--signed", action="store_true", help="use RELEASE_* credentials for GitHub only")
    options = parser.parse_args()
    if not options.local and not shutil.which("docker"):
        parser.error("Docker is required for buildserver-trixie. Use --local for a host-only check.")
    if options.signed:
        if options.local:
            parser.error("Signing requires an isolated F-Droid container")
        if not all(os.getenv(key) for key in SIGNING):
            parser.error("Signing requires " + ", ".join(SIGNING))
        if not Path(os.environ["RELEASE_STORE_FILE"]).is_absolute():
            parser.error("Specify an absolute RELEASE_STORE_FILE path")
    metadata = (ROOT / "fdroid-version.properties").read_text()
    if options.version is None:
        names = re.findall(r"^versionName=(.+)$", metadata, re.M)
        if len(names) != 1:
            parser.error("Expected one versionName in fdroid-version.properties")
        options.version = names[0]
    match = re.fullmatch(r"([0-9]+)\.([0-9]+)\.([0-9]+)([-+][0-9A-Za-z.-]+)?", options.version)
    if not match:
        parser.error("Expected X.Y.Z with an optional prerelease or build suffix")
    options.code = int(match[1]) * 1000000 + int(match[2]) * 1000 + int(match[3])
    if not match[4]:
        for key, expected in (("versionName", options.version), ("versionCode", str(options.code))):
            if re.findall(rf"^{key}=(.*)$", metadata, re.M) != [expected]:
                parser.error(f"fdroid-version.properties must specify {key}={expected}")
    git = ["git", "-C", ROOT]
    untracked = subprocess.check_output(
        [
            *git,
            "ls-files",
            "--others",
            "--exclude-standard",
            "--",
            "app/src/main",
            "app/src/release",
            "app/libs",
            "gradle",
            "LICENSES",
        ]
    )
    if untracked:
        parser.error("New build inputs must be tracked before comparing:\n" + untracked.decode(errors="replace"))
    revision = subprocess.check_output([*git, "rev-parse", "HEAD"], text=True).strip()
    patch = subprocess.check_output([*git, "diff", "--binary", "--no-ext-diff", "HEAD"])
    options.output = options.output.resolve()
    options.output.mkdir(parents=True)
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        jobs = [pool.submit(build, profile, options, revision, patch) for profile in ("github", "fdroid")]
        for job in jobs:
            job.result()


if __name__ == "__main__":
    main()
