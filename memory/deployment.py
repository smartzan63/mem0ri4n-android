"""One validated deployment for the Android build and local clients."""
import json
import os
from pathlib import Path
import re
import sys

DEFAULT = dict(namespace="org.localmemory", peer="org.localmemory.assistant", nano="org.mem0ri4n.nanoserver",
               scopes=["notes", "assistant"], repos=["notes"], folders=["Notes"])
PRIVATE = Path(os.environ.get("TERMUX_HOME") or Path.home()) / ".config/mem0ri4n-android/profile.json"


def validate(data):
    if not isinstance(data, dict) or set(data) - (DEFAULT.keys() | {"checkout", "exclude"}):
        raise ValueError("Unexpected deployment fields")
    for key in ("namespace", "nano", "peer"):
        if not re.fullmatch(r"[a-z][a-z0-9_]*(?:\.[a-z][a-z0-9_]*)+", data[key]):
            raise ValueError("Invalid package name")
    # The first folder list of a new installation. The app edits its own copy.
    count = len(data["repos"]) if isinstance(data["repos"], list) else 0
    if not 1 <= count <= 16:
        raise ValueError("Expected 1 to 16 folders")
    for key, size in (("scopes", count + 1), ("repos", count), ("folders", count)):
        values = data[key]
        if not isinstance(values, list) or len(values) != size or len({s.casefold() for s in values}) != size:
            raise ValueError("Expected distinct " + key)
        for value in values:
            if key == "folders":
                if not re.fullmatch(r"[\w][\w .()-]{0,119}", value) or value != value.rstrip(" .") or ".." in value:
                    raise ValueError("Invalid folder name")
            elif not re.fullmatch("[a-z][a-z0-9-]{0,63}", value) or value.startswith("import-") or value == "health-probe":
                raise ValueError("Invalid or reserved " + key)
    if re.fullmatch("folder-[0-9a-f]{20}", data["repos"][0]):
        raise ValueError("The primary repository ID is reserved for Android folders")
    if "checkout" in data and not Path(data["checkout"]).is_absolute():
        raise ValueError("Expected an absolute checkout path")
    if not isinstance(data.get("exclude", []), list) or not all(isinstance(s, str) for s in data.get("exclude", [])):
        raise ValueError("Expected exclusion patterns")
    return data


def load():
    choice = os.environ.get("MEMORY_PROFILE", "public")
    if choice == "public":
        return validate(DEFAULT.copy())
    source = PRIVATE if choice == "local" else Path(choice)
    if not source.is_absolute() or source.stat().st_mode & 0o077:
        raise ValueError("Use an absolute, owner-only profile file")
    return validate(json.loads(source.read_text(encoding="utf-8")))


def generate(data, directory):
    # Only these identifiers can enter the APK. Never copy the profile itself.
    namespace = os.environ.get("APP_NAMESPACE", data["namespace"])
    validate(dict(data, namespace=namespace))
    sources = directory / "src"
    sources.mkdir(exist_ok=True)
    for source in Path("java").glob("*.java"):
        text = source.read_text().replace("org.localmemory.", namespace + ".")
        if source.name == "SharedNomic.java":
            if text.count('PKG=""') != 1:
                raise ValueError("Unexpected provider definition")
            text = text.replace('PKG=""', 'PKG="' + data["nano"] + '"')
        (sources / source.name).write_text(text)
    manifest = Path("AndroidManifest.xml").read_text()
    (directory / "AndroidManifest.xml").write_text(
        manifest.replace("org.localmemory.", namespace + ".").replace("NANO_PACKAGE", data["nano"]).replace("PEER_PACKAGE", data["peer"]))
    lines = ["package " + namespace + ".shell;",
             "final class MemoryDeployment {",
             '    static final String PEER = "' + data["peer"] + '";']
    for key in ("scopes", "repos", "folders"):
        items = ", ".join(json.dumps(s) for s in data[key])
        lines.append("    static final String[] " + key.upper() + " = {" + items + "};")
    lines.append("}")
    (sources / "MemoryDeployment.java").write_text("\n".join(lines) + "\n")


if __name__ == "__main__":
    data = load()
    if len(sys.argv) == 1:
        print(data["namespace"], data["nano"])
    else:
        generate(data, Path(sys.argv[1]))
