"""Compatibility entry point; prefer research-python/check_pg.py."""
from _compat_entry import main

if __name__ == "__main__":
    main("tests/integration/postgres/check_pg.py")
