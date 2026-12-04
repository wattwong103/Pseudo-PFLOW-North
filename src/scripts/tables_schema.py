#!/usr/bin/env python3
"""
tables_schema.py -- the "ppflow_tables_v1" release layout: its tables, columns and code tables.

WHAT IT HOLDS
  ppflow_tables_v1/schema.engine.json     tables, key columns and columns (name, type, unit, nullable)
                                          of a release the engine writes
  ppflow_tables_v1/schema.converted.json  the same columns; more of them nullable, for a release
                                          converted from an older layout
  ppflow_tables_v1/codes.json             the engine's code tables: mode, purpose, labor, gender
                                          (src/pseudo/res/E*.java), day_type (src/pt/MotifAnalyzer.java
                                          getType), place_kind, role, car_role, anchor_type
  These bundled copies are the reference: a release's own schema.json and codes.json are copies
  of them, not a source of truth.

DAY TYPE
  Places are told apart by point: two stays are one place when their longitude and latitude are
  equal as parsed numbers. Each stay gets a place number 1, 2, 3, ... in order of first appearance,
  with no gaps; stays in a row at one place count once; a day is closed when its last place is its
  first. That list goes through MotifAnalyzer.getType (North's ruling of 4 Dec 2026).

CELLS
  parse_cell reads one CSV cell by its column: "int" is an optional minus sign and digits with no
  leading zero ("0" itself is allowed); "float" is a plain decimal number, optionally with an
  exponent, never nan or inf; "str" is the text as written. Empty text is None in a nullable column
  and an error otherwise. No surrounding spaces, no "+" sign, no digit separators.

Pure stdlib.
"""
import json
import math
import re
from pathlib import Path

LAYOUT = "ppflow_tables_v1"
TABLES = ("households", "persons", "days", "stays", "trips", "legs", "offers")
PROFILES = ("engine", "converted")

_DIR = Path(__file__).parent / LAYOUT
_INT = re.compile(r"-?(?:0|[1-9][0-9]*)")
_FLOAT = re.compile(r"-?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][-+]?[0-9]+)?")


def _load(name):
    with open(_DIR / name, encoding="utf-8") as f:
        return json.load(f)


def load_schema(profile: str) -> dict:
    """Return the bundled schema of one profile, "engine" or "converted"."""
    if profile not in PROFILES:
        raise ValueError(f"unknown schema profile {profile!r}; expected one of {PROFILES}")
    return _load(f"schema.{profile}.json")


def load_codes() -> dict:
    """Return the bundled code tables (codes.json)."""
    return _load("codes.json")


def parse_cell(text: str, column: dict):
    """Read one cell as its column's type: int, float, str, or None for empty text in a nullable column."""
    name, kind = column["name"], column["type"]
    if text == "":
        if column["nullable"]:
            return None
        raise ValueError(f"column {name}: empty value in a column that is not nullable")
    if kind == "int":
        if not _INT.fullmatch(text):
            raise ValueError(f"column {name}: {text!r} is not a whole number")
        return int(text)
    if kind == "float":
        if not _FLOAT.fullmatch(text):
            raise ValueError(f"column {name}: {text!r} is not a number")
        value = float(text)
        if not math.isfinite(value):
            raise ValueError(f"column {name}: {text!r} is not a finite number")
        return value
    if kind == "str":
        return text
    raise ValueError(f"column {name}: unknown type {kind!r}")
