"""Verify two production APKs. The reference may be signed with APK Signature Scheme v2+."""

import argparse
import difflib
import hashlib
import json
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
import zlib
from pathlib import Path


def describe(data):
    return f"{len(data)} bytes, SHA-256 {hashlib.sha256(data).hexdigest()}"


def validate(apk):
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        if "AndroidManifest.xml" not in names or not archive.getinfo("AndroidManifest.xml").file_size:
            raise ValueError(f"{apk} has no AndroidManifest.xml")
        if len(set(names)) != len(names):
            raise ValueError(f"{apk} has duplicate ZIP entries")
        corrupt = archive.testzip()
        if corrupt:
            raise ValueError(f"{apk} has a corrupt ZIP entry {corrupt!r}")


def verify_signed(reference, rebuilt):
    try:
        import apksigcopier
    except ImportError as error:
        raise RuntimeError(
            "Install apksigcopier with python3 -m pip install -r tools/reproducible-builds/requirements.txt"
        ) from error
    if not shutil.which("apksigner"):
        raise RuntimeError("Add the Android SDK build-tools directory containing apksigner to PATH")

    with tempfile.TemporaryDirectory() as directory:
        copied = Path(directory) / "rebuilt-with-signature.apk"
        subprocess.run(["apksigner", "verify", reference], check=True)
        if apksigcopier.extract_v2_sig(str(rebuilt), expected=False) is not None:
            raise ValueError("The rebuilt APK already has a signing block. Supply the unsigned rebuild.")
        print("Original signature verified. Copying it to the independent rebuild.", flush=True)
        # Require a signing block. A v1-only signature would not cover ZIP metadata and order.
        apksigcopier.do_copy(str(reference), str(rebuilt), str(copied))
        subprocess.run(["apksigner", "verify", copied], check=True)


def describe_dex(archive, label):
    for name in archive.namelist():
        if not name.endswith(".dex"):
            continue
        data = archive.read(name)
        print(f"{label} {name!r}: {describe(data)}")
        for marker in re.findall(rb"~~R8(\{[^\0]{1,4096}\})\0", data):
            try:
                details = json.loads(marker)
            except ValueError:
                continue
            print(f"  R8 {details.get('version')} ({details.get('r8-mode')}), mapping ID {details.get('pg-map-id')}")


def describe_dex_offsets(old, new):
    # Show small compiler changes without discarding checksum or mapping ID differences.
    count = 0
    ranges = []
    for i, (a, b) in enumerate(zip(old, new)):
        if a != b:
            count += 1
            if ranges and ranges[-1][1] == i:
                ranges[-1][1] += 1
            elif len(ranges) < 16:
                ranges.append([i, i + 1])
    print(f"DEX: {count} differing bytes. First changed ranges (zero-based, end exclusive):")
    for start, end in ranges:
        print(f"  [{start}, {end})")


def baseline_payload(archive):
    # ART profile v010, one DEX. Check that the checksum really is this APK's ZIP CRC.
    profile = archive.read("assets/dexopt/baseline.prof")
    if not profile.startswith(b"pro\x00010\x00\x01") or "classes.dex" not in archive.namelist():
        return None
    try:
        data = zlib.decompress(profile[17:])
    except zlib.error:
        return None
    key_length = int.from_bytes(data[:2], "little")
    if (
        len(data) != int.from_bytes(profile[9:13], "little")
        or len(profile) - 17 != int.from_bytes(profile[13:17], "little")
        or data[16 : 16 + key_length] != b"classes.dex"
        or int.from_bytes(data[8:12], "little") != archive.getinfo("classes.dex").CRC
    ):
        return None
    return data


def diagnose(reference, rebuilt):
    environments = [path.with_name("environment.txt") for path in (reference, rebuilt)]
    if all(path.is_file() for path in environments):
        lines = [path.read_text(errors="replace").splitlines() for path in environments]
        for line in difflib.unified_diff(*lines, "reference environment", "rebuilt environment", lineterm=""):
            print(line)

    with zipfile.ZipFile(reference) as left, zipfile.ZipFile(rebuilt) as right:
        describe_dex(left, "Reference")
        describe_dex(right, "Rebuild")
        a, b = left.namelist(), right.namelist()
        missing, added = set(a) - set(b), set(b) - set(a)
        for label, names, apk in (("Missing", missing, left), ("Added", added, right)):
            for name in sorted(names):
                print(f"{label} in rebuild: {name!r}, {describe(apk.read(name))}")
        if left.comment != right.comment:
            print("ZIP archive comments differ")
        for index, (first, second) in enumerate(zip(a, b)):
            if first != second:
                print(f"First ZIP order difference at entry {index}: {first!r} -> {second!r}")
                break

        fields = (
            "date_time",
            "compress_type",
            "compress_size",
            "flag_bits",
            "extra",
            "comment",
            "create_system",
            "create_version",
            "extract_version",
            "external_attr",
            "internal_attr",
        )
        changed = 0
        offsets = 0
        for name in sorted(set(a) & set(b)):
            x, y = left.getinfo(name), right.getinfo(name)
            offsets += x.header_offset != y.header_offset
            for field in fields:
                before, after = getattr(x, field), getattr(y, field)
                if before != after:
                    print(f"ZIP {name!r} {field}: {before!r} -> {after!r}")
            old, new = left.read(name), right.read(name)
            if old != new:
                changed += 1
                print(f"Content differs: {name!r}\n  {describe(old)}\n  {describe(new)}")
                if name.endswith(".dex") and len(old) == len(new):
                    describe_dex_offsets(old, new)
                if name == "assets/dexopt/baseline.prof":
                    p, q = baseline_payload(left), baseline_payload(right)
                    if p and q and p != q and p[:8] == q[:8] and p[12:] == q[12:]:
                        print("Decompressed baseline profiles differ only in the classes.dex CRC32.")
                    else:
                        print("Could not attribute the baseline profile difference solely to DEX checksums.")
        print(
            f"ZIP summary: {changed} changed, {len(missing)} missing, "
            f"{len(added)} added, {offsets} shifted local headers."
        )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--signed", action="store_true", help="verify and copy the reference signature")
    parser.add_argument("reference", type=Path)
    parser.add_argument("rebuilt", type=Path)
    args = parser.parse_args()
    reference, rebuilt = args.reference.resolve(), args.rebuilt.resolve()
    try:
        a, b = reference.read_bytes(), rebuilt.read_bytes()
        print(f"Reference {reference}: {describe(a)}")
        print(f"Rebuild   {rebuilt}: {describe(b)}", flush=True)
        validate(reference)
        validate(rebuilt)
        if args.signed:
            verify_signed(reference, rebuilt)
            print("Verified the rebuild with the original APK signature.")
        elif a == b:
            print("Unsigned APKs are byte-for-byte identical.")
        else:
            offset = next((i for i, pair in enumerate(zip(a, b)) if pair[0] != pair[1]), min(len(a), len(b)))
            raise ValueError(f"unsigned APKs differ at byte offset {offset}")
    except Exception as error:
        print(f"APK verification FAILED: {error}", file=sys.stderr, flush=True)
        try:
            diagnose(reference, rebuilt)
        except Exception as diagnostic_error:
            print(f"Diagnostics incomplete: {diagnostic_error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
