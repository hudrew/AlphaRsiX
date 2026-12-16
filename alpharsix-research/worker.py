"""Run one development assignment. Only loopback HTTP and a single read-only dataset are accepted."""
import hashlib
import http.client
import ipaddress
import json
import os
import re
import stat
from pathlib import Path
import subprocess
import sys
import time
import uuid

DEV_CLASSIFICATIONS = {'TRAIN', 'SYNTHETIC'}
SUBPROCESS_ENV = {'PATH', 'SYSTEMROOT', 'WINDIR', 'COMSPEC', 'PATHEXT', 'TEMP', 'TMP', 'TMPDIR',
                  'LD_LIBRARY_PATH', 'LANG', 'LC_ALL', 'LC_CTYPE'}


def endpoint() -> tuple[str, int]:
    host = os.environ.get('ALPHA_WORKER_HOST', '127.0.0.1')
    if host.lower() == 'localhost':
        host = '127.0.0.1'
    if not ipaddress.ip_address(host).is_loopback:
        raise ValueError('worker endpoint must be loopback')
    port = int(os.environ.get('ALPHA_WORKER_PORT', '8089'))
    if not 1 <= port <= 65535:
        raise ValueError('invalid worker port')
    return host, port


OUTPUT_FILES = frozenset({
    'manifest.json', 'folds.json', 'features.parquet', 'labels.parquet', 'ledger.parquet',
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
    if not stat.S_ISREG(path.lstat().st_mode):
        raise OSError(f'output is not a regular file: {path.name}')
    flags = os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0) | getattr(os, 'O_NONBLOCK', 0)
    fd = os.open(path, flags | getattr(os, 'O_BINARY', 0))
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
    conn = http.client.HTTPConnection(*endpoint(), timeout=5)
    try:
        conn.request('POST','/api/research/worker',json.dumps(dict(action=action, **fields)),
                     headers={'Content-Type':'application/json','X-Research-Key':key})
        response = conn.getresponse()
        if response.status != 200:
            raise RuntimeError(f'{action} HTTP {response.status}')
        return json.loads(response.read())
    finally:
        conn.close()


def run_reconciliation(root: Path, dest: Path, key: str, ref: dict) -> None:
    env = {name: value for name, value in os.environ.items() if name.upper() in SUBPROCESS_ENV}
    env.update(TZ='UTC', PYTHONDONTWRITEBYTECODE='1', OMP_NUM_THREADS='1')
    process = subprocess.Popen([sys.executable, str(Path(__file__).with_name('research.py')), str(root), str(dest)],
                               env=env)
    try:
        deadline = time.monotonic() + 1800
        while True:
            try:
                if process.wait(timeout=15):
                    raise RuntimeError('reconciliation failed')
                return
            except subprocess.TimeoutExpired:
                if time.monotonic() >= deadline:
                    raise TimeoutError('budget exceeded')
                request(key, 'renew', **ref)
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()


def verify_assignment(doc, lease):
    plan_key = doc.get('plan_file', 'alpha-001.yaml')
    if doc['config'][plan_key] != lease['plan'] or doc['classification'] != lease['classification']:
        raise ValueError('unauthorized experiment')
    if sorted(doc['plan']['symbols']) != lease['symbols']:
        raise ValueError('wrong registered universe')


def resolve_registered_input(root: Path, lease: dict) -> Path:
    """An authenticated assignment names a digest, never a client path."""
    digest = lease.get('input')
    if not isinstance(digest, str) or not re.fullmatch(r'[0-9a-f]{64}', digest):
        raise ValueError('invalid registered input digest')
    child = root / digest
    if not stat.S_ISDIR(root.lstat().st_mode) or not stat.S_ISDIR(child.lstat().st_mode):
        raise ValueError('registered input is not a local directory')
    return child


def handle(root: Path, staging: Path, key: str, *, sealed_handoff: bool = False,
           registered_root: bool = False):
    lease = request(key, 'claim', queue='DEV')
    if not lease:
        return 'idle'
    if lease.get('queue') != 'DEV' or lease.get('classification') not in DEV_CLASSIFICATIONS:
        raise ValueError('development worker only accepts DEV assignments')
    ref = dict(id=str(uuid.UUID(lease['id'])),epoch=int(lease['epoch']))
    workspace = staging / str(uuid.UUID(lease['workspace']))
    dest = workspace / f"{ref['id']}-{ref['epoch']}"
    try:
        if registered_root:
            root = resolve_registered_input(root, lease)
        with regular_file(root/'manifest.json') as stream:
            manifest = stream.read(4 * 1024 * 1024 + 1)
        if len(manifest) > 4 * 1024 * 1024:
            raise ValueError('research manifest exceeds bound')
        if hashlib.sha256(manifest).hexdigest()!=lease['input']:
            raise ValueError('wrong input')
        doc = json.loads(manifest)
        verify_assignment(doc, lease)
        workspace.mkdir(exist_ok=True)
        run_reconciliation(root, dest, key, ref)
        summary = verify_outputs(dest)
        if summary['input_sha256'] != lease['input'] or sorted(summary['results']) != lease['symbols']:
            raise ValueError('summary does not match assignment')
    except Exception as exc:
        try:
            request(key, 'fail', **ref)
        except (OSError, RuntimeError, http.client.HTTPException) as reporting_error:
            exc.add_note(f'Could not report failure: {reporting_error}')
        raise
    if sealed_handoff:
        # No summary/digests/files or credentials are sent to a public route. An independent
        # registrar must seal and sign a complete immutable version before the lease expires.
        request(key, 'renew', **ref)
        return dict(state='pending_independent_receipt', workspace=str(uuid.UUID(lease['workspace'])),
                    task=ref['id'], epoch=ref['epoch'])
    # A lost completion receipt can only retry the exact same fenced request.
    for n in range(3):
        try:
            return request(key,'complete',summary=summary,**ref)
        except (OSError,http.client.HTTPException):
            if n==2:
                raise
            time.sleep(2**n)


if __name__=='__main__':
    flag = os.environ.get('ALPHA_WORKER_SEALED_HANDOFF', '0')
    if flag not in {'0', '1'}:
        raise ValueError('expected ALPHA_WORKER_SEALED_HANDOFF=0 or 1')
    registry = os.environ.get('ALPHA_WORKER_REGISTERED_ROOT', '0')
    if registry not in {'0', '1'}:
        raise ValueError('expected ALPHA_WORKER_REGISTERED_ROOT=0 or 1')
    result = handle(Path(sys.argv[1]), Path(sys.argv[2]), os.environ.pop('ALPHA_WORKER_KEY'),
                    sealed_handoff=flag == '1', registered_root=registry == '1')
    print(json.dumps(result) if flag == '1' else result)
