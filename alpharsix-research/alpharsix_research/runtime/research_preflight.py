"""Read-only validation for an already authorized DEV replay bundle."""
import argparse
import json
from pathlib import Path

from alpharsix_research.replay.replay_inputs import InputContractError, prepare_input


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', type=Path, help='isolated Java ALPHA-001 replay bundle')
    parser.add_argument('--expected-manifest-sha256', required=True, help='digest from the trusted DEV registration')
    args = parser.parse_args(argv)
    try:
        manifest, symbols, names, _, _, _ = prepare_input(
            args.root, expected_sha256=args.expected_manifest_sha256)
    except InputContractError as exc:
        print(json.dumps({'status': 'NOT_READY', 'reason': exc.code, 'file': exc.filename}, sort_keys=True))
        return 2
    print(json.dumps({'status': 'ARTIFACTS_READY', 'classification': manifest.document['classification'],
                      'manifest_sha256': manifest.sha256, 'symbols': symbols, 'file_count': len(names),
                      'scope': 'LOCAL_BYTES_ONLY'}, sort_keys=True))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
