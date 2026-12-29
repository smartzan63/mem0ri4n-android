"""Collect dependency texts from the two locked Cargo graphs after compilation."""
from collections import defaultdict
import json
from pathlib import Path
import re
import subprocess
import sys


def dependencies():
    packages = {}
    for project in ("memory", "core"):
        metadata = subprocess.check_output([
            "cargo", "metadata", "--locked", "--offline", "--format-version", "1",
            "--filter-platform", "aarch64-linux-android", "--manifest-path", project + "/Cargo.toml",
        ])
        for package in json.loads(metadata)["packages"]:
            if package["source"]:
                packages[package["id"]] = package
    texts = defaultdict(list)
    for key in sorted(packages):
        package = packages[key]
        root = Path(package["manifest_path"]).parent
        files = {f for f in root.rglob("*")
                 if re.match(r"^(licen[cs]e|copying|notice|copyright|unlicense)", f.name, re.I)
                 and f.is_file()}
        if package["license_file"]:
            files.add(root / package["license_file"])
        if not files:
            raise ValueError(f"No notice for {package['name']} {package['version']}")
        for path in sorted(files):
            name = path.resolve().relative_to(root.resolve())
            label = f"{package['name']} {package['version']} ({package['license']}) / {name}"
            texts[path.read_text(encoding="utf-8").strip()].append(label)
    return texts


def write(target):
    with target.open("x", encoding="utf-8") as out:
        for title, path in [
            ("mem0ri4n for Android", "LICENSE.md"),
            ("mem0ri4n core", "core/LICENSE.md"),
            ("llama.cpp b13171", "third-party/llama.cpp.txt"),
            ("cpp-httplib", "third-party/cpp-httplib.txt"),
            ("JSON for Modern C++", "third-party/LICENSE-jsonhpp.txt"),
            ("Nomic Embed Text v1.5 Q8_0 (nomic-ai/nomic-embed-text-v1.5-GGUF)",
             "third-party/Apache-2.0.txt"),
        ]:
            print(title, Path(path).read_text(encoding="utf-8"), sep="\n\n", file=out)
        print("Rust dependencies (including build dependencies)", file=out)
        for text, labels in dependencies().items():
            print("", *labels, "", text, sep="\n", file=out)


if __name__ == "__main__":
    write(Path(sys.argv[1]))
