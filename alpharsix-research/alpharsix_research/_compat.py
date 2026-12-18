"""Bridge root script names to the corresponding canonical modules."""
from importlib import import_module
from runpy import run_module
import sys


def run_legacy(name: str, target: str) -> None:
    if name == "__main__":
        run_module(target, run_name="__main__", alter_sys=True)
    else:
        # Keep one module object so both import paths share state, class identities, and test patches.
        sys.modules[name] = import_module(target)
