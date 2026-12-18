"""Route a legacy script path to the renamed research project."""
from pathlib import Path
import runpy
import sys


def main(name: str) -> None:
    project = Path(__file__).resolve().parents[1] / "research-python"
    sys.path.insert(0, str(project))
    runpy.run_path(str(project / name), run_name="__main__")
