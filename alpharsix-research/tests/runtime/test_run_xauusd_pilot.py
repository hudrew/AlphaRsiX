"""Exercise real-mode shell preflight without running Docker or accessing a broker."""
from pathlib import Path
import os
import shutil
import subprocess
import sys

import pytest


ROOT = Path(__file__).resolve().parents[3]
pytestmark = pytest.mark.skipif(sys.platform != "linux" or not shutil.which("bash"),
                                reason="Pilot is a Linux/WSL entry point")


@pytest.fixture
def pilot(tmp_path):
    fake_home = tmp_path / "home"
    bin_dir = fake_home / ".local/bin"
    bin_dir.mkdir(parents=True)
    fake_venv = tmp_path / "venv"
    (fake_venv / "bin").mkdir(parents=True)
    (fake_venv / "bin/python").symlink_to(sys.executable)

    def shim(name, script):
        p = bin_dir / name
        p.write_text("#!/usr/bin/env bash\n" + script + "\n")
        p.chmod(0o700)

    shim("uv", '[[ "$1" == sync ]]')
    docker_marker = tmp_path / "docker_called"
    shim("docker", 'touch "$TEST_DOCKER_MARKER"; exit 99')
    env = dict(os.environ, HOME=str(fake_home), UV_PROJECT_ENVIRONMENT=str(fake_venv),
               TEST_DOCKER_MARKER=str(docker_marker))
    env.pop("ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY", None)

    key = tmp_path / "registrar.der"
    key.write_bytes(b"TEST KEY: INVALID BY DESIGN")
    train = tmp_path / "train"
    train.mkdir()
    config = tmp_path / "config"
    config.mkdir()
    default = ROOT / "alpharsix/test-fixtures/config"
    shutil.copyfile(default / "instruments.yaml", config / "instruments.yaml")

    def run(out, plan=None, **override):
        return subprocess.run(["bash", ROOT / "alpharsix-research/tools/run_xauusd_pilot.sh",
                               "--train-dir", train, "--config-dir", config, "--out-dir", out,
                               "--lab-image", "test-forbidden", "--plan", plan or default / "xauusd-pilot.yaml"],
                              text=True, capture_output=True, env=dict(env, **override), timeout=20)

    return run, key, train, docker_marker, default


def test_real_preflight_requires_key_and_rejects_key_inside_train(pilot, tmp_path):
    run, key, train, docker_marker, _ = pilot
    out = tmp_path / "out"
    assert run(out).returncode == 2
    local_key = train / key.name
    shutil.copyfile(key, local_key)
    p = run(out, ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY=str(local_key))
    assert p.returncode == 2 and "key must be outside" in p.stderr
    p = run(train / "out", ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY=str(key))
    assert p.returncode == 2 and "output must be outside TRAIN" in p.stderr
    assert not docker_marker.exists() and not out.exists()


def test_real_preflight_reads_key_env_and_reaches_registrar_with_default_engine(pilot, tmp_path):
    run, key, _, docker_marker, default = pilot
    out = tmp_path / "out"
    p = run(out, ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY=str(key))
    # A real registrar invocation must reject an unsigned directory; no Java may start.
    assert p.returncode != 0 and "TRAIN_REGISTRAR_REJECTED:" in p.stderr, p.stderr
    engine = "alpharsix-engine-default.yaml"
    assert (out / ".config_stage" / engine).read_bytes() == (default / engine).read_bytes()
    assert not docker_marker.exists()


@pytest.mark.skipif(not shutil.which("openssl"), reason="OpenSSL unavailable")
def test_verified_fixture_passes_real_pilot_preflight_to_isolated_runner(pilot, tmp_path):
    from alpharsix_research.io_utils import sha256_file, write_json_utf8
    from alpharsix_research.data.train_registrar import main as registrar

    run, _, train, docker_marker, _ = pilot
    spec = tmp_path / "config/instruments.yaml"
    plan = tmp_path / "fixture-plan.yaml"
    plan.write_text("""---
symbols:
- "XAUUSD"
clock: UTC
calendar: NY_17_V2
instrumentType: CFD
feeModel: PER_LOT
marketClosures:
- startMs: 1735776000000
  endMs: 1735779600000
""", encoding="utf-8")
    quotes = train / "XAUUSD.csv"
    quotes.write_text("<DATE>\t<TIME>\t<BID>\t<ASK>\t<LAST>\t<VOLUME>\n"
                      "2025.01.06\t00:00:00.000\t2680.11\t2680.42\t0\t0\n", encoding="utf-8")
    write_json_utf8(train / "XAUUSD.json", dict(
        split="TRAIN", kind="ORIGINAL_BID_ASK", symbol="XAUUSD", venue="TEST_FIXTURE",
        source="SYNTHETIC_TEST_FIXTURE", license="test-fixture-only", clock="UTC",
        calendar="NY_17_V2", instrument_type="CFD", broker_symbol="XAUUSD.s",
        start_ms=1736121600000, end_ms=1736125200000, holdout_start_ms=1736125200000,
        sha256=sha256_file(quotes), spec_sha256=sha256_file(spec), warmup_sha256={}))
    keys = tmp_path / "temporary-test-keys"
    assert registrar(["keygen", "--out-dir", str(keys)]) == 0
    assert registrar(["sign", "--train-dir", str(train), "--symbol", "XAUUSD",
                      "--instruments", str(spec), "--private-key", str(keys / "registrar.priv.pem")]) == 0
    result = run(tmp_path / "out", plan=plan, ALPHARSIX_TRAIN_REGISTRAR_PUBLIC_KEY=str(keys / "registrar.pub.der"))
    # Only the local mock runner returned 99. No Docker container or real research run started.
    assert result.returncode == 99 and docker_marker.exists(), result.stderr
