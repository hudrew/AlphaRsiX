import hashlib
import json

import pytest

from alpharsix_research.evaluation.calibrate_profiles import DAY, PROFILES, _folds, _score, _select_rows, main
from tests.data.test_train_registrar import files, main as registrar_main


def test_fold_train_only_selection_is_not_reversed_by_dev_oos():
    horizon = 60_000
    start = DAY
    end_train = 7 * DAY
    start_oos = 8 * DAY
    end_oos = 14 * DAY

    def rows(start, result):
        return [(start + d * DAY + i * 2 * horizon,
                 start + d * DAY + i * 2 * horizon + horizon, result, result - 1)
                for d in range(5) for i in range(4)]

    groups = {"BASELINE": rows(start, 2) + rows(start_oos, 99),
              "ADJUSTED": rows(start, 4) + rows(start_oos, -10)}
    out, = _score(groups, [[start, end_train, start_oos, end_oos]], horizon)
    assert out["chosen"] == "ADJUSTED"
    assert out["dev_oos"]["stress_net_bps"] == -11
    assert out["dev_oos_baseline"]["stress_net_bps"] == 98
    assert _score({"BASELINE": groups["BASELINE"][:3]},
                  [[start, end_train, start_oos, end_oos]], horizon)[0]["chosen"] is None


def test_purge_and_holdout_boundary():
    receipt = {"horizon_ms": 60_000, "folds": [[DAY, 7*DAY, 8*DAY, 14*DAY],
                                             [DAY, 14*DAY, 15*DAY, 21*DAY]]}
    _folds(receipt, {"start_ms": DAY, "end_ms": 21*DAY})
    with pytest.raises(ValueError, match="outside TRAIN"):
        _folds(receipt, {"start_ms": DAY, "end_ms": 21*DAY-1})
    receipt["folds"][1][2] = 14*DAY+1
    with pytest.raises(ValueError, match="embargo"):
        _folds(receipt, {"start_ms": DAY, "end_ms": 22*DAY})
    assert PROFILES["EURGBP"] == "MEAN_REVERTING_CROSS"


def test_replay_horizon_cost_and_checksum(tmp_path):
    path = tmp_path / "rows.jsonl"
    row = dict(candidate="BASELINE", issue_ms=120_000, input_available_ms=110_000,
               maturity_ms=180_000, net_bps=1, stress_net_bps=0)
    proof = {"start_ms": 100_000, "end_ms": 250_000}

    def put(rows):
        path.write_text("\n".join(map(json.dumps, rows)))
        return {"rows_sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
                "candidates": {"BASELINE": {}, "ALT": {}}}

    receipt = put([row])
    assert len(_select_rows(path, receipt, proof, 60_000)["BASELINE"]) == 1
    path.write_text("tampered")
    with pytest.raises(ValueError, match="signed DEV"):
        _select_rows(path, receipt, proof, 60_000)
    for rows in ([row, row], [dict(row, input_available_ms=125_000)],
                 [dict(row, stress_net_bps=2)], [dict(row, maturity_ms=181_000)]):
        with pytest.raises(ValueError, match="Noncausal"):
            _select_rows(path, put(rows), proof, 60_000)


def test_cli_rejects_registered_synthetic_before_reading_replay(files, tmp_path, capsys):
    _, _, _, sign, verify = files
    if not __import__("shutil").which("openssl"):
        pytest.skip("OpenSSL unavailable")
    assert registrar_main(["sign", *sign]) == 0
    evidence = tmp_path / "evidence"
    evidence.mkdir()
    with pytest.raises(SystemExit) as exc:
        main([*verify, "--evidence-dir", str(evidence)])
    assert exc.value.code == 2
    assert "Synthetic or fixture TRAIN evidence" in capsys.readouterr().err
