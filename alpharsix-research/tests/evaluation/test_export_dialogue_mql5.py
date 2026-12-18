import json
from pathlib import Path
import zipfile

import pytest

from alpharsix_research.evaluation.export_dialogue_mql5 import DOMAIN, digest, package
from alpharsix_research.data.train_registrar import openssl


def raw(obj):
    return json.dumps(obj, separators=(",", ":")).encode()


def test_export_requires_pinned_approval_clean_compile_and_nonempty_parity(tmp_path: Path):
    reviewer = tmp_path / "reviewer"
    reviewer.mkdir()
    private = reviewer / "private.pem"
    public = reviewer / "pub.der"
    openssl("genpkey", "-algorithm", "ED25519", "-out", private)
    public.write_bytes(openssl("pkey", "-in", private, "-pubout", "-outform", "DER"))
    root = tmp_path / "receipt"
    root.mkdir()
    sources = tmp_path / "sources"
    sources.mkdir()
    header = b"reviewed synthetic fixture source"
    tester = b"reviewed synthetic tester source"
    frozen = {"observationSeconds": 5, "outcomeSeconds": 10, "thresholdCents": 25,
              "quoteAgeMs": 500, "band": "HIGH"}
    hashes = dict(zip(("planSha256", "devResultSha256", "costProfileSha256", "baselineSha256"),
                      (str(i) * 64 for i in range(1, 5))))
    basis = dict(schema="ALPHARSIX_DIALOGUE_EVIDENCE_V1", stage="HOLDOUT", disposition="HUMAN_REVIEW_ONLY",
                 reviewDisposition="REVIEW_CANDIDATE", frozen=frozen, **hashes)
    parity = dict(schema="ALPHARSIX_DIALOGUE_PARITY_V1", matched=True, events=1, mismatches=0,
                  frozen=frozen, templateSha256=digest(header), testerSha256=digest(tester))

    def seal():
        artifacts = {
            "DialogueFactor.mqh": header, "DialogueFactorTester.mq5": tester,
            "holdout-report.json": raw(basis), "parity-report.json": raw(parity),
            "metaeditor.log": "0 errors, 0 warnings".encode("utf-16"),
        }
        for name, data in artifacts.items():
            ((sources if name.endswith((".mq5", ".mqh")) else root) / name).write_bytes(data)
        approval = raw(dict(schema="ALPHARSIX_DIALOGUE_EXPORT_V1", scope="TESTER_ONLY", venue="Bybit-Live-2",
                            brokerSymbol="XAUUSD.s", approved=True, testerRunVerified=True, compileVerified=True, frozen=frozen,
                            files={name: digest(data) for name, data in artifacts.items()}, **hashes))
        (root / "approval.json").write_bytes(approval)
        message = reviewer / "message"
        message.write_bytes(DOMAIN + approval)
        (root / "approval.sig").write_bytes(openssl("pkeyutl", "-sign", "-inkey", private, "-rawin", "-in", message))

    out = tmp_path / "candidate.zip"
    pin = digest(public.read_bytes())
    parity["events"] = 0
    seal()
    with pytest.raises(ValueError, match="parity"):
        package(root, public, pin, sources, out)
    assert not out.exists()
    parity["events"] = 1
    seal()
    with pytest.raises(ValueError, match="pin"):
        package(root, public, "0" * 64, sources, out)
    (sources / "DialogueFactor.mqh").write_bytes(b"modified")
    with pytest.raises(ValueError, match="changed"):
        package(root, public, pin, sources, out)
    seal()
    package(root, public, pin, sources, out)
    with zipfile.ZipFile(out) as z:
        assert not any(name.endswith(".csv") for name in z.namelist())
        config = z.read("DialogueFrozenConfig.mqh")
        assert b"DF_FROZEN_THRESHOLD_CENTS 25" in config
        assert b"DF_FROZEN_BAND DF_HIGH" in config
    with pytest.raises(ValueError, match="new ZIP"):
        package(root, public, pin, sources, out)
