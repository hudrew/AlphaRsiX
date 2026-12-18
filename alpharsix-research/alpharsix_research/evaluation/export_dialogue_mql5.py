"""Package a reviewed dialogue filter, never a live EA; offline, independent approval only."""
from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
from tempfile import TemporaryDirectory
import zipfile

from alpharsix_research.data.train_registrar import openssl, require_ed25519, small, unique

DOMAIN = b"ALPHARSIX_DIALOGUE_EXPORT_V1\n"
SOURCES = ("DialogueFactor.mqh", "DialogueFactorTester.mq5")
EVIDENCE = ("holdout-report.json", "parity-report.json", "metaeditor.log")
HEX = re.compile(r"[0-9a-f]{64}")


def digest(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def _json(raw: bytes) -> dict:
    result = json.loads(raw, object_pairs_hook=unique)
    if not isinstance(result, dict):
        raise ValueError("expected a JSON object")
    return result


def _sha(value) -> bool:
    return isinstance(value, str) and HEX.fullmatch(value) is not None


def _verify(root: Path, key: Path, key_pin: str, stage: Path) -> tuple[dict, bytes]:
    if not _sha(key_pin) or key.resolve().is_relative_to(root.resolve()):
        raise ValueError("trusted reviewer key must be pinned and outside the receipt")
    key_bytes = small(key, 4096)
    require_ed25519(key_bytes)
    if not hmac.compare_digest(digest(key_bytes), key_pin):
        raise ValueError("reviewer key pin mismatch")
    raw = small(root / "approval.json", 64 * 1024)
    signature = small(root / "approval.sig", 64)
    if len(signature) != 64:
        raise ValueError("invalid detached reviewer signature")
    for name, data in (("message", DOMAIN + raw), ("key", key_bytes), ("sig", signature)):
        (stage / name).write_bytes(data)
    openssl("pkeyutl", "-verify", "-pubin", "-keyform", "DER", "-inkey", stage / "key",
            "-rawin", "-in", stage / "message", "-sigfile", stage / "sig")
    return _json(raw), raw


def _frozen(approval: dict) -> tuple[int, int, int, int, str]:
    if (approval.get("schema"), approval.get("scope"), approval.get("venue"), approval.get("brokerSymbol"),
            approval.get("approved")) != (
            "ALPHARSIX_DIALOGUE_EXPORT_V1", "TESTER_ONLY", "Bybit-Live-2", "XAUUSD.s", True
    ) or approval.get("approved") is not True:
        raise ValueError("only a signed Tester-only approval may authorize a package")
    if approval.get("testerRunVerified") is not True or approval.get("compileVerified") is not True:
        raise ValueError("independent reviewer must attest the actual Tester run and compilation")
    if not all(_sha(approval.get(k)) for k in ("planSha256", "devResultSha256", "costProfileSha256", "baselineSha256")):
        raise ValueError("missing frozen study provenance")
    card = approval.get("frozen")
    if not isinstance(card, dict) or set(card) != {
        "observationSeconds", "outcomeSeconds", "thresholdCents", "quoteAgeMs", "band"
    }:
        raise ValueError("invalid frozen filter")
    obs, out, threshold, age = (card[k] for k in ("observationSeconds", "outcomeSeconds", "thresholdCents", "quoteAgeMs"))
    band = card["band"]
    if (not all(type(n) is int for n in (obs, out, threshold, age)) or obs not in (5, 10)
            or out not in (10, 30) or not 1 <= threshold <= 10_000 or not 100 <= age <= 2000
            or band not in ("LOW", "MID", "HIGH")):
        raise ValueError("frozen rule out of bounds")
    return obs, out, threshold, age, band


def _check_evidence(approval: dict, data: dict[str, bytes]) -> None:
    blind = _json(data["holdout-report.json"])
    if (blind.get("schema"), blind.get("stage"), blind.get("disposition"), blind.get("reviewDisposition")) != (
        "ALPHARSIX_DIALOGUE_EVIDENCE_V1", "HOLDOUT", "HUMAN_REVIEW_ONLY", "REVIEW_CANDIDATE"
    ):
        raise ValueError("held-out evidence is not review-qualified")
    for field in ("planSha256", "devResultSha256", "costProfileSha256", "baselineSha256"):
        if blind.get(field) != approval[field]:
            raise ValueError("held-out report scope does not match approved experiment")
    if blind.get("frozen") != approval["frozen"]:
        raise ValueError("held-out rule does not match the frozen export rule")
    parity = _json(data["parity-report.json"])
    if (parity.get("schema") != "ALPHARSIX_DIALOGUE_PARITY_V1" or parity.get("matched") is not True
            or type(parity.get("events")) is not int or parity["events"] <= 0 or parity.get("mismatches") != 0
            or parity.get("frozen") != approval["frozen"]
            or parity.get("templateSha256") != digest(data["DialogueFactor.mqh"])
            or parity.get("testerSha256") != digest(data["DialogueFactorTester.mq5"])):
        raise ValueError("Tester parity is missing, empty, or mismatched")
    log = data["metaeditor.log"]
    if log.startswith((b"\xff\xfe", b"\xfe\xff")):
        compile_log = log.decode("utf-16")
    else:
        compile_log = log.decode("utf-8-sig")
    if not re.search(r"\b0 errors?,\s*0 warnings?\b", compile_log, re.I):
        raise ValueError("MetaEditor clean compile evidence required")


def package(root: Path, key: Path, pin: str, source: Path, output: Path) -> None:
    if output.suffix != ".zip" or output.resolve().is_relative_to(root.resolve()) or output.exists():
        raise ValueError("choose a new ZIP path outside the receipt directory")
    with TemporaryDirectory(prefix=".dialogue-export-", dir=output.absolute().parent) as temp:
        stage = Path(temp)
        approval, raw = _verify(root, key, pin, stage)
        obs, out, threshold, age, band = _frozen(approval)
        inventory = approval.get("files")
        if not isinstance(inventory, dict) or set(inventory) != set(SOURCES + EVIDENCE) or not all(map(_sha, inventory.values())):
            raise ValueError("unexpected signed artifact inventory")
        data = {name: small((source if name in SOURCES else root) / name, 512 * 1024) for name in inventory}
        if any(not hmac.compare_digest(digest(data[name]), expected) for name, expected in inventory.items()):
            raise ValueError("reviewed export artifact changed")
        _check_evidence(approval, data)
        config = (
            "// AlphaRsiX independently reviewed frozen settings. Tester use only.\n"
            f"#define DF_FROZEN_OBSERVATION {obs}\n#define DF_FROZEN_OUTCOME {out}\n"
            f"#define DF_FROZEN_THRESHOLD_CENTS {threshold}\n#define DF_FROZEN_QUOTE_AGE_MS {age}\n"
            f"#define DF_FROZEN_BAND DF_{band}\n#define DF_FROZEN_DIRECTION DF_BOTH\n"
        )
        candidate = stage / "dialogue-tester.zip"
        with zipfile.ZipFile(candidate, "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("DialogueFrozenConfig.mqh", config)
            archive.writestr("DialogueFrozenTester.mq5",
                             '#define DF_USE_FROZEN_CONFIG\n#include "DialogueFactorTester.mq5"\n')
            archive.writestr("approval.json", raw)
            archive.writestr("approval.sig", (stage / "sig").read_bytes())
            for name in SOURCES + EVIDENCE:
                archive.writestr(name, data[name])
        os.link(candidate, output)  # Atomic, no overwrite; no raw Tick in package.


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--approval-dir", type=Path, required=True)
    parser.add_argument("--public-key", type=Path, required=True)
    parser.add_argument("--public-key-sha256", required=True)
    parser.add_argument("--source-dir", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        package(args.approval_dir, args.public_key, args.public_key_sha256, args.source_dir, args.out)
    except (ValueError, TypeError, UnicodeError, OSError) as error:
        parser.exit(2, f"EXPORT_REJECTED: {error}\n")
    print("TESTER_ONLY_PACKAGE_OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
