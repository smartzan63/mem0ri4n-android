"""Small positive and negative controls for the APK checks. No device or model needed."""
import os
from unittest.mock import patch
import hashlib
from pathlib import Path
import runpy
import struct
import tempfile
import unittest
import zipfile

api = runpy.run_path("scripts/package.py")
LIB = api["LIB"]


def library(align=16384):
    buf = bytearray(120)
    buf[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<H", buf, 18, 183)
    struct.pack_into("<Q", buf, 32, 64)
    struct.pack_into("<HH", buf, 54, 56, 1)
    struct.pack_into("<IIQQQQQQ", buf, 64, 1, 5, 0, 0, 0, 120, 120, align)
    return bytes(buf)


class Package(unittest.TestCase):
    def test_reference_hashes(self):
        with tempfile.TemporaryDirectory() as root, patch.dict(os.environ, {
                "MEMORY_PAYLOAD": root, "MEMORY_CORE_SHA256": "a"*64}, clear=True):
            folder = Path(root)
            for kind in ("legacy", "snapdragon", "cpu"):
                if kind != "legacy":
                    (folder / kind).mkdir()
                digests = runpy.run_path("index-home.py")["DIGESTS"]
                self.assertEqual(digests.pop("libmem0ri4n.so"), "a"*64)
                self.assertEqual(digests, api["inputs"](folder))
                self.assertIn("cpu/libcpu.so" if kind == "cpu" else "libllama.so", digests)
                self.assertEqual("snapdragon/libfast.so" in digests, kind == "snapdragon")
                if kind == "snapdragon":
                    (folder / kind).rmdir()
            (folder / "snapdragon").mkdir()
            with self.assertRaisesRegex(ValueError, "Mixed"):
                api["inputs"](folder)

    def test_untrusted_input(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "libllama.so"
            path.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                api["verify_files"](Path(root), {path.name: hashlib.sha256(b"old").hexdigest()})

    def test_alignment(self):
        api["elf"]("worker", library())
        with self.assertRaisesRegex(ValueError, "alignment"):
            api["elf"]("worker", library(4096))
        with self.assertRaisesRegex(ValueError, "Hexagon"):
            api["elf"](api["DSP"], library())

    def test_packaging(self):
        with tempfile.TemporaryDirectory() as root:
            work = Path(root)
            items = {"classes.dex": b"code", "assets/graph.html": b"graph", "assets/NOTICE.txt": b"notices",
                     LIB+"libengine.so": library(), LIB+"libmem0ri4n.so": library()}
            for name, data in items.items():
                dest = work / "package" / name
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(data)
            items["assets/"+api["MODEL"]] = b"model"
            items[LIB+"libcpu.so"] = library()
            hashes = {api["MODEL"]: hashlib.sha256(b"model").hexdigest(),
                      api["CPU"]: hashlib.sha256(library()).hexdigest()}

            def verify(files):
                with zipfile.ZipFile(work/"test.apk", "w") as z:
                    for name, data in files.items():
                        z.writestr(name, data)
                api["verify_apk"](work/"test.apk", hashes, work)

            verify(items)
            for name in ("classes.dex", "assets/NOTICE.txt", "assets/"+api["MODEL"], LIB+"libcpu.so"):
                with self.assertRaisesRegex(ValueError, "differs"):
                    verify({**items, name: b"replaced"})
            with self.assertRaisesRegex(ValueError, "Unexpected"):
                verify({**items, "assets/profile.json": b"private"})
            del items["assets/graph.html"]
            with self.assertRaisesRegex(ValueError, "missing"):
                verify(items)


if __name__ == "__main__":
    unittest.main()
