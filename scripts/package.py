"""Check the model and native dependencies before and after packaging."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import zipfile

LIB = "lib/arm64-v8a/"
MODEL = "nomic-q8.gguf"
CPU = "libllama.so"
DSP = "libggml-htp-v81.so"
LOCK = json.loads(Path(__file__).with_name("payload.json").read_text())
ANDROID = json.loads(Path(__file__).with_name("android.json").read_text())


def check(ok, message):
    if not ok:
        raise ValueError(message)


def digest(stream):
    h = hashlib.sha256()
    for block in iter(lambda: stream.read(1024 * 1024), b""):
        h.update(block)
    return h.hexdigest()


def elf(name, data):
    check(data[:4] == b"\x7fELF" and data[5] == 1, f"Invalid ELF {name}")
    machine, = struct.unpack_from("<H", data, 18)
    if name == DSP:
        check(machine == 164 and data[4] == 1, f"Expected Hexagon ELF in {name}")
        return
    check(machine == 183 and data[4] == 2, f"Expected ARM64 ELF in {name}")
    offset, = struct.unpack_from("<Q", data, 32)
    size, count = struct.unpack_from("<HH", data, 54)
    check(size >= 56 and offset + size * count <= len(data), f"Invalid headers in {name}")
    loads = 0
    for i in range(count):
        kind, _, pos, addr, _, _, _, align = struct.unpack_from("<IIQQQQQQ", data, offset + i * size)
        if kind == 1:
            loads += 1
            check(align >= 16384 and align % 16384 == 0 and pos % 16384 == addr % 16384,
                  f"{name} LOAD {i} has alignment {align}, offset {pos}, address {addr}")
    check(loads, f"No LOAD headers in {name}")


def inputs(root):
    if (root / "cpu").is_dir():
        check(not (root / CPU).exists() and not (root / "snapdragon").exists()
              and "MEMORY_CPU_SHA256" not in os.environ, "Mixed CPU and legacy payloads")
        return {MODEL: LOCK[MODEL], **ANDROID}
    hashes = LOCK.copy()
    if "MEMORY_CPU_SHA256" in os.environ:
        override = os.environ["MEMORY_CPU_SHA256"]
        check(re.fullmatch("[0-9a-f]{64}", override), "Invalid custom CPU digest")
        hashes[CPU] = override
    if not (root / "snapdragon").is_dir():
        hashes = {k: hashes[k] for k in (MODEL, CPU)}
    return hashes


def verify_files(root, hashes):
    for name, expected in hashes.items():
        path = root / name
        check(path.is_file() and not path.is_symlink(), f"Missing or linked input {name}")
        with path.open("rb") as f:
            actual = digest(f)
        check(actual == expected, f"Unexpected SHA-256 for {name}: {actual}")


def prepare_android(root, work):
    # Strip only the verified prebuilt Android libraries. Keep the upstream
    # files intact for the optional index helper and for later builds.
    result = {}
    for key in ANDROID:
        target = work / "package" / LIB / Path(key).name
        subprocess.run(["llvm-strip", "-o", target, root / key], check=True)
        target.chmod(0o700)
        with target.open("rb") as f:
            result[key] = digest(f)
    (work / "stripped.json").write_text(json.dumps(result))


def verify_apk(apk, hashes, work):
    if "cpu/libcpu.so" in hashes:
        stripped = json.loads((work / "stripped.json").read_text())
        check(stripped.keys() == ANDROID.keys(), "Incomplete Android library list")
        hashes = {**hashes, **stripped}
    expected = {}
    for name, value in hashes.items():
        dest = "assets/" + MODEL if name == MODEL else LIB + ("libcpu.so" if name == CPU else Path(name).name)
        expected[dest] = value
    for name in (LIB+"libengine.so", LIB+"libmem0ri4n.so", "assets/graph.html",
                 "assets/NOTICE.txt", "assets/nanoSigner", "classes.dex"):
        path = work / "package" / name
        if name == "assets/nanoSigner" and not path.exists():
            continue
        with path.open("rb") as f:
            expected[name] = digest(f)
    with zipfile.ZipFile(apk) as z:
        names = z.namelist()
        check(len(names) == len(set(names)), "Duplicate APK entries")
        actual = {n for n in names if not n.endswith("/") and
                  (n.startswith(("lib/", "assets/")) or n.endswith((".so", ".dex", ".gguf")))}
        check(actual == set(expected), f"Unexpected or missing APK files: {sorted(actual ^ set(expected))}")
        for name, value in expected.items():
            with z.open(name) as f:
                check(digest(f) == value, f"Packaged content differs for {name}")
            if name.startswith(LIB):
                check(z.getinfo(name).compress_type == zipfile.ZIP_STORED, f"Compressed library {name}")
                elf(Path(name).name, z.read(name))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("payload", type=Path)
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--work", type=Path)
    args = parser.parse_args()
    hashes = inputs(args.payload)
    if args.apk and args.work:
        verify_apk(args.apk, hashes, args.work)
        print("APK contents and ARM64 ELF alignment verified")
    elif not args.apk:
        verify_files(args.payload, hashes)
        if args.work and "cpu/libcpu.so" in hashes:
            prepare_android(args.payload, args.work)
        print("Verified payload", sorted(hashes))
    else:
        parser.error("--apk requires --work")
