"""Run one development assignment. Only loopback HTTP and a single read-only dataset are accepted."""
import hashlib
import http.client
import json
import os
import re
import stat
from pathlib import Path
import subprocess
import sys
import time
import uuid


OUTPUT_FILES = frozenset({
    'folds.json', 'features.parquet', 'labels.parquet', 'ledger.parquet',
    'groups.parquet', 'curves.parquet', 'summary.json', 'report.md',
})
CHECKSUM_FILE = 'checksums.json'


def unique_entries(pairs):
    result = {}
    for name, value in pairs:
        if name in result:
            raise ValueError('duplicate checksum entry')
        result[name] = value
    return result


def regular_file(path):
    # Nonblocking open prevents an unexpected FIFO from hanging the worker.
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise ValueError(f'output is not a regular file: {path.name}')
        return os.fdopen(fd, 'rb')
    except BaseException:
        os.close(fd)
        raise


def verify_outputs(dest):
    """Check exact local artifact bytes; the server does not receive these files."""
    if dest.is_symlink() or {p.name for p in dest.iterdir()} != OUTPUT_FILES | {CHECKSUM_FILE}:
        raise ValueError('unexpected or missing output file')
    with regular_file(dest/CHECKSUM_FILE) as stream:
        raw_checksums = stream.read(8193)
        if len(raw_checksums) > 8192:
            raise ValueError('checksum list too large')
    checksums = json.loads(raw_checksums, object_pairs_hook=unique_entries)
    if not isinstance(checksums, dict) or checksums.keys() != OUTPUT_FILES:
        raise ValueError('unexpected or missing checksum entry')
    summary_bytes = None
    for name in sorted(OUTPUT_FILES):
        expected = checksums[name]
        if not isinstance(expected, str) or not re.fullmatch(r'[0-9a-f]{64}', expected):
            raise ValueError(f'invalid digest: {name}')
        with regular_file(dest/name) as stream:
            if name == 'summary.json':
                summary_bytes = stream.read(65537)
                if len(summary_bytes) > 65536:
                    raise ValueError('summary too large')
                actual = hashlib.sha256(summary_bytes).hexdigest()
            else:
                actual = hashlib.file_digest(stream, 'sha256').hexdigest()
        if actual != expected:
            raise ValueError(f'output digest mismatch: {name}')
    return json.loads(summary_bytes, object_pairs_hook=unique_entries)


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


def verify_assignment(doc, lease):
    plan_key = doc.get('plan_file', 'alpha-001.yaml')
    if doc['config'][plan_key] != lease['plan'] or doc['classification'] not in ('TRAIN', 'SYNTHETIC'):
        raise ValueError('unauthorized experiment')
    # The server registers the expected universe. Do not use the report to infer it.
    if sorted(doc['plan']['symbols']) != lease['symbols']:
        raise ValueError('wrong registered universe')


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
        verify_assignment(doc, lease)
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
        summary = verify_outputs(dest)
        if summary['input_sha256'] != lease['input'] or sorted(summary['results']) != lease['symbols']:
            raise ValueError('summary does not match assignment')
    except Exception:
        request(key,'fail',**ref)
        raise
    # A lost completion receipt can only retry the exact same fenced request.
    for n in range(3):
        try:
            return request(key,'complete',summary=summary,**ref)
        except (OSError,http.client.HTTPException):
            if n==2:
                raise
            time.sleep(2**n)


if __name__=='__main__':
    print(handle(Path(sys.argv[1]),Path(sys.argv[2]),os.environ.pop('ALPHA_WORKER_KEY')))
