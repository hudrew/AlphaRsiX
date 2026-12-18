"""Compatibility entry point for the contract check."""
from pathlib import Path
import runpy

if __name__ == "__main__":
    target = Path(__file__).resolve().parent / "tests/contracts/check_contracts.py"
    runpy.run_path(str(target), run_name="__main__")
