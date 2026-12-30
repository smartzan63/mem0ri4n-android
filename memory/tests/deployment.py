"""Run from the root with python3 -I memory/tests/deployment.py."""
import copy
import os
from pathlib import Path
import runpy
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

api = runpy.run_path("memory/deployment.py")


class Deployment(unittest.TestCase):
    def test_isolation(self):
        for profile in (api["DEFAULT"], dict(namespace="org.sample", peer="org.sample.client", nano="org.provider.nano",
                scopes=["local", "first", "second", "agent"], repos=["wiki", "first", "second"],
                folders=["Journal", "First project", "Second project"], checkout="/private/checkout")):
            with tempfile.TemporaryDirectory() as work, patch.dict(os.environ, {}, clear=True):
                directory = Path(work)
                api["generate"](profile, directory)
                manifest = directory / "AndroidManifest.xml"
                self.assertEqual(ET.parse(manifest).getroot().get("package"), profile["namespace"]+".mem0ri4n")
                text = (directory / "src/MemoryDeployment.java").read_text()
                for key in ("scopes", "repos", "folders"):
                    self.assertIn('"' + '", "'.join(profile[key]) + '"', text)
                self.assertNotIn("/private/checkout", text)
                self.assertIn(profile["peer"], manifest.read_text())
                self.assertIn(profile["peer"], text)
                self.assertIn(profile["nano"]+".NOMIC", manifest.read_text())
                self.assertIn('"'+profile["nano"]+'"', (directory / "src/SharedNomic.java").read_text())
                for name in ("Engine", "Transfer", "DataFiles"):
                    self.assertIn("IndexScopes.configure(", (directory / ("src/"+name+".java")).read_text())

    def test_reject_unsafe_input(self):
        for key, value in (("scopes","notes"), ("scopes","import-test"), ("scopes","health-probe"),
                           ("scopes","agent:r=other"), ("repos","../other"), ("folders","notes"),
                           ("folders","a/b"), ("folders","a, b")):
            profile = dict(api["DEFAULT"], scopes=["notes", "second", "assistant"],
                           repos=["notes", "second"], folders=["Notes", "Second"])
            api["validate"](copy.deepcopy(profile))
            profile[key][1] = value
            with self.assertRaises(ValueError):
                api["validate"](profile)

    def test_folder_count(self):
        for count in (0, 1, 16, 17):
            ids = [f"f{i}" for i in range(count)]
            profile = dict(api["DEFAULT"], scopes=ids + ["assistant"], repos=ids, folders=ids)
            if 1 <= count <= 16:
                api["validate"](profile)
            else:
                with self.assertRaises(ValueError):
                    api["validate"](profile)
        with self.assertRaises(ValueError):
            api["validate"](dict(api["DEFAULT"], scopes=["notes", "second", "assistant"]))

    def test_missing_explicit_profile_fails(self):
        with patch.dict(os.environ, {"MEMORY_PROFILE":"/missing/config/profile.json"}):
            with self.assertRaises(FileNotFoundError):
                api["load"]()

    def test_git_id_cannot_alias_a_folder(self):
        profile = copy.deepcopy(api["DEFAULT"])
        profile["repos"][0] = "folder-" + "a"*20
        with self.assertRaisesRegex(ValueError, "reserved"):
            api["validate"](profile)


if __name__ == "__main__":
    unittest.main()
