import json
from pathlib import Path

import pytest

from validate_research_config import main, parse_config


@pytest.fixture
def config(tmp_path):
    instruments, plan = tmp_path / "instruments.yaml", tmp_path / "plan.yaml"
    instruments.write_text("instruments:\n  - symbol: XAUUSD\n    pipSize: 0.1\n    contractSize: 100\n    maxAbsoluteSpreadPips: 20\n    defaultSlippageNormalPips: 0.5\n    defaultSlippageStressPips: 1.5\n    commissionPerLotUsd: 6\n")
    plan.write_text(
        'symbols: [XAUUSD]\nclock: UTC\ncalendar: NY_17_V2\ninstrumentType: CFD\nfeeModel: PER_LOT\n'
        'requireExplicitFinancingOnRollover: true\nfinancingLongPerLotPerDayUsd: 0.0\n'
        'financingShortPerLotPerDayUsd: -2.0\nfinancingTripleDay: WEDNESDAY\n'
        'marketClosures:\n  - startMs: 1735689600000\n    endMs: 1735772400000\n    reason: "Holiday #1"\n'
    )
    return ["--instruments", str(instruments), "--plan", str(plan)]


def test_config_proof_and_year(config, tmp_path, capsys):
    assert main(config) == 0
    report = json.loads(capsys.readouterr().out)
    assert report["symbols"] == ["XAUUSD"]
    proof = dict(symbol="XAUUSD", split="TRAIN", clock="UTC", calendar="NY_17_V2",
                 instrument_type="CFD", spec_sha256=report["spec_sha256"],
                 start_ms=1736000000000, end_ms=1736086400000)
    p = tmp_path / "proof.json"
    p.write_text(json.dumps(proof))
    assert main(config + ["--proof", str(p)]) == 0
    p.write_text(json.dumps(dict(proof, clock="EU_DST_EET")))
    assert main(config + ["--proof", str(p)]) == 2
    assert main(config + ["--train-start-ms", "1767225600000", "--train-end-ms", "1767312000000"]) == 2


@pytest.mark.parametrize("contents", [b"clock: UTC\nclock: US_DST_EET\n", b"root: &alias\n",
                                      b"root:\n    bad: unsupported indent\n"])
def test_rejects_unsupported_yaml(contents):
    with pytest.raises(ValueError):
        parse_config(contents)


def test_reports_placeholders_and_diagnostic(config, tmp_path, capsys):
    sample = tmp_path / "sample.tsv"
    sample.write_text("<DATE>\t<TIME>\t<BID>\t<ASK>\n2025.01.06\t00:00:00\t2000\t2001\n2025.07.04\t21:00:00\t2000\t2001\n")
    assert main(config + ["--sample-ticks", str(sample)]) == 0
    assert json.loads(capsys.readouterr().out)["clock_verification"]["status"] == "DIAGNOSTIC_ONLY"
    path = Path(config[-1])
    path.write_text(path.read_text().replace("WEDNESDAY", "REVIEW_TRIPLE_DAY"))
    assert main(config) == 2
    assert "plan.financingTripleDay" in capsys.readouterr().out

@pytest.mark.parametrize(("fmt", "sample_text"), [
    ("generic_utc", "timestamp,bid,ask\n2025-01-06T00:00:00Z,2000,2001\n"),
    ("dukascopy", "Gmt time,Ask,Bid,AskVolume,BidVolume\n2025.01.06 00:00:00.000,2001,2000,1,1\n"),
    ("exness", 'provider,symbol,timestamp,bid,ask\n"Exness","XAUUSD","2025-01-06 00:00:00.000Z",2000,2001\n'),
])
def test_clock_sample_external_formats(config, tmp_path, capsys, fmt, sample_text):
    sample = tmp_path / "sample.csv"
    sample.write_text(sample_text)
    opts = ["--sample-ticks", str(sample), "--sample-format", fmt]
    assert main(config + opts) == 0
    diag = json.loads(capsys.readouterr().out)["clock_verification"]
    assert diag["sample_format"] == fmt
    assert diag["utc_hours"]["winter"]["monday_first"] == [0]
    assert main(config + opts + ["--clock", "US_DST_EET"]) == 2
