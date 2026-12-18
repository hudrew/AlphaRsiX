"""Checkout-local research CLI; only the chosen module is loaded."""
from pathlib import Path
import runpy
import sys

COMMANDS = {
    'build-calendar-impact': 'alpharsix_research.evaluation.build_calendar_impact',
    'calibrate-profiles': 'alpharsix_research.evaluation.calibrate_profiles',
    'cross-asset-shadow': 'alpharsix_research.evaluation.cross_asset_shadow',
    'evolve': 'alpharsix_research.factors.evolve',
    'export-dialogue-mql5': 'alpharsix_research.evaluation.export_dialogue_mql5',
    'export-mt5-train': 'alpharsix_research.data.export_mt5_train',
    'factor-harness': 'alpharsix_research.factors.factor_harness',
    'fetch-ticks': 'alpharsix_research.data.fetch_ticks',
    'fit-forecast-confidence': 'alpharsix_research.evaluation.fit_forecast_confidence',
    'freeze-ea-baseline': 'alpharsix_research.evaluation.freeze_ea_baseline',
    'ingest-ticks': 'alpharsix_research.data.ingest_ticks',
    'mt5-tester-baseline': 'alpharsix_research.evaluation.mt5_tester_baseline',
    'package-dev-bundle': 'alpharsix_research.runtime.package_dev_bundle',
    'pilot-tools': 'alpharsix_research.runtime.pilot_tools',
    'power-alpha': 'alpharsix_research.evaluation.power_alpha',
    'prepare-train-partition': 'alpharsix_research.data.prepare_train_partition',
    'register-demo': 'alpharsix_research.runtime.register_demo',
    'replay-tick-window': 'alpharsix_research.replay.replay_tick_window',
    'research': 'alpharsix_research.replay.research',
    'research-preflight': 'alpharsix_research.runtime.research_preflight',
    'slippage-calibrator': 'alpharsix_research.evaluation.slippage_calibrator',
    'strategy-miner': 'alpharsix_research.factors.strategy_miner',
    'sweep-validation': 'alpharsix_research.evaluation.sweep_validation',
    'train-registrar': 'alpharsix_research.data.train_registrar',
    'trial-review': 'alpharsix_research.factors.trial_review',
    'validate-research-config': 'alpharsix_research.data.validate_research_config',
    'worker': 'alpharsix_research.runtime.worker',
}


def main():
    args = sys.argv[1:]
    if args == [] or args[0] in {"-h", "--help"}:
        print("usage: research_cli.py COMMAND [ARGS ...]")
        print("commands: " + ", ".join(COMMANDS))
        return 0
    command, *rest = args
    if command not in COMMANDS:
        print(f"Unknown research command: {command}", file=sys.stderr)
        return 2
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    sys.argv[1:] = rest
    runpy.run_module(COMMANDS[command], run_name="__main__", alter_sys=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
