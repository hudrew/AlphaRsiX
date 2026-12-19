# DEV-only InstrumentProfile walk-forward review

> **Archived (2026-12-19)**: The `alpharsix-research/tools/research_cli.py calibrate-profiles` CLI was retired in commit `b645107` along with the standalone `alpharsix-research/` directory. Retained for historical methodology and receipt schema reference only.

This is an offline comparison tool, not a data exporter, parameter publisher, or
production approval. Run it per instrument (XAUUSD first; EURUSD, USDJPY,
GBPJPY, and EURGBP use their own evidence; EURGBP covers MEAN_REVERTING_CROSS).
Do not give it the HOLDOUT directory.

```bash
uv run --project alpharsix-research --frozen python alpharsix-research/tools/research_cli.py calibrate-profiles \
  --symbol XAUUSD --train-dir /private/train --instruments /private/instruments.yaml \
  --public-key /private/registrar.pub.der --evidence-dir /private/dev-review
```

* TRAIN must pass the existing independent registrar signature, byte hashes,
  and boundary checks. DEV evidence must be separate from TRAIN. Use the
  pinned registrar public key from trusted storage, outside both input trees.
* Supply `<symbol>.dev.json`, its 64-byte detached Ed25519 signature
  `<symbol>.dev.json.sig`, and `<symbol>.dev.jsonl`. Independent review must
  attest the canonical evaluator output and costs; signing the receipt is an
  offline registrar action, not done by this tool. Sign the raw UTF-8 receipt
  bytes with prefix `AlphaRsiX/DEV-PROFILE-REPLAY/v1` and a newline.
* Receipt fields: `schema:1`, `symbol`, `profile`, `partition:"DEV"`,
  `train_proof_sha256` (exact signed TRAIN JSON bytes), `cost_reviewed:true`,
  `rows_sha256`, `horizon_ms`, `candidates` (explicit candidate setting
  map including BASELINE), and `folds` (ordered UTC-ms arrays
  [trainStart, trainEnd, devOosStart, devOosEnd]). The review should verify
  documented bid/ask, commission and slippage inputs and conservative stress
  assumptions before signing. A signature attests evidence; it cannot prove
  the market origin, evaluator implementation, or cost numbers were honest.
* JSONL rows carry `candidate`, `issue_ms`, `input_available_ms`,
  `maturity_ms`, `net_bps`, and `stress_net_bps`. Export only filled,
  non-overlapping trades in execution order per candidate. Input availability
  may not follow issuance; outcomes must mature inside TRAIN and within the
  declared horizon. Keep the exact ordered bytes immutable.
* Fold selection uses only train stress returns; boundary samples are purged
  for a full horizon, and train and inner OOS have at least one horizon of
  embargo. An arm needs 20 non-overlapping scored trades across 5 UTC dates
  for each displayed fold metric. Insufficient metrics remain null; negative
  DEV OOS is shown as-is. Earlier folds may be reused only after outcomes
  mature and never overlap later OOS windows.

Output is a review-only JSON object. It changes no engine YAML, never opens the
independent HOLDOUT, and is not accepted automatically by ProductionEvidenceGate.
Actual instrument tuning remains unverified until independently signed real
replays and reviewed execution costs exist.
