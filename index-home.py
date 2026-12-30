"""Run python3 -I index-home.py --install in Termux, with phone mem0ri4n running.

Use --index for the initial sync and to catch up if the phone app was stopped.
Only committed main-branch Markdown enters the phone's configured index.
Uses a local checkout and client key. Without setup each call prompts.
"""
import argparse
import contextlib
import fcntl
import getpass
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import subprocess
import sys
import runpy
import tempfile
import threading
import time
import warnings

BASE = Path(__file__).resolve().parent
if "--worker" in sys.argv and Path(__file__).name == "worker.py":
    saved = json.loads((BASE / "deployment.json").read_text())
    PROFILE = saved["profile"]
    PAYLOAD = Path(saved["payload"])
else:
    PROFILE = runpy.run_path(str(BASE / "memory/deployment.py"))["load"]()
    PAYLOAD = Path(os.environ.get("MEMORY_PAYLOAD", BASE / "payload")).resolve()
SCOPE, NAME = PROFILE["scopes"][0], PROFILE["repos"][0]
TERMUX = Path(os.environ.get("TERMUX_HOME") or Path.home())
BIN = TERMUX.parent / "usr/bin"
TMP = TERMUX.parent / "usr/tmp"
STATE = TERMUX / ".local/state/android-companions/home-index"
AUTH = STATE / "phone.json"
REPO = Path(PROFILE["checkout"]) if PROFILE.get("checkout") else None
SERVER = "http://127.0.0.1:17301"
EXCLUDE = ["INDEX.md", "index.md", ".ssh/**", "comms/**", "backups/**", "**/restore-private-*/**"] + PROFILE.get("exclude", [])
if "--worker" in sys.argv and Path(__file__).name == "worker.py":
    DIGESTS = saved["digests"]
else:
    package = runpy.run_path(str(BASE / "scripts/package.py"))
    DIGESTS = package["inputs"](PAYLOAD)
    DIGESTS["libmem0ri4n.so"] = os.environ.get(
        "MEMORY_CORE_SHA256", "d5826f8effac676f4056e42aefafc9ea7d41aef22f305de83cb0d623a8e9bd7b")
    if not re.fullmatch("[0-9a-f]{64}", DIGESTS["libmem0ri4n.so"]):
        raise ValueError("Invalid memory core digest")


def stage(stack, tmp, name):
    # Shared storage is mounted noexec. Check the actual private copy before use.
    with tempfile.NamedTemporaryFile(dir=tmp, delete=False) as out:
        path = Path(out.name)
        stack.callback(path.unlink, missing_ok=True)
        with (PAYLOAD / name).open("rb") as src:
            digest = hashlib.sha256()
            while chunk := src.read(1048576):
                digest.update(chunk)
                out.write(chunk)
        if digest.hexdigest() != DIGESTS[name]:
            raise RuntimeError(f"Payload hash mismatch for {name}")
        if name.endswith(".so"):
            path.chmod(0o700)
    return path


@contextlib.contextmanager
def embedder(stack, tmp, env, port, token):
    model = stage(stack, tmp, "eg2-q4.gguf")
    folder = Path(tempfile.mkdtemp(dir=tmp))
    stack.callback(folder.rmdir)
    for name in DIGESTS:
        if name.startswith(("snapdragon/", "cpu/")):
            dest = folder / Path(name).name
            stage(stack, tmp, name).rename(dest)
            stack.callback(dest.unlink, missing_ok=True)
    if "cpu/libcpu.so" in DIGESTS:
        cpu = dict(env, LD_LIBRARY_PATH=f"{folder}:/system/lib64:/vendor/lib64")
        yield stack.enter_context(serve(folder / "libcpu.so", model, cpu, port, token, False))
        return
    if "snapdragon/libfast.so" not in DIGESTS:
        binary = stage(stack, tmp, "libllama.so")
        yield stack.enter_context(serve(binary, model, env, port, token, False))
        return
    fast = dict(env, LD_LIBRARY_PATH=f"{folder}:/system/lib64:/vendor/lib64",
                ADSP_LIBRARY_PATH=str(folder), GGML_HEXAGON_LIBHTP_DIR=str(folder))
    try:
        pid = stack.enter_context(serve(folder / "libfast.so", model, fast, port, token, True))
        print("Using Hexagon NPU (HTP0, 25/25 layers)", flush=True)
    except (RuntimeError, OSError) as exc:
        print(f"NPU startup failed ({exc}). Using CPU.", flush=True)
        pid = stack.enter_context(serve(stage(stack, tmp, "libllama.so"), model, env, port, token, False))
    yield pid


def monitor(stream, confirmed):
    layers = htp = False
    for line in stream:
        layers |= b"offloaded 25/25 layers" in line
        htp |= b"HTP0 model buffer size" in line
        if layers and htp:
            confirmed.set()
            break
    while stream.read(65536):
        pass


@contextlib.contextmanager
def serve(binary, model, env, port, token, npu):
    args = [binary, "-m", model, "--embedding", "-c", "2048",
            "-b", "2048", "-ub", "2048", "-t", "3", "--host", "127.0.0.1", "--port", str(port)]
    if npu:
        args.extend(["--device", "HTP0", "-ngl", "99", "-lv", "4"])
    with subprocess.Popen(args, env=dict(env, LLAMA_API_KEY=token), stdin=subprocess.DEVNULL,
                          stdout=subprocess.DEVNULL, stderr=subprocess.PIPE) as child:
        try:
            confirmed = threading.Event()
            reader = threading.Thread(target=monitor, args=(child.stderr, confirmed), daemon=True)
            reader.start()
            print(f"Starting temporary Nomic process {child.pid} on loopback port {port}", flush=True)
            deadline = time.monotonic() + 40
            while time.monotonic() < deadline:
                if child.poll() is not None:
                    raise RuntimeError(f"Nomic exited with status {child.returncode}")
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
                try:
                    conn.request("GET", "/health")
                    if conn.getresponse().status == 200 and child.poll() is None:
                        break
                except OSError:
                    pass
                finally:
                    conn.close()
                time.sleep(0.2)
            else:
                raise RuntimeError("Nomic readiness timed out")
            if npu and not confirmed.wait(1):
                raise RuntimeError("Hexagon offload unconfirmed")
            conn = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
            try:
                conn.request("POST", "/v1/embeddings", b"{}")
                if conn.getresponse().status != 401:
                    raise RuntimeError("Expected HTTP 401 for anonymous embeddings")
            finally:
                conn.close()
            yield child.pid
        finally:
            child.terminate()
            try:
                child.wait(timeout=5)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()
            reader.join(timeout=2)


# Never inherit another host's API keys, proxy settings or Git checkout overrides.
def environment():
    return dict(PATH=f"{BIN}:/system/bin", HOME=str(TERMUX), TMPDIR=str(TMP),
                GIT_CONFIG_COUNT="1", GIT_CONFIG_KEY_0="safe.directory",
                GIT_CONFIG_VALUE_0=str(REPO), GIT_TERMINAL_PROMPT="0", RUST_LOG="error")


def git(*args):
    return subprocess.check_output(["git", "-C", REPO, *args], env=environment(), text=True).strip()


def checkout():
    if Path(git("rev-parse", "--show-toplevel")).resolve() != REPO.resolve():
        raise RuntimeError("Expected the configured checkout at " + str(REPO))
    if git("symbolic-ref", "--short", "HEAD") != "main":
        raise RuntimeError("Only main can update this phone index")
    return git("rev-parse", "--verify", "HEAD^{commit}")


def verified_key(worker):
    saved = None
    if AUTH.exists():
        if AUTH.is_symlink() or AUTH.stat().st_mode & 0o077:
            raise RuntimeError(f"Unsafe permissions on {AUTH}")
        saved = json.loads(AUTH.read_text())
        key = saved["key"]
    elif worker:
        raise RuntimeError("Run --install interactively first.")
    else:
        warnings.simplefilter("error", getpass.GetPassWarning)
        key = getpass.getpass("Paste the phone app's local key (hidden): ").strip()
    if not re.fullmatch("[0-9a-f]{64}", key):
        raise RuntimeError("Expected the 64-character local key from the phone APK")

    def request(path):
        conn = http.client.HTTPConnection("127.0.0.1", 17301, timeout=5)
        try:
            conn.request("GET", path, headers={"x-api-key": key})
            r = conn.getresponse()
            if r.status != 200:
                raise RuntimeError(f"Phone verification failed at {path}, HTTP {r.status}")
            return json.loads(r.read(16384))
        finally:
            conn.close()

    instance = request("/health").get("instance")
    if not instance or (saved and saved["instance"] != instance):
        raise RuntimeError("Wrong phone database or invalid local key")
    # Omit scope to see the key's own default, since the assistant key also reads this scope.
    state = request("/repo-index/state?repo=" + NAME)
    if state.get("scope") != SCOPE or state.get("model") != "embeddinggemma-2-q4":
        raise RuntimeError("Expected the phone local key and Nomic model")
    return {"instance": instance, "key": key}


def install():
    hooks = Path(git("rev-parse", "--path-format=absolute", "--git-path", "hooks")).resolve()
    if not hooks.is_dir() or not hooks.is_relative_to(TERMUX):
        raise RuntimeError(f"Expected private Termux hooks, found {hooks}. Git config unchanged.")
    # Run a private snapshot. A shared-storage edit must never run with the saved key.
    worker = STATE / "worker.py"
    script = f"""#!{BIN}/sh
# android-companions, phone-only personal index
export PATH={BIN}:/system/bin
case "${{0##*/}}" in
  post-commit) [ ! -d .git/rebase-merge ] && [ ! -d .git/rebase-apply ] || exit 0 ;;
  post-rewrite) [ "$1" != amend ] || exit 0 ;;
esac
{BIN}/setsid {BIN}/python3 -I -u {worker} --worker </dev/null >>{STATE}/worker.log 2>&1 &
exit 0
"""
    files = {worker: Path(__file__).read_text(),
             STATE / "deployment.json": json.dumps({"profile": PROFILE, "payload": str(PAYLOAD),
                                                   "digests": DIGESTS}, sort_keys=True)}
    for name in ("post-commit", "post-merge", "post-rewrite"):
        files[hooks / name] = script
    for path, content in files.items():
        if path.is_symlink() or (path.exists() and path.read_text() != content):
            raise RuntimeError(f"Preserving existing {path}. No hooks changed.")
    auth = verified_key(False)
    if not AUTH.exists():
        with AUTH.open("x") as out:
            json.dump(auth, out)
    for path, content in files.items():
        if not path.exists():
            with path.open("x") as out:
                out.write(content)
            path.chmod(0o700)
    print(f"Phone hooks installed in {hooks}. Run --index for initial sync and offline catch-up.")
    print(f"Worker log: {STATE}/worker.log")


def usage(stop, pids):
    hz = os.sysconf("SC_CLK_TCK")
    page = os.sysconf("SC_PAGE_SIZE")
    then = time.monotonic()
    previous = None
    while not stop.is_set():
        try:
            rows = [Path(f"/proc/{pid}/stat").read_text().rsplit(")", 1)[1].split() for pid in pids]
            ticks = sum(int(r[11]) + int(r[12]) for r in rows)
            rss = sum(int(r[21]) for r in rows) * page / 1048576
            now = time.monotonic()
            if previous is not None:
                cpu = (ticks - previous) * 100 / hz / (now - then)
                print(f"USAGE Termux workers · {cpu:.0f}% CPU · {rss:.0f} MiB RSS", flush=True)
            then, previous = now, ticks
        except (OSError, ValueError, IndexError):
            return
        stop.wait(1)


def progress(stream):
    files = vectors = 0
    for line in stream:
        if b"repo file indexed" in line:
            match = re.search(rb"\bembedded=(\d+)", line)
            if match:
                files += 1
                vectors += int(match[1])
                print("PROGRESS", files, vectors, flush=True)


def index(write, head, key, worker):
    tmp = STATE
    env = environment()
    print(f"{REPO} @ {head} -> {SERVER} {SCOPE}/{NAME}. Only committed Markdown.", flush=True)
    with contextlib.ExitStack() as stack:
        binary = stage(stack, tmp, "libmem0ri4n.so")
        with tempfile.NamedTemporaryFile(dir=tmp, delete=False, mode="w") as cfg:
            stack.callback(Path(cfg.name).unlink, missing_ok=True)
            json.dump({"repos": [{"name": NAME, "scope": SCOPE, "kind": "personal",
                                  "path": str(REPO), "ref": "HEAD", "exclude": EXCLUDE}]}, cfg)
        token = secrets.token_hex(32)
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        args = [binary, "index-repos", "--config", cfg.name, "--remote", SERVER,
                "--trigger", "commit" if worker else "manual"]
        client = dict(env, RUST_LOG="mem0ri4n::repo_index=info", NO_COLOR="1",
                      MEM0RI4N_INDEX_KEY=key, MEM0RI4N_INDEX_STATUS_FILE="off",
                      EMBEDDING_PROVIDER="openai-compatible", EMBEDDING_MODEL="embeddinggemma-2-q4",
                      OPENAI_BASE_URL=f"http://127.0.0.1:{port}/v1", OPENAI_API_KEY=token,
                      EMBEDDING_DOC_PREFIX="title: none | text: ", EMBEDDING_QUERY_PREFIX="task: search result | query: ")

        def batch(check, embed_pid=None):
            with subprocess.Popen(args + (["--check"] if check else []), env=client,
                                  stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE) as proc:
                reader = threading.Thread(target=progress, args=(proc.stderr,), daemon=True)
                reader.start()
                stop = threading.Event()
                if embed_pid:
                    threading.Thread(target=usage, args=(stop, [proc.pid, embed_pid, os.getpid()]),
                                     daemon=True).start()
                try:
                    output = proc.stdout.read()
                    proc.wait()
                    reader.join()
                finally:
                    stop.set()
                    if proc.poll() is None:
                        proc.terminate()
            if not output:
                raise RuntimeError(f"Index client exited {proc.returncode}. Check the phone server and local key.")
            row, = json.loads(output)["repos"]
            print("Index status:", row["status"], row.get("reason", ""), flush=True)
            if proc.returncode not in (0, 4):
                raise RuntimeError(f"Index client exited {proc.returncode}. Check the phone server and local key.")
            return row

        status = batch(True)["status"]
        if status == "current" or (not write and status == "stale"):
            return
        if status != "stale":
            raise RuntimeError("Check did not authorize indexing")
        with embedder(stack, tmp, env, port, token) as embed_pid:
            row = batch(False, embed_pid)
            if row["status"] != "ok":
                raise RuntimeError("Index did not finish")
            report = row["report"]
            print(f"Files processed: {report['files_processed']}, new vectors: {report['embedded']}")
        if batch(True)["status"] != "current" and checkout() == head:
            raise RuntimeError("The phone did not confirm the requested commit")


def catch_up(worker):
    # Each trigger first marks work pending. Recheck after unlocking to catch a
    # concurrent trigger between the final HEAD check and the lock release.
    pending = STATE / "pending"
    pending.touch()
    with (STATE / "lock").open("a") as lock:
        for _ in range(3):
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                print("Index already running. Queued a fresh HEAD check.")
                return
            pending.unlink(missing_ok=True)
            try:
                head = checkout()
                index(True, head, verified_key(worker)["key"], worker)
                if checkout() != head:
                    pending.touch()
            except BaseException:
                pending.touch()
                raise
            fcntl.flock(lock, fcntl.LOCK_UN)
            if not pending.exists():
                return
    raise RuntimeError("Still pending after three passes. Run --index once commits settle.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true", help="Compare the commit and index without writes")
    mode.add_argument("--index", action="store_true", help="Index the commit if it is stale")
    mode.add_argument("--install", action="store_true", help="Save the local key privately and opt into Git hooks")
    mode.add_argument("--worker", action="store_true", help=argparse.SUPPRESS)
    args = parser.parse_args()
    if REPO is None:
        parser.error("Set checkout in the private deployment profile first")
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    try:
        os.umask(0o077)
        STATE.mkdir(mode=0o700, parents=True, exist_ok=True)
        if STATE.resolve() != STATE or STATE.stat().st_mode & 0o077:
            raise RuntimeError("Expected private Termux index state")
        if args.install:
            checkout()
            install()
        elif args.check:
            index(False, checkout(), verified_key(False)["key"], False)
        else:
            catch_up(args.worker)
    except KeyboardInterrupt:
        sys.exit("Interrupted. A held index lease can take ten minutes to expire.")
    except (OSError, ValueError, Warning, EOFError, RuntimeError, subprocess.SubprocessError) as error:
        sys.exit(str(error))
