"""Exercise the build boundary without Docker, Gradle or application compilation."""

import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import build


class BuildTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory(prefix="release test ")
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.metadata = self.root / "fdroid-version.properties"
        self.metadata.write_text("versionName=1.2.3\nversionCode=1002003\n")
        self.output = self.root / "independent builds"
        self.calls = {}

    def run_build(self, *args):
        with (
            patch.object(build, "ROOT", self.root),
            patch.object(sys, "argv", ["build.py", str(self.output), *args]),
            patch("build.shutil.which", return_value="/usr/bin/docker"),
            patch("build.subprocess.check_output", side_effect=[b"", b"revision", b""]),
            patch("build.checkout"),
            patch("build.subprocess.run", side_effect=self.compile),
            contextlib.redirect_stdout(io.StringIO()),
        ):
            build.main()

    def compile(self, command, **kwargs):
        profile = Path(kwargs["stdout"].name).parent.name
        self.calls[profile] = (command, kwargs["env"], kwargs["cwd"])
        out = self.output / profile
        for name in ("app.apk", "mapping.txt", "configuration.txt", "environment.txt"):
            (out / name).write_text("fixture")
        metadata = {"variantName": "release", "elements": [{"versionCode": 1002003, "versionName": command[-1]}]}
        (out / "output-metadata.json").write_text(json.dumps(metadata))
        return subprocess.CompletedProcess(command, 0)

    def test_signed_build_isolates_credentials(self):
        credentials = {key: "synthetic-secret" for key in build.SIGNING}
        credentials["RELEASE_STORE_FILE"] = str(self.root / "key")
        with patch.dict(os.environ, credentials, GITHUB_ACTIONS="true"):
            self.run_build("--signed", "--version", "1.2.3")
        host_command, host, checkout = self.calls["github"]
        command, container, second_checkout = self.calls["fdroid"]
        self.assertIn("--ci", host_command)
        self.assertIn("--ci", command)
        self.assertNotEqual(checkout, second_checkout)
        self.assertEqual(host["RELEASE_STORE_FILE"], credentials["RELEASE_STORE_FILE"])
        self.assertFalse(set(container).intersection(credentials))
        self.assertNotIn("synthetic-secret", str(command))
        self.assertNotIn(credentials["RELEASE_STORE_FILE"], str(command))
        self.assertNotIn(host["GRADLE_USER_HOME"], str(command))

    def test_prerelease_uses_same_tag_in_both_builds(self):
        with patch.dict(os.environ, GITHUB_ACTIONS="false"):
            self.run_build("--local", "--version", "1.2.3-beta.1")
        self.assertEqual(len(self.calls), 2)
        self.assertEqual(len({env["GRADLE_USER_HOME"] for _, env, _ in self.calls.values()}), 2)
        for command, env, _ in self.calls.values():
            self.assertNotIn("--ci", command)
            self.assertEqual(command[-1], "1.2.3-beta.1")
            self.assertFalse(set(env).intersection(build.SIGNING))

    def test_stable_release_rejects_stale_metadata(self):
        for version in ("1.2.4", "1.2.3"):
            with self.subTest(version=version), contextlib.redirect_stderr(io.StringIO()):
                self.metadata.write_text("versionName=1.2.3\nversionCode=1002004\n")
                with self.assertRaises(SystemExit) as failure:
                    self.run_build("--version", version)
                self.assertEqual(failure.exception.code, 2)
                self.assertFalse(self.calls)

    def test_report_does_not_export_raw_log(self):
        (self.root / "build.log").write_text(
            "Maven Central rate-limited Gradle. private-data\n"
            "> Task :app:packageRelease FAILED\nCould not resolve private-data\n"
        )
        with contextlib.redirect_stdout(io.StringIO()):
            build.task_report(self.root, 1)
        report = (self.root / "tasks.txt").read_text()
        self.assertIn("429", report)
        self.assertIn("packageRelease FAILED", report)
        self.assertNotIn("private-data", report)
