"""Stage and reconcile an ALPHA-001 DEV bundle; never register or activate it."""
import argparse
from contextlib import redirect_stdout
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import stat
import tempfile

from alpharsix_research.io_utils import write_json_utf8
from alpharsix_research.replay.replay_inputs import InputContractError, open_regular_file, read_manifest, replay_file_names
from alpharsix_research.replay.research import run
from alpharsix_research.runtime.research_preflight import main as preflight

MAX_BYTES = 256 * 1024 * 1024


def directory(path):
    path = Path(os.path.abspath(path))
    for part in (*reversed(path.parents), path):
        item = part.lstat()
        if not stat.S_ISDIR(item.st_mode) or getattr(item, 'st_file_attributes', 0) & 0x400:
            raise ValueError('Bundle paths must use real directories, not links or reparse points')
    return path


def _copy(source, target, expected, budget):
    digest = hashlib.sha256()
    item = source.lstat()
    if getattr(item, 'st_file_attributes', 0) & 0x400:
        raise ValueError('Bundle artifacts cannot be reparse points')
    with open_regular_file(source) as reader, target.open('xb') as writer:
        while block := reader.read(1024 * 1024):
            budget -= len(block)
            if budget < 0:
                raise ValueError('Bundle exceeds the managed preflight byte budget')
            digest.update(block)
            writer.write(block)
    if digest.hexdigest() != expected:
        raise InputContractError('ARTIFACT_SHA_MISMATCH', source.name)
    return budget


def package(source, dev_root, *, expected_sha256=None):
    """Publish checked bytes only; the root must be controlled by the operator."""
    source, dev_root = directory(source), directory(dev_root)
    if source.is_relative_to(dev_root) or dev_root.is_relative_to(source):
        raise ValueError('Replay source and DEV root must be disjoint')
    if os.name != 'nt' and dev_root.stat().st_mode & 0o022:
        raise ValueError('DEV root cannot be writable by group or others')
    manifest_path = source / 'manifest.json'
    if getattr(manifest_path.lstat(), 'st_file_attributes', 0) & 0x400:
        raise ValueError('Bundle manifest cannot be a reparse point')
    manifest = read_manifest(source, expected_sha256=expected_sha256)
    symbols, names = replay_file_names(manifest.document)
    final = dev_root / manifest.sha256
    if final.exists() or final.is_symlink():
        raise FileExistsError(final)
    with tempfile.TemporaryDirectory(dir=dev_root, prefix='.dev-stage-') as private:
        private = Path(private)
        staged = private / 'bundle'
        staged.mkdir()
        budget = MAX_BYTES - len(manifest.raw)
        (staged / 'manifest.json').write_bytes(manifest.raw)
        for name in names:
            budget = _copy(source / name, staged / name, manifest.document['files'][name], budget)
        output = io.StringIO()
        with redirect_stdout(output):
            rc = preflight([str(staged), '--expected-manifest-sha256', manifest.sha256])
        report = json.loads(output.getvalue())
        if rc or report.get('status') != 'ARTIFACTS_READY':
            raise InputContractError(report.get('reason', 'PREFLIGHT_FAILED'))
        reconcile = private / 'reconcile'
        reconcile.mkdir()
        try:
            run(staged, reconcile)
        except (ValueError, KeyError, TypeError, AssertionError, OverflowError) as exc:
            raise InputContractError('RECONCILIATION_FAILED') from exc
        with open_regular_file(reconcile / 'summary.json') as f:
            summary = json.load(f)
        if (summary.get('verified') is not True or summary.get('experiment') != 'ALPHA-001'
                or summary.get('input_sha256') != manifest.sha256 or summary.get('symbols') != symbols
                or summary.get('classification') != manifest.document['classification']):
            raise ValueError('Independent reconciliation did not verify the exact staged artifacts')
        report.update(reconciliation='VERIFIED_LOCAL_RECOMPUTATION', registered=False,
                      next_steps=['Apply the repository research migrations through V9.3 in the isolated database.',
                                  'Verify EXECUTE grants for factor_train_request, factor_train_guard and dev_task_control.',
                                  'Mount the approved snapshot read-only for Java and the worker.',
                                  'Configure ALPHARSIX_RESEARCH_DEV_INPUT_DIR and ALPHA_WORKER_REGISTERED_ROOT=1 only after registration.'])
        write_json_utf8(staged / 'bundle_ready.json', report)
        # Exclusive destination reservation prevents overwrites. Publish manifest last so
        # an interrupted transfer cannot be consumed as a ready bundle.
        final.mkdir(mode=0o755)
        try:
            for name in (*names, 'bundle_ready.json', 'manifest.json'):
                (staged / name).replace(final / name)
                (final / name).chmod(0o444)
            final.chmod(0o555)
        except BaseException:
            for artifact in final.iterdir():
                artifact.chmod(0o644)
            shutil.rmtree(final)
            raise
    return final


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('replay_dir', type=Path)
    parser.add_argument('--dev-root', type=Path, required=True)
    parser.add_argument('--expected-manifest-sha256')
    args = parser.parse_args(argv)
    try:
        final = package(args.replay_dir, args.dev_root, expected_sha256=args.expected_manifest_sha256)
    except (OSError, ValueError, KeyError, TypeError, AssertionError) as exc:
        print(json.dumps({'status': 'NOT_READY', 'reason': getattr(exc, 'code', type(exc).__name__)}))
        return 2
    print((final / 'bundle_ready.json').read_text(encoding='utf-8'))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
