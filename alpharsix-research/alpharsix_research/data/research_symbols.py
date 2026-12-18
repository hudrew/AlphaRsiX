"""Shared canonical research symbol grammar (safe as a filename stem)."""

import re

SYMBOL = re.compile(r"[A-Z0-9][A-Z0-9._-]{1,23}")
