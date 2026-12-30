"""Run with the directory containing the packaged libengine.so and libmem0ri4n.so."""
import http.server
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import threading

lib = Path(sys.argv[1]).resolve()
token = secrets.token_hex(32)
resume = threading.Event()
posts = []


class Nano(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if self.path != '/v1/embeddings' or self.headers.get('Authorization') != 'Bearer ' + token:
            self.send_error(403)
            return
        payload = json.loads(self.rfile.read(int(self.headers['content-length'])))
        posts.append(payload['model'])
        if not resume.wait(5):
            self.send_error(504)
            return
        data = json.dumps(dict(data=[dict(index=0, embedding=[1.0] + [0.0]*767)])).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)


with tempfile.TemporaryDirectory() as folder, http.server.HTTPServer(('127.0.0.1', 0), Nano) as server:
    threading.Thread(target=server.serve_forever, daemon=True).start()
    env = dict(os.environ, NOMIC_PORT=str(server.server_port), NOMIC_TOKEN=token)
    proc = subprocess.Popen([lib/'libengine.so', lib, folder, 'check'], cwd=folder,
                            env=env, stdout=subprocess.PIPE, text=True)
    wakes = 0
    try:
        for line in proc.stdout:
            print(line.strip())
            if line.strip() == 'NOMIC_WAKE':
                wakes += 1
                if wakes == 2:
                    resume.set()
        assert proc.wait(5) == 0
        assert wakes >= 2 and posts == ['embeddinggemma-2-q4'], (wakes, posts)
        print('PASS: two wake signals, one embedding POST')
    finally:
        if proc.poll() is None:
            proc.terminate()
            proc.wait(5)
        server.shutdown()
