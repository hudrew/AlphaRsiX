"""Independent, offline registrar for exact TRAIN proof bytes."""
import argparse
import csv
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path
from datetime import timedelta

from alpharsix_research.data.ingest_ticks import (SUPPORTED_CALENDARS, SUPPORTED_CLOCKS, SUPPORTED_INSTRUMENT_TYPES,
                          broker_to_utc_ms, parse_broker_datetime)
from alpharsix_research.io_utils import sha256_file
from alpharsix_research.data.research_symbols import SYMBOL

DOMAIN = b"AlphaRsiX/TRAIN-TICK/v1\n"
KEY_PREFIX = bytes.fromhex("302a300506032b6570032100")

SHA = re.compile(r"[0-9a-f]{64}")
WARMUP = {"H1": 3_600_000, "H4": 14_400_000, "D1": 86_400_000}


def regular(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"Missing regular file: {path.name}")
    return path


def small(path, limit):
    with regular(path).open("rb") as file:
        raw = file.read(limit + 1)
    if not 0 < len(raw) <= limit:
        raise ValueError(f"Invalid file size: {path.name}")
    return raw


def unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate JSON key: {key}")
        result[key] = value
    return result


def declared(value):
    return (isinstance(value, str) and bool(value.strip())
            and not re.search(r"\b(?:TBD|TODO|PLACEHOLDER|REVIEW(?:_\w+)?)\b", value, re.I))


def verify_warmup(directory, symbol, proof):
    entries = proof.get("warmup_sha256", {})
    if not isinstance(entries, dict) or not set(entries) <= WARMUP.keys():
        raise ValueError("Invalid warmup declaration")
    folder = directory / "warmup"
    if entries and folder.is_symlink():
        raise ValueError("Symlink warmup directory")
    for tf, digest in entries.items():
        raw = small(folder / f"{symbol}_{tf}.csv", 4 * 1024 * 1024)
        if hashlib.sha256(raw).hexdigest() != digest:
            raise ValueError("Warmup SHA-256 mismatch")
        reader = csv.DictReader(io.StringIO(raw.decode("utf-8-sig")))
        known = ("DATE", "TIME", "OPEN", "HIGH", "LOW", "CLOSE", "TICKVOL")
        if tuple(reader.fieldnames or ()) != known:
            raise ValueError("Unsupported warmup bar format")
        last = 0
        for row in reader:
            opened = broker_to_utc_ms(parse_broker_datetime(row["DATE"], row["TIME"]), proof["clock"])
            if opened <= last or opened + WARMUP[tf] > proof["start_ms"]:
                raise ValueError("Warmup bars must be ordered and close no later than TRAIN start")
            last = opened
        if not last:
            raise ValueError("Warmup file has no bars")


def check(directory, symbol, instruments):
    if directory.is_symlink() or not directory.is_dir() or not SYMBOL.fullmatch(symbol):
        raise ValueError("Expected regular TRAIN directory and canonical symbol")
    raw = small(directory / f"{symbol}.json", 64 * 1024)
    proof = json.loads(raw, object_pairs_hook=unique)
    if not isinstance(proof, dict) or (proof.get("split"), proof.get("kind"), proof.get("symbol")) != (
            "TRAIN", "ORIGINAL_BID_ASK", symbol):
        raise ValueError("Invalid TRAIN proof class or symbol")
    bounds = [proof.get(k) for k in ("start_ms", "end_ms", "holdout_start_ms")]
    if not all(type(x) is int for x in bounds) or not 0 < bounds[0] < bounds[1] <= bounds[2] < 2 ** 63:
        raise ValueError("Invalid TRAIN / HOLDOUT boundary")
    for key in ("venue", "source", "license"):
        if not declared(proof.get(key)):
            raise ValueError(f"Missing or placeholder {key}")
    for key, allowed in (("clock", SUPPORTED_CLOCKS), ("calendar", SUPPORTED_CALENDARS),
                         ("instrument_type", SUPPORTED_INSTRUMENT_TYPES)):
        if not isinstance(proof.get(key), str) or proof[key] not in allowed:
            raise ValueError(f"Invalid {key}")
    if proof["instrument_type"] == "CFD" and not declared(proof.get("broker_symbol")):
        raise ValueError("CFD proof requires exact broker_symbol")
    for key, path in (("sha256", directory / f"{symbol}.csv"), ("spec_sha256", instruments)):
        expected = proof.get(key)
        if not isinstance(expected, str) or not SHA.fullmatch(expected) or sha256_file(regular(path)) != expected:
            raise ValueError(f"{key} mismatch")
    verify_warmup(directory, symbol, proof)
    return raw


def openssl(*args):
    process = subprocess.run(["openssl", *map(str, args)], capture_output=True, stdin=subprocess.DEVNULL, timeout=30)
    if process.returncode:
        raise ValueError("OpenSSL key operation or signature check failed")
    return process.stdout


def private_path(path, directory):
    key = regular(path).resolve(strict=True)
    if key.is_relative_to(directory.resolve(strict=True)):
        raise ValueError("Registrar key must be outside TRAIN directory")
    return key


def require_ed25519(raw):
    if len(raw) != 44 or not raw.startswith(KEY_PREFIX):
        raise ValueError("Expected X.509 Ed25519 DER key")


def keygen(directory):
    if os.name != "posix":
        raise ValueError("Generate private keys in an isolated Linux/WSL registrar directory")
    target = directory.resolve()
    if target.exists() or not target.parent.is_dir():
        raise ValueError("Expected a new registrar directory in an existing dedicated parent")
    for parent in [target.parent, *target.parent.parents]:
        if (parent / ".git").exists() or next(parent.glob("*.csv"), None):
            raise ValueError("Registrar keys may not be created in a Git checkout or data directory")
    with tempfile.TemporaryDirectory(prefix=".registrar-", dir=target.parent) as temp:
        stage = Path(temp) / "keys"
        stage.mkdir(mode=0o700)
        priv = stage / "registrar.priv.pem"
        priv.touch(mode=0o600)
        openssl("genpkey", "-algorithm", "Ed25519", "-out", priv)
        priv.chmod(0o600)
        pub = openssl("pkey", "-in", priv, "-pubout", "-outform", "DER")
        require_ed25519(pub)
        (stage / "registrar.pub.der").write_bytes(pub)
        (stage / "registrar.pub.sha256").write_text(hashlib.sha256(pub).hexdigest() + "\n")
        stage.rename(target)


def sign_or_verify(args):
    directory = args.train_dir
    raw = check(directory, args.symbol, args.instruments)
    output = directory / f"{args.symbol}.json.sig"
    with tempfile.TemporaryDirectory(prefix="alpha-ed25519-") as temp:
        message = Path(temp) / "message"
        message.write_bytes(DOMAIN + raw)
        if args.command == "verify":
            key = private_path(args.public_key, directory)
            key_data = small(key, 4096)
            require_ed25519(key_data)
            signature = small(output, 64)
            if len(signature) != 64:
                raise ValueError("Expected 64-byte detached signature")
            sig_copy, key_copy = Path(temp) / "sig", Path(temp) / "key"
            sig_copy.write_bytes(signature)
            key_copy.write_bytes(key_data)
            openssl("pkeyutl", "-verify", "-pubin", "-keyform", "DER", "-inkey", key_copy,
                    "-rawin", "-in", message, "-sigfile", sig_copy)
            return
        key = private_path(args.private_key, directory)
        if any((p / ".git").exists() for p in key.parents):
            raise ValueError("Registrar private key must be outside Git checkouts")
        require_ed25519(openssl("pkey", "-in", key, "-pubout", "-outform", "DER"))
        signature = openssl("pkeyutl", "-sign", "-inkey", key, "-rawin", "-in", message)
        if len(signature) != 64 or check(directory, args.symbol, args.instruments) != raw:
            raise ValueError("Invalid Ed25519 output or TRAIN input changed during signing")
        with tempfile.TemporaryDirectory(prefix=".registration-", dir=directory) as stage:
            candidate = Path(stage) / "signature"
            candidate.write_bytes(signature)
            os.link(candidate, output)  # atomic, and never overwrites a prior signature


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("keygen").add_argument("--out-dir", type=Path, required=True)
    for action, key in (("sign", "private-key"), ("verify", "public-key")):
        sub = commands.add_parser(action)
        sub.add_argument("--train-dir", type=Path, required=True)
        sub.add_argument("--symbol", required=True)
        sub.add_argument("--instruments", type=Path, required=True)
        sub.add_argument("--" + key, type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        if args.command == "keygen":
            keygen(args.out_dir)
        else:
            sign_or_verify(args)
    except (ValueError, TypeError, KeyError, OSError, csv.Error, subprocess.SubprocessError) as exc:
        print(f"TRAIN_REGISTRAR_REJECTED: {exc}", file=sys.stderr)
        return 2
    print("TRAIN_REGISTRAR_OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
