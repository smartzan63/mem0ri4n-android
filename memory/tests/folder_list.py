"""Run from the project root. Arguments: android-json.jar, unused test directory. No device needed."""
from pathlib import Path
import subprocess
import sys

jar, root = map(Path, sys.argv[1:])
root.mkdir(mode=0o700)
subprocess.run(["javac", "-cp", jar, "-d", root, "java/FolderList.java", "memory/tests/FolderListTest.java"],
               check=True, timeout=60)
subprocess.run(["java", "-cp", f"{root}:{jar}", "org.localmemory.shell.FolderListTest"], check=True, timeout=30)
