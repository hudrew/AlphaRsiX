"""Run one development assignment. Only loopback HTTP and a single read-only dataset are accepted."""
import hashlib
import http.client
import json
import os
from pathlib import Path
import subprocess
import sys
import time
import uuid


def request(key, action, **fields):
    conn = http.client.HTTPConnection('127.0.0.1', 8089, timeout=5)
    try:
        conn.request('POST','/api/research/worker',json.dumps(dict(action=action, **fields)),
                     headers={'Content-Type':'application/json','X-Research-Key':key})
        response = conn.getresponse()
        if response.status != 200:
            raise RuntimeError(f'{action} HTTP {response.status}')
        return json.loads(response.read())
    finally:
        conn.close()


def handle(root, staging, key):
    lease = request(key,'claim')
    if not lease:
        return 'idle'
    ref = dict(id=str(uuid.UUID(lease['id'])),epoch=int(lease['epoch']))
    dest = staging/(ref['id']+'-'+str(ref['epoch']))
    try:
        manifest = (root/'manifest.json').read_bytes()
        if hashlib.sha256(manifest).hexdigest()!=lease['input']:
            raise ValueError('wrong input')
        doc = json.loads(manifest)
        plan_key = doc.get('plan_file', 'alpha-001.yaml')
        if doc['config'][plan_key]!=lease['plan'] or doc['classification'] not in ('TRAIN','SYNTHETIC'):
            raise ValueError('unauthorized experiment')
        process = subprocess.Popen([sys.executable, str(Path(__file__).with_name('research.py')),str(root),str(dest)],
                                   env={'TZ':'UTC','PYTHONDONTWRITEBYTECODE':'1','OMP_NUM_THREADS':'1'})
        try:
            deadline = time.monotonic()+1800
            while True:
                try:
                    if process.wait(timeout=15):
                        raise RuntimeError('reconciliation failed')
                    break
                except subprocess.TimeoutExpired:
                    if time.monotonic() >= deadline:
                        raise TimeoutError('budget exceeded')
                    request(key,'renew',**ref)
        finally:
            if process.poll() is None:
                process.kill()
                process.wait()
        data = (dest/'summary.json').read_bytes()
        if hashlib.sha256(data).hexdigest()!=json.loads((dest/'checksums.json').read_text())['summary.json']:
            raise ValueError('summary digest mismatch')
    except Exception:
        request(key,'fail',**ref)
        raise
    # A lost completion receipt can only retry the exact same fenced request.
    for n in range(3):
        try:
            return request(key,'complete',summary=json.loads(data),**ref)
        except (OSError,http.client.HTTPException):
            if n==2:
                raise
            time.sleep(2**n)


if __name__=='__main__':
    print(handle(Path(sys.argv[1]),Path(sys.argv[2]),os.environ.pop('ALPHA_WORKER_KEY')))
