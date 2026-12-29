"""Fetch the Android ARM64 binaries into a new CPU payload directory."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile

URL = "https://github.com/ggml-org/llama.cpp/releases/download/b13171/llama-b13171-bin-android-arm64.tar.gz"
SHA256 = "805dbf9a1c6ad31f5bd074ec964f35fa180eabf68ab08b625819317829ceb1a7"


def fetch(root):
    root.mkdir(parents=True, exist_ok=True)
    for name in ("cpu", "snapdragon", "libllama.so"):
        if (root / name).exists():
            raise SystemExit(f"Use a fresh payload directory. Found {root/name}")
    expected = json.loads(Path(__file__).with_name("android.json").read_text())
    with tempfile.TemporaryFile(dir=root) as download:
        subprocess.run(["curl", "-fsSL", "--max-time", "300", URL], stdout=download, check=True)
        download.seek(0)
        if hashlib.file_digest(download, "sha256").hexdigest() != SHA256:
            raise SystemExit("Unexpected Android release digest")
        download.seek(0)
        (root / "cpu").mkdir()
        with tarfile.open(fileobj=download, mode="r|gz") as archive:
            for entry in archive:
                name = entry.name.removeprefix("llama-b13171/")
                key = "cpu/" + ("libcpu.so" if name == "llama-server" else name)
                if key not in expected or not entry.isfile():
                    continue
                path = root / key
                with archive.extractfile(entry) as src, path.open("xb") as dst:
                    shutil.copyfileobj(src, dst)
                with path.open("rb") as src:
                    if hashlib.file_digest(src, "sha256").hexdigest() != expected.pop(key):
                        raise SystemExit(f"Unexpected digest for {key}")
    if expected:
        raise SystemExit(f"Missing files: {sorted(expected)}")
    print("Verified llama.cpp b13171 Android ARM64 binaries")


if __name__ == "__main__":
    fetch(Path(sys.argv[1]))
