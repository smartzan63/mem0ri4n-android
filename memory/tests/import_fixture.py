"""Run from the project root. Arguments: packaged libmem0ri4n.so, android-json.jar, unused test directory."""
import hashlib, http.server, json, os, pathlib, socket, subprocess, sys, threading, time
from pathlib import Path
binary, jar, root=map(Path,sys.argv[1:])
root.mkdir(mode=0o700)
class Fixture(http.server.BaseHTTPRequestHandler):
    def log_message(self,*args): pass
    def do_POST(self):
        texts=json.loads(self.rfile.read(int(self.headers['content-length'])))['input']
        if isinstance(texts,str): texts=[texts]
        def vec(text):
            v=[0.0]*768
            v[int(hashlib.sha256(text.encode()).hexdigest(),16)%768]=1.0
            return v
        raw=json.dumps(dict(data=[dict(index=i,embedding=vec(t)) for i,t in enumerate(texts)])).encode()
        self.send_response(200)
        self.send_header('Content-Type','application/json')
        self.send_header('Content-Length',str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)
with socket.socket() as sock:
    sock.bind(('127.0.0.1',0))
    port=sock.getsockname()[1]
assert port!=17301
src=Path('java/MemoryStore.java').read_text()
# Compile only the loopback transport on the JVM. Change the port to the test server.
test=src
assert test.count('127.0.0.1:17301')==1
(root/'MemoryStore.java').write_text(test.replace('127.0.0.1:17301',f'127.0.0.1:{port}'))
subprocess.run(['javac','-cp',jar,'-d',root,root/'MemoryStore.java','java/ImportBatch.java','memory/tests/ImportBatchTest.java'],check=True,timeout=30)
with http.server.HTTPServer(('127.0.0.1',0),Fixture) as server:
    threading.Thread(target=server.serve_forever,daemon=True).start()
    spec=';'.join(hashlib.sha256(k.encode()).hexdigest()+':w=import-'+k for k in ('one','two'))
    env={k:v for k,v in os.environ.items() if not k.startswith(('MEM0RI4N','OPENAI','EMBEDDING'))}
    env.update(MEM0RI4N_DB_PATH=str(root/'test.db'),MEM0RI4N_KEYS=spec,MEM0RI4N_PORT=str(port),MEM0RI4N_BIND='127.0.0.1',
               EMBEDDING_PROVIDER='openai-compatible',EMBEDDING_MODEL='fixture',OPENAI_BASE_URL=f'http://127.0.0.1:{server.server_port}/v1',OPENAI_API_KEY='fixture')
    with (root/'server.log').open('w') as log:
        proc=subprocess.Popen([binary],env=env,stdout=log,stderr=log)
        try:
            until=time.monotonic()+15
            while proc.poll() is None and time.monotonic()<until:
                try:
                    with socket.create_connection(('127.0.0.1',port),timeout=.5): break
                except ConnectionRefusedError: threading.Event().wait(.08)
            else: raise RuntimeError((root/'server.log').read_text()[-500:])
            subprocess.run(['java','-cp',str(root)+':'+str(jar),'org.localmemory.shell.ImportBatchTest'],timeout=30,check=True)
        finally:
            if proc.poll() is None: proc.terminate()
            proc.wait(timeout=5)
