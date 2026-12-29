"""Opt in to the local Android server from Void. Never replace existing credentials."""
import getpass
import http.client
import json
import os
from pathlib import Path
import re
import sys
import runpy


def stats(key, scopes=None):
    client = http.client.HTTPConnection("127.0.0.1", 17301, timeout=5)
    try:
        rpc = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
               "params": {"name": "stats", "arguments": {"scopes": scopes} if scopes else {}}}
        client.request("POST", "/mcp", json.dumps(rpc),
                       {"Content-Type": "application/json", "x-api-key": key})
        response = client.getresponse()
        if response.status != 200:
            sys.exit(f"Local server rejected the key (HTTP {response.status})")
        result = json.load(response)["result"]
        if result.get("isError"):
            sys.exit("Local server refused stats")
        return json.loads(result["content"][0]["text"])["scopes"]
    finally:
        client.close()


def main():
    if not sys.stdin.isatty():
        sys.exit("Run in an interactive Void terminal")
    os.umask(0o077)
    path = Path.home() / ".config/mem0ri4n/android.key"
    key = getpass.getpass("Paste Copy local key from mem0ri4n: ").strip()
    scopes = runpy.run_path(str(Path(__file__).resolve().parent / "memory/deployment.py"))["load"]()["scopes"]
    if not re.fullmatch("[a-f0-9]{64}", key) or stats(key) != scopes[:1] or set(stats(key, scopes)) != set(scopes):
        sys.exit("Expected the local client key from the multi-folder app")
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with path.open("x") as out:
        out.write(key)
    print(f"Verified local scopes. Key saved to {path}.")


if __name__ == "__main__":
    main()
