import hashlib
import json
import shutil

import pytest

from alpharsix_research.data.train_registrar import main

pytestmark = pytest.mark.skipif(shutil.which("openssl") is None, reason="OpenSSL unavailable")


@pytest.fixture
def files(tmp_path):
    train = tmp_path / "train"
    train.mkdir()
    csv = train / "XAUUSD.csv"
    csv.write_text("synthetic exact-byte example\n")
    spec = tmp_path / "instruments.yaml"
    spec.write_text("instruments: []\n")
    path = train / "XAUUSD.json"
    doc = dict(split="TRAIN", kind="ORIGINAL_BID_ASK", symbol="XAUUSD", venue="FIXTURE",
               source="SYNTHETIC", license="test-fixture-only", clock="UTC", calendar="NY_17_V2",
               instrument_type="CFD", broker_symbol="XAUUSD.s", start_ms=7_200_000, end_ms=8_000_000,
               holdout_start_ms=8_000_001, sha256=hashlib.sha256(csv.read_bytes()).hexdigest(),
               spec_sha256=hashlib.sha256(spec.read_bytes()).hexdigest(), warmup_sha256={})
    path.write_text(json.dumps(doc))
    keys = tmp_path / "keys"
    assert main(["keygen", "--out-dir", str(keys)]) == 0
    common = ["--train-dir", str(train), "--symbol", "XAUUSD", "--instruments", str(spec)]
    return train, path, doc, [*common, "--private-key", str(keys / "registrar.priv.pem")], [
        *common, "--public-key", str(keys / "registrar.pub.der")]


def test_exact_bytes_and_modified_quotes(files):
    train, proof, _, sign, verify = files
    assert main(["sign", *sign]) == 0
    assert len((train / "XAUUSD.json.sig").read_bytes()) == 64
    assert main(["verify", *verify]) == 0
    assert main(["sign", *sign]) == 2
    proof.write_bytes(proof.read_bytes() + b" ")
    assert main(["verify", *verify]) == 2
    proof.write_bytes(proof.read_bytes()[:-1])
    (train / "XAUUSD.csv").write_text("changed")
    assert main(["verify", *verify]) == 2


@pytest.mark.parametrize(("key", "value"), [("split", "HOLDOUT"), ("license", "REVIEW_LICENSE"),
                                          ("kind", "M1_RECONSTRUCTED"), ("broker_symbol", "")])
def test_reject_invalid_proof(files, key, value):
    train, path, doc, sign, _ = files
    path.write_text(json.dumps(dict(doc, **{key: value})))
    assert main(["sign", *sign]) == 2
    assert not (train / "XAUUSD.json.sig").exists()


def test_duplicate_key_and_untrusted_public_key(files):
    train, path, doc, sign, verify = files
    path.write_text(path.read_text().rstrip("}") + ', "split": "TRAIN"}')
    assert main(["sign", *sign]) == 2
    path.write_text(json.dumps(doc))
    assert main(["sign", *sign]) == 0
    key_inside = train / "local.der"
    shutil.copyfile(verify[-1], key_inside)
    assert main(["verify", *verify[:-1], str(key_inside)]) == 2


def test_warmup_content_and_causality(files):
    train, path, doc, sign, verify = files
    warmup = train / "warmup"
    warmup.mkdir()
    bar = warmup / "XAUUSD_H1.csv"
    header = "DATE,TIME,OPEN,HIGH,LOW,CLOSE,TICKVOL\n"
    for time in ("02:00:00", "01:00:00"):
        bar.write_text(header + f"1970.01.01,{time},1,1,1,1,1\n")
        doc["warmup_sha256"]["H1"] = hashlib.sha256(bar.read_bytes()).hexdigest()
        path.write_text(json.dumps(doc))
        assert main(["sign", *sign]) == (2 if time == "02:00:00" else 0)
    assert main(["verify", *verify]) == 0
    bar.write_text(header)
    assert main(["verify", *verify]) == 2
