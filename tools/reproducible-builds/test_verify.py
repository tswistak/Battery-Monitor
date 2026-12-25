"""CLI regression tests. Signed fixtures use a temporary key, aapt2 and apksigner."""

import os
import subprocess
import sys
import tempfile
import unittest
import zipfile
import zlib
from pathlib import Path

VERIFY = Path(__file__).with_name("verify.py")
PROFILE = "assets/dexopt/baseline.prof"


def write_apk(path, contents, year=2025):
    with zipfile.ZipFile(path, "w") as archive:
        for name, data in contents.items():
            info = zipfile.ZipInfo(name, (year, 1, 1, 0, 0, 0))
            archive.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED)


def compare(*args, **env):
    return subprocess.run(
        [sys.executable, VERIFY, *args],
        env={**os.environ, **env},
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        timeout=30,
    )


class UnsignedTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="repro test ")
        self.addCleanup(temp.cleanup)
        self.first = Path(temp.name) / "first app.apk"
        self.second = Path(temp.name) / "second app.apk"
        self.contents = {
            "AndroidManifest.xml": b"fixture",
            "resources.arsc": b"resources",
            "classes.dex": b'dex\n038\0~~R8{"version":"9.5.29","pg-map-id":"test-id"}\0',
            PROFILE: b"profile",
        }
        write_apk(self.first, self.contents)

    def test_identical(self):
        write_apk(self.second, self.contents)
        result = compare(self.first, self.second)
        self.assertEqual(result.returncode, 0, result.stdout)

    def test_changed_entries(self):
        for name in ("classes.dex", "resources.arsc", PROFILE):
            with self.subTest(name=name):
                write_apk(self.second, {**self.contents, name: b"changed"})
                result = compare(self.first, self.second)
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(f"Content differs: {name!r}", result.stdout)
                self.assertIn("R8 9.5.29", result.stdout)
                self.assertIn("test-id", result.stdout)

    def test_missing_and_added(self):
        contents = self.contents.copy()
        del contents["resources.arsc"]
        contents["assets/new"] = b"new"
        write_apk(self.second, contents)
        result = compare(self.first, self.second)
        self.assertEqual(result.returncode, 1)
        self.assertIn("Missing in rebuild: 'resources.arsc'", result.stdout)
        self.assertIn("Added in rebuild: 'assets/new'", result.stdout)

    def test_metadata_only(self):
        write_apk(self.second, self.contents, year=2026)
        result = compare(self.first, self.second)
        self.assertEqual(result.returncode, 1)
        self.assertIn("date_time", result.stdout)

    def test_order_only(self):
        write_apk(self.second, dict(reversed(self.contents.items())))
        result = compare(self.first, self.second)
        self.assertEqual(result.returncode, 1)
        self.assertIn("ZIP order", result.stdout)

    def test_checksum_only_profile_still_fails(self):
        for path, dex in ((self.first, b"A"), (self.second, b"B")):
            data = b"\x0b" + bytes(7) + zlib.crc32(dex).to_bytes(4, "little") + bytes(4) + b"classes.dex"
            body = zlib.compress(data)
            profile = b"pro\x00010\x00\x01" + len(data).to_bytes(4, "little") + len(body).to_bytes(4, "little") + body
            write_apk(path, {**self.contents, "classes.dex": dex, PROFILE: profile})
        result = compare(self.first, self.second)
        self.assertEqual(result.returncode, 1)
        self.assertIn("differ only in the classes.dex CRC32", result.stdout)
        self.assertIn("[0, 1)", result.stdout)

    def test_identical_invalid_archives(self):
        for data in (b"not an APK", self.first.read_bytes()[:-10]):
            self.second.write_bytes(data)
            self.assertEqual(compare(self.second, self.second).returncode, 1)
        write_apk(self.second, {"data": b"not an APK"})
        self.assertEqual(compare(self.second, self.second).returncode, 1)

    def test_bad_crc(self):
        with zipfile.ZipFile(self.second, "w") as archive:
            archive.writestr("AndroidManifest.xml", b"fixture")
        self.second.write_bytes(self.second.read_bytes().replace(b"fixture", b"damaged"))
        self.assertEqual(compare(self.second, self.second).returncode, 1)

    def test_environment_difference(self):
        self.second = self.second.parent / "other" / self.second.name
        self.second.parent.mkdir()
        self.first.with_name("environment.txt").write_text("workers=2\n")
        self.second.with_name("environment.txt").write_text("workers=4\n")
        write_apk(self.second, self.contents, year=2026)
        result = compare(self.first, self.second)
        self.assertEqual(result.returncode, 1)
        self.assertIn("-workers=2", result.stdout)
        self.assertIn("+workers=4", result.stdout)

    def test_missing_apksigner(self):
        result = compare("--signed", self.first, self.first, PATH="")
        self.assertEqual(result.returncode, 1)
        self.assertIn("apksigner", result.stdout)
        self.assertIn("PATH", result.stdout)


class SignedTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory(prefix="test signature ")
        cls.addClassCleanup(temp.cleanup)
        root = Path(temp.name)
        manifest, apk, keystore = root / "AndroidManifest.xml", root / "base.apk", root / "test.jks"
        manifest.write_text('<manifest package="test.repro"><application/></manifest>')
        platforms = Path(os.environ["ANDROID_HOME"]) / "platforms"
        android_jar = next(platforms.glob("android-*/android.jar"))
        subprocess.run(
            ["aapt2", "link", "-I", android_jar, "--min-sdk-version", "26", "--manifest", manifest, "-o", apk],
            check=True,
        )
        cls.unsigned, cls.signed = root / "unsigned.apk", root / "signed.apk"
        with zipfile.ZipFile(apk) as archive:
            # Keep the fixture larger than apksigcopier's ZIP end-record search window.
            cls.contents = {"AndroidManifest.xml": archive.read("AndroidManifest.xml"), "assets/data": os.urandom(2048)}
        write_apk(cls.unsigned, cls.contents)
        subprocess.run(
            [
                "keytool",
                "-genkeypair",
                "-alias",
                "fixture",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-keystore",
                keystore,
                "-storepass",
                "testonly",
                "-keypass",
                "testonly",
                "-dname",
                "CN=Fixture",
                "-validity",
                "1",
            ],
            check=True,
        )
        subprocess.run(
            [
                "apksigner",
                "sign",
                "--ks",
                keystore,
                "--ks-pass",
                "pass:testonly",
                "--v1-signing-enabled",
                "false",
                "--out",
                cls.signed,
                cls.unsigned,
            ],
            check=True,
        )

    def test_matching_signature(self):
        result = compare("--signed", self.signed, self.unsigned)
        self.assertEqual(result.returncode, 0, result.stdout)

    def test_different_unsigned(self):
        changed = self.unsigned.with_name("changed.apk")
        write_apk(changed, {**self.contents, "assets/data": os.urandom(2048)})
        result = compare("--signed", self.signed, changed)
        self.assertEqual(result.returncode, 1)
        self.assertIn("Original signature verified", result.stdout)
        self.assertIn("assets/data", result.stdout)

    def test_reused_signed_reference(self):
        result = compare("--signed", self.signed, self.signed)
        self.assertEqual(result.returncode, 1)
        self.assertIn("unsigned rebuild", result.stdout)

    def test_invalid_original(self):
        damaged = self.signed.with_name("damaged.apk")
        data = bytearray(self.signed.read_bytes())
        data[data.index(b"APK Sig Block 42")] ^= 1
        damaged.write_bytes(data)
        result = compare("--signed", damaged, self.unsigned)
        self.assertEqual(result.returncode, 1)
        self.assertNotIn("Original signature verified", result.stdout)


if __name__ == "__main__":
    unittest.main()
