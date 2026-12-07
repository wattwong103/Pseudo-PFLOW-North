#!/usr/bin/env python3
"""
make_engine_fixture.py -- write the deterministic hand-made V3.3 engine fixture city.

USAGE
  python3 src/scripts/make_engine_fixture.py <dest>

Writes every input file opened by the four V3.3 steps (population, person facts,
activities, trip step) for two synthetic municipalities 13101 and 13102 in a
made-up prefecture 13:
  - 40 households (30 in 13101, 10 in 13102), household numbers 1..30 and 1..10
  - Every household slot kind (head, spouse, father, mother, child, grandchild, other)
  - Every labour status produced by the population rule (10, 11, 12, 13, 14, 15, 16, 21, 22, 23)
  - One 13-member household (13101_10), plus 3 children in 13101_1 (slot 7 check)
  - Pupil households absent from school/primary_13.csv and school/secondary_13.csv
    (including 13102_3 > 5 km from 13102's primary/secondary schools)
  - 13101 with pre-schools and 13102 with no pre-school, no hospital (Task 9 zero_weights),
    and no restaurant (Task 10 weighted building fallback across two meshes)
  - Shared 3rd-order mesh 53394632 across 13101 and 13102
  - Small 96-slot Markov transition tables and mode table with reachable all-zero rows

Pure stdlib, deterministic, no randomness, no row from any real input file.
Every coordinate lies strictly inside [139.70, 139.80] x [35.65, 35.72].
"""
from __future__ import annotations

import argparse
import csv
import io
import math
from pathlib import Path
import sys
import zipfile

import tables_distance

PURPOSES = (1, 2, 3, 4, 100, 200, 300, 400, 500)
TRANSITIONS = (0, 1, 2, 3, 100, 200, 300, 400, 500)


def _write_csv(path: Path, header: list[str] | None, rows: list[list[object]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="") as f:
        writer = csv.writer(f, lineterminator="\n")
        if header is not None:
            writer.writerow(header)
        for row in rows:
            writer.writerow([str(v) for v in row])


def _make_household_row(
    hh_num: int,
    gcode: str,
    family_type: int,
    lon: float,
    lat: float,
    *,
    head: tuple[int, int] | None = None,
    spouse: tuple[int, int] | None = None,
    father_age: int | None = None,
    mother_age: int | None = None,
    children: list[tuple[int, int]] | None = None,
    grandchildren: list[tuple[int, int]] | None = None,
    others: list[tuple[int, int]] | None = None,
) -> list[str]:
    """Build a 77-column kajiwara-format household row (indices 0..76)."""
    cols = [""] * 77
    cols[0] = str(hh_num)
    cols[1] = gcode[:2]
    cols[2] = gcode
    cols[8] = "1"
    cols[9] = str(family_type)
    if head is not None:
        cols[13], cols[14] = str(head[0]), str(head[1])
    if spouse is not None:
        cols[15], cols[16] = str(spouse[0]), str(spouse[1])
    if father_age is not None:
        cols[18] = str(father_age)
    if mother_age is not None:
        cols[20] = str(mother_age)
    for idx, (g, a) in enumerate((children or [])[:9]):
        base = 21 + idx * 2
        cols[base], cols[base + 1] = str(g), str(a)
    for idx, (g, a) in enumerate((grandchildren or [])[:9]):
        base = 39 + idx * 2
        cols[base], cols[base + 1] = str(g), str(a)
    for idx, (g, a) in enumerate((others or [])[:9]):
        base = 57 + idx * 2
        cols[base], cols[base + 1] = str(g), str(a)
    cols[75] = f"{lon:.7f}"
    cols[76] = f"{lat:.7f}"
    return cols


def _household_header() -> list[str]:
    return [f"col_{i}" for i in range(77)]


def _build_13101_households() -> list[list[str]]:
    rows: list[list[str]] = []
    # 1: head + spouse + 3 children (third child sits at slot 7)
    rows.append(_make_household_row(
        1, "13101", 3, 139.7265000, 35.6845000,
        head=(1, 207), spouse=(2, 207),
        children=[(1, 202), (2, 201), (1, 200)],
    ))
    # 2: single worker male
    rows.append(_make_household_row(
        2, "13101", 16, 139.7280000, 35.6852000,
        head=(1, 206),
    ))
    # 3: single worker female
    rows.append(_make_household_row(
        3, "13101", 16, 139.7295000, 35.6868000,
        head=(2, 208),
    ))
    # 4: couple + 2 primary-age children (age_code 201 -> 5..9, 202 -> 10..14)
    rows.append(_make_household_row(
        4, "13101", 3, 139.7320000, 35.6885000,
        head=(1, 208), spouse=(2, 207),
        children=[(1, 201), (2, 201), (1, 202)],
    ))
    # 5: pupil household intentionally absent from school/primary_13.csv & secondary_13.csv
    rows.append(_make_household_row(
        5, "13101", 3, 139.7340000, 35.6895000,
        head=(1, 209), spouse=(2, 208),
        children=[(2, 201), (1, 202), (2, 203)],
    ))
    # 6..9: college / junior-college / high-school / young-adult households (203: 15..19, 204: 20..24)
    for hh, lon, lat, g1, c_list in [
        (6, 139.7515000, 35.6765000, 1, [(1, 203), (2, 203), (1, 204)]),
        (7, 139.7530000, 35.6778000, 2, [(2, 203), (1, 203), (2, 204)]),
        (8, 139.7545000, 35.6785000, 1, [(1, 203), (2, 203), (2, 203)]),
        (9, 139.7575000, 35.6802000, 2, [(1, 203), (2, 204), (1, 204)]),
    ]:
        rows.append(_make_household_row(
            hh, "13101", 3, lon, lat,
            head=(g1, 210), spouse=(3 - g1, 209),
            children=c_list,
        ))
    # 10: 13-member extended household covering all 7 slot roles
    rows.append(_make_household_row(
        10, "13101", 12, 139.7585000, 35.6815000,
        head=(1, 209),
        spouse=(2, 208),
        father_age=215,   # 75..79 -> JOBLESS
        mother_age=216,   # 80..84 -> NO_LABOR
        children=[(1, 203), (2, 202), (1, 201), (2, 201), (1, 200)],
        grandchildren=[(2, 200), (1, 200)],
        others=[(1, 205), (2, 214)],
    ))
    # 11..15: retirees, jobless (215), 85+ (217 -> default 85), infants/preschoolers (200)
    rows.append(_make_household_row(
        11, "13101", 2, 139.7600000, 35.6822000,
        head=(1, 215), spouse=(2, 216),
    ))
    rows.append(_make_household_row(
        12, "13101", 16, 139.7612000, 35.6768000,
        head=(2, 217),
    ))
    rows.append(_make_household_row(
        13, "13101", 3, 139.7765000, 35.6930000,
        head=(1, 206), spouse=(2, 206),
        children=[(1, 200), (2, 200), (1, 201)],
    ))
    rows.append(_make_household_row(
        14, "13101", 7, 139.7780000, 35.6945000,
        head=(1, 211), father_age=216, mother_age=215,
    ))
    rows.append(_make_household_row(
        15, "13101", 10, 139.7795000, 35.6965000,
        head=(2, 212), grandchildren=[(1, 201)], others=[(2, 213)],
    ))
    # 16..30: varied households across the three 13101 meshes
    age_cycle = [205, 206, 207, 208, 209, 210, 211, 212, 213, 214, 215, 216, 204, 203, 206]
    for offset, age_code in enumerate(age_cycle):
        hh = 16 + offset
        lon = 139.7260000 + (offset % 5) * 0.0120000
        lat = 35.6770000 + (offset // 5) * 0.0085000
        gender = 1 if offset % 2 == 0 else 2
        extra_children = (
            [(1, 200), (2, 202), (1, 203)] if offset % 4 == 0
            else ([(2, 203), (1, 203)] if offset % 3 == 0 else [])
        )
        spouse = (3 - gender, age_code) if offset % 2 == 0 else None
        ftype = 3 if extra_children and spouse else (4 if extra_children else (2 if spouse else 16))
        rows.append(_make_household_row(
            hh, "13101", ftype, lon, lat,
            head=(gender, age_code),
            spouse=spouse,
            children=extra_children,
        ))
    return rows


def _build_13102_households() -> list[list[str]]:
    rows: list[list[str]] = []
    # 1 & 2: households with several age_code 200 & 201 children so 13102 has PRE_SCHOOL children
    #        (13102 has no pre-school in city_pre_school.csv).
    rows.append(_make_household_row(
        1, "13102", 3, 139.7040000, 35.6530000,
        head=(1, 207), spouse=(2, 207),
        children=[(1, 200), (2, 200), (1, 201), (2, 200)],
    ))
    rows.append(_make_household_row(
        2, "13102", 3, 139.7075000, 35.6555000,
        head=(1, 208), spouse=(2, 206),
        children=[(2, 200), (1, 201), (2, 201)],
    ))
    # 3: pupil household absent from school ref, > 10 km SW of 13102 schools at (139.7950, 35.7150)
    rows.append(_make_household_row(
        3, "13102", 3, 139.7050000, 35.6550000,
        head=(1, 209), spouse=(2, 208),
        children=[(1, 201), (2, 202), (1, 202)],
    ))
    # 4: pupil household present in school ref
    rows.append(_make_household_row(
        4, "13102", 3, 139.7770000, 35.6935000,
        head=(2, 208), spouse=(1, 209),
        children=[(1, 202), (2, 203), (1, 203)],
    ))
    # 5..10: workers, students (203/204), jobless (215), no_labor (216)
    specs = [
        (5, 16, 139.7785000, 35.6950000, (1, 206), None, []),
        (6, 3, 139.7800000, 35.6970000, (2, 210), (1, 211), [(2, 203), (1, 203)]),
        (7, 3, 139.7825000, 35.6980000, (1, 212), (2, 204), [(1, 204), (2, 203)]),
        (8, 16, 139.7085000, 35.6565000, (1, 215), None, []),
        (9, 2, 139.7100000, 35.6572000, (2, 216), (1, 214), []),
        (10, 16, 139.7840000, 35.6988000, (2, 205), None, []),
    ]
    for hh, ftype, lon, lat, head, spouse, children in specs:
        rows.append(_make_household_row(
            hh, "13102", ftype, lon, lat,
            head=head, spouse=spouse, children=children,
        ))
    return rows


def _build_labor_rates() -> list[list[object]]:
    """15 age bands (indices 0..14 = ages 15..89) per (gcode, gender).
    Indices 3..8 (ages 30..59) have worker share 1.0 (Task 3 no_day_off_draw);
    index 12 (75..79) has jobless 1.0; indices 13..14 (80..89) have no_labor 1.0."""
    rows: list[list[object]] = []
    band_shares = [
        (0.50, 0.20, 0.30),  # 0: 15-19
        (0.60, 0.15, 0.25),  # 1: 20-24
        (0.70, 0.15, 0.15),  # 2: 25-29
        (1.00, 0.00, 0.00),  # 3: 30-34
        (1.00, 0.00, 0.00),  # 4: 35-39
        (1.00, 0.00, 0.00),  # 5: 40-44
        (1.00, 0.00, 0.00),  # 6: 45-49
        (1.00, 0.00, 0.00),  # 7: 50-54
        (1.00, 0.00, 0.00),  # 8: 55-59
        (0.55, 0.15, 0.30),  # 9: 60-64
        (0.35, 0.15, 0.50),  # 10: 65-69
        (0.20, 0.20, 0.60),  # 11: 70-74
        (0.00, 1.00, 0.00),  # 12: 75-79
        (0.00, 0.00, 1.00),  # 13: 80-84
        (0.00, 0.00, 1.00),  # 14: 85-89
    ]
    for gcode in ("13101", "13102"):
        for gender in (1, 2):
            for idx, (w, j, n) in enumerate(band_shares):
                age_low = 15 + idx * 5
                rows.append([gcode, gcode[:2], gender, f"{age_low}-{age_low + 4}",
                             f"{w:.4f}", f"{j:.4f}", f"{n:.4f}"])
    return rows


def _build_holiday_rates() -> list[list[object]]:
    """13 rows (indices 0..12) per (pref, gender), percentage working on the day."""
    rows: list[list[object]] = []
    for gender in (1, 2):
        for idx in range(13):
            rate_pct = 70.0 if gender == 1 else 65.0
            rows.append([13, gender, idx, f"{rate_pct:.1f}"])
    return rows


def _build_markov_rows(variant: str) -> list[list[str]]:
    """96 rows (15-min slots 0..95), no header. Includes reachable all-zero state rows at slot 95."""
    rows: list[list[str]] = []
    for slot in range(96):
        hh = (slot * 15) // 60
        mm = (slot * 15) % 60
        cells = [f"{hh:02d}:{mm:02d}"]
        for purpose in PURPOSES:
            if slot == 95 and purpose in (4, 200, 300):
                probs = {t: 0.0 for t in TRANSITIONS}
            elif slot < 24:
                probs = {t: (1.0 if t == 0 else 0.0) for t in TRANSITIONS}
            elif slot in (30, 32, 34) and purpose == 1:
                if variant == "labor":
                    probs = {0: 0.35, 1: 0.0, 2: 0.45, 3: 0.02, 100: 0.06, 200: 0.04, 300: 0.02, 400: 0.04, 500: 0.02}
                elif variant == "student":
                    probs = {0: 0.30, 1: 0.0, 2: 0.02, 3: 0.52, 100: 0.05, 200: 0.03, 300: 0.02, 400: 0.06, 500: 0.0}
                else:
                    probs = {0: 0.50, 1: 0.0, 2: 0.0, 3: 0.0, 100: 0.16, 200: 0.14, 300: 0.10, 400: 0.10, 500: 0.0}
            elif slot in (48, 50) and purpose in (2, 3):
                probs = {0: 0.60, 1: 0.05, 2: 0.0, 3: 0.0, 100: 0.08, 200: 0.17, 300: 0.02, 400: 0.04, 500: 0.04}
            elif slot >= 68 and purpose != 1:
                probs = {0: 0.35, 1: 0.55, 2: 0.0, 3: 0.0, 100: 0.04, 200: 0.03, 300: 0.01, 400: 0.02, 500: 0.0}
            else:
                probs = {0: 0.88, 1: (0.06 if purpose != 1 else 0.0), 2: 0.0, 3: 0.0,
                         100: 0.02, 200: 0.01, 300: 0.01, 400: 0.02 if purpose != 1 else 0.08, 500: 0.0}
            tokens = [str(purpose)]
            for t in TRANSITIONS:
                tokens.append(str(t))
                tokens.append(f"{probs[t]:.4f}")
            cells.append(" ".join(tokens))
        rows.append(cells)
    return rows


def _telepoint_row(row_id: int, gcode: str, lon: float, lat: float) -> list[object]:
    """22-column TelePoint-style row (gcode at col 7, lon at col 20, lat at col 21)."""
    cols: list[object] = ["0"] * 22
    cols[0] = str(row_id)
    cols[7] = gcode
    cols[20] = f"{lon:.7f}"
    cols[21] = f"{lat:.7f}"
    return cols


def _build_mode_rows() -> list[list[object]]:
    """All 576 cells (pt_city 1..2, gender 1..2, age 1..4, dist 2..13, purpose 1,2,5),
    including all-zero rows for (age=1, purpose=1) and reachable (pt_city=2, age=1, dist=2, purpose=5)."""
    rows: list[list[object]] = []
    row_id = 1
    for pt_city in (1, 2):
        for gender in (1, 2):
            for age_code in (1, 2, 3, 4):
                for dist_code in range(2, 14):
                    for purpose_code in (1, 2, 5):
                        if (age_code == 1 and purpose_code == 1) or (
                            pt_city == 2 and age_code == 1 and dist_code == 2 and purpose_code == 5
                        ):
                            walk = bike = rail = bus = drv = pax = mb = 0.0
                        elif dist_code <= 4:
                            walk, bike, bus, drv, pax, mb, rail = 0.55, 0.25, 0.02, 0.08, 0.04, 0.01, 0.05
                        elif dist_code <= 8:
                            walk, bike, bus, drv, pax, mb, rail = 0.15, 0.25, 0.05, 0.18, 0.05, 0.02, 0.30
                        else:
                            walk, bike, bus, drv, pax, mb, rail = 0.02, 0.05, 0.06, 0.28, 0.07, 0.02, 0.50
                        car_total = bus + drv + pax + mb
                        cols: list[object] = [0] * 20
                        cols[0] = row_id
                        cols[1] = pt_city
                        cols[2] = gender
                        cols[3] = age_code
                        cols[4] = dist_code
                        cols[5] = purpose_code
                        cols[12] = f"{rail:.4f}"
                        cols[13] = f"{car_total:.4f}"
                        cols[14] = f"{bus:.4f}"
                        cols[15] = f"{drv:.4f}"
                        cols[16] = f"{pax:.4f}"
                        cols[17] = f"{mb:.4f}"
                        cols[18] = f"{bike:.4f}"
                        cols[19] = f"{walk:.4f}"
                        rows.append(cols)
                        row_id += 1
    return rows


def write_fixture(dest: Path) -> None:
    """Write the complete deterministic V3.3 fixture into dest; refuse if dest exists."""
    dest = Path(dest)
    if dest.exists():
        raise FileExistsError(f"{dest} already exists; the fixture is never overwritten")
    dest.mkdir(parents=True)

    census = dest / "census"
    proc = dest / "processing"

    # 1. Census / population inputs
    _write_csv(census / "kajiwara" / "13101_households.csv", _household_header(), _build_13101_households())
    _write_csv(census / "kajiwara" / "13102_households.csv", _household_header(), _build_13102_households())
    _write_csv(
        census / "pre_labor_rate.csv",
        ["gcode", "pref", "gender", "age_band", "worker", "jobless", "no_labor"],
        _build_labor_rates(),
    )
    _write_csv(
        census / "pre_holiday_rate.csv",
        ["pref", "gender", "age_idx", "work_day_pct"],
        _build_holiday_rates(),
    )
    _write_csv(
        census / "pre_enrollment_rate.csv",
        ["pref", "name", "male_4yr", "female_4yr", "male_2yr", "female_2yr"],
        [[13, "fixture_pref", "0.4000", "0.3500", "0.3500", "0.4000"]],
    )

    # 2. Stations & city boundaries (column 1 uses t/f per real city_boundary.csv and S3 Task 2)
    _write_csv(
        proc / "base_station.csv",
        ["station_id", "lon", "lat"],
        [
            ["ST13101A", "139.7285000", "35.6862000"],
            ["ST13101B", "139.7565000", "35.6795000"],
            ["ST13102A", "139.7815000", "35.6962000"],
            ["ST13102B", "139.7080000", "35.6558000"],
        ],
    )
    _write_csv(
        proc / "city_boundary.csv",
        ["gcode", "daitoshi", "pop", "area", "pop_ratio", "office_ratio", "lon", "lat"],
        [
            ["13101", "t", "250000", "11.6", "21551.7", "48000.0", "139.7530000", "35.6840000"],
            ["13102", "f", "85000", "10.2", "8333.3", "15000.0", "139.7450000", "35.6760000"],
        ],
    )

    # 3. Census OD (both commuter & student, both genders, including work-at-home)
    _write_csv(
        proc / "city_census_od.csv",
        ["origin", "dest", "is_worker", "is_male", "is_home", "volume"],
        [
            ["13101", "13101", "true", "true", "true", 60],
            ["13101", "13101", "true", "true", "false", 320],
            ["13101", "13102", "true", "true", "false", 120],
            ["13101", "13101", "true", "false", "true", 50],
            ["13101", "13101", "true", "false", "false", 260],
            ["13101", "13102", "true", "false", "false", 90],
            ["13102", "13102", "true", "true", "true", 40],
            ["13102", "13102", "true", "true", "false", 180],
            ["13102", "13101", "true", "true", "false", 200],
            ["13102", "13102", "true", "false", "true", 35],
            ["13102", "13102", "true", "false", "false", 150],
            ["13102", "13101", "true", "false", "false", 160],
            ["13101", "13101", "false", "true", "false", 140],
            ["13101", "13102", "false", "true", "false", 60],
            ["13101", "13101", "false", "false", "false", 130],
            ["13101", "13102", "false", "false", "false", 50],
            ["13102", "13102", "false", "true", "false", 90],
            ["13102", "13101", "false", "true", "false", 110],
            ["13102", "13102", "false", "false", "false", 85],
            ["13102", "13101", "false", "false", "false", 105],
        ],
    )

    # 4. Meshes & facilities:
    #    13101 meshes: 53394528, 53394610, 53394632 (shared)
    #    13102 meshes: 53393586, 53394632 (shared)
    #    - 13102 has no hospitals -> HOSPITAL moves in 13102 hit zero_weights (Task 9).
    #    - 13102 has no restaurants while having positive EATING econ weights and buildings in both
    #      53393586 and 53394632 -> EATING moves in 13102 exercise weighted building fallback (Task 10).
    #    - Both 13101 and 13102 have retail shops in shared mesh 53394632 -> shared-mesh isolation (Task 10).
    econ_header = ["mcode", "gcode"] + [f"ec_{i}" for i in range(16)]
    econ_vals_a = [120, 80, 60, 50, 200, 90, 40, 110, 150, 130, 95, 45, 105, 55, 420, 380]
    econ_vals_b = [90, 60, 45, 40, 160, 75, 35, 85, 120, 110, 80, 35, 90, 45, 310, 290]
    econ_vals_shared = [150, 95, 70, 60, 240, 110, 50, 130, 175, 145, 105, 50, 120, 65, 500, 460]
    econ_vals_sw = [70, 50, 35, 30, 130, 65, 30, 70, 95, 85, 60, 25, 75, 35, 220, 200]
    _write_csv(
        proc / "mesh_ecensus.csv",
        econ_header,
        [
            ["53394528", "13101", *econ_vals_a],
            ["53394610", "13101", *econ_vals_b],
            ["53394632", "13101", *econ_vals_shared],
            ["53393586", "13102", *econ_vals_sw],
            ["53394632", "13102", *econ_vals_shared],
        ],
    )

    _write_csv(
        proc / "city_hospital.csv",
        ["gcode", "lon", "lat", "type"],
        [
            ["13101", "139.7290000", "35.6860000", 1],  # 53394528
            ["13101", "139.7550000", "35.6788000", 2],  # 53394610
            ["13101", "139.7805000", "35.6952000", 1],  # 53394632
        ],
    )

    tele_header = [f"c_{i}" for i in range(22)]
    # Raw EPSG:4301 coords chosen in SE quadrant of each mesh so both raw and transformed EPSG:4326 stay in same mesh.
    _write_csv(
        proc / "city_restaurant.csv",
        tele_header,
        [
            _telepoint_row(1, "13101", 139.7345000, 35.6855000),  # -> 53394528
            _telepoint_row(2, "13101", 139.7595000, 35.6775000),  # -> 53394610
            _telepoint_row(3, "13101", 139.7835000, 35.6938000),  # -> 53394632
        ],
    )
    _write_csv(
        proc / "city_retail.csv",
        tele_header,
        [
            _telepoint_row(1, "13101", 139.7350000, 35.6860000),  # -> 53394528
            _telepoint_row(2, "13101", 139.7600000, 35.6780000),  # -> 53394610
            _telepoint_row(3, "13101", 139.7838000, 35.6942000),  # -> 53394632 (13101 shop)
            _telepoint_row(4, "13102", 139.7100000, 35.6528000),  # -> 53393586
            _telepoint_row(5, "13102", 139.7858000, 35.6955000),  # -> 53394632 (13102 shop)
        ],
    )

    _write_csv(
        proc / "city_tatemono.csv",
        ["gcode", "lon", "lat", "capacity"],
        [
            ["13101", "139.7302000", "35.6878000", "450.0"],  # 53394528
            ["13101", "139.7332000", "35.6892000", "320.0"],  # 53394528
            ["13101", "139.7548000", "35.6798000", "520.0"],  # 53394610
            ["13101", "139.7582000", "35.6812000", "380.0"],  # 53394610
            ["13101", "139.7792000", "35.6968000", "600.0"],  # 53394632
            ["13102", "139.7068000", "35.6548000", "280.0"],  # 53393586
            ["13102", "139.7092000", "35.6562000", "240.0"],  # 53393586
            ["13102", "139.7828000", "35.6976000", "350.0"],  # 53394632
        ],
    )

    # 5. Pre-schools (13101 only; 13102 intentionally has none) & schools
    _write_csv(
        proc / "city_pre_school.csv",
        ["gcode", "id", "lon", "lat"],
        [
            ["13101", 101, "139.7310000", "35.6870000"],
            ["13101", 102, "139.7570000", "35.6805000"],
        ],
    )
    _write_csv(
        proc / "city_school.csv",
        ["id", "gcode", "type", "lon", "lat"],
        [
            [1001, "13101", "16001", "139.7315000", "35.6872000"],  # primary
            [1002, "13101", "16002", "139.7555000", "35.6792000"],  # secondary
            [1003, "13101", "16004", "139.7580000", "35.6810000"],  # high school
            [1004, "13101", "16006", "139.7790000", "35.6955000"],  # junior college
            [1005, "13101", "16007", "139.7808000", "35.6968000"],  # college
            [2001, "13102", "16001", "139.7950000", "35.7150000"],  # primary (> 10 km from 13102_3)
            [2002, "13102", "16002", "139.7945000", "35.7145000"],  # secondary (> 10 km from 13102_3)
            [2003, "13102", "16004", "139.7830000", "35.6978000"],  # high school
            [2004, "13102", "16006", "139.7842000", "35.6984000"],  # junior college
            [2005, "13102", "16007", "139.7848000", "35.6990000"],  # college
        ],
    )

    # School reference tables (13101_5 and 13102_1..3 intentionally omitted)
    primary_ref: list[list[object]] = []
    secondary_ref: list[list[object]] = []
    for hh in range(1, 31):
        if hh == 5:
            continue
        primary_ref.append([f"13101_{hh}", "13101", "139.7315000", "35.6872000"])
        secondary_ref.append([f"13101_{hh}", "13101", "139.7555000", "35.6792000"])
    for hh in range(4, 11):
        primary_ref.append([f"13102_{hh}", "13102", "139.7820000", "35.6965000"])
        secondary_ref.append([f"13102_{hh}", "13102", "139.7825000", "35.6970000"])
    _write_csv(proc / "school" / "primary_13.csv", ["household_id", "gcode", "lon", "lat"], primary_ref)
    _write_csv(proc / "school" / "secondary_13.csv", ["household_id", "gcode", "lon", "lat"], secondary_ref)

    # 6. MNL destination-choice parameters
    mnl_rows = [
        [city_type, trans, "-2.50", "0.05", "0.40", "-0.10", "0.02", "0.15", "0.20"]
        for city_type in (1, 2, 3)
        for trans in TRANSITIONS
    ]
    mnl_header = ["city_type", "transition", "b_dist", "b_female", "b_intra", "b_senior", "b_area", "b_pop", "b_office"]
    for name in ("labor_params.csv", "nolabor_params.csv", "student1_params.csv", "student2_params.csv"):
        _write_csv(proc / "mnl" / name, mnl_header, mnl_rows)

    # 7. Mode choice table
    _write_csv(proc / "act_transport.csv", [f"m_{i}" for i in range(20)], _build_mode_rows())

    # 8. Markov chain probability files (no header row)
    markov_specs = [
        ("fixture_trip_labor_male_prob.csv", "labor"),
        ("fixture_trip_labor_female_prob.csv", "labor"),
        ("fixture_trip_nolabor_male_prob.csv", "nolabor"),
        ("fixture_trip_nolabor_female_prob.csv", "nolabor"),
        ("fixture_trip_nolabor_male_senior_prob.csv", "nolabor"),
        ("fixture_trip_nolabor_female_senior_prob.csv", "nolabor"),
        ("fixture_trip_student1_prob.csv", "student"),
        ("fixture_trip_student2_prob.csv", "student"),
    ]
    for filename, variant in markov_specs:
        _write_csv(proc / "markov" / filename, None, _build_markov_rows(variant))

    # 9. Bus stops (KSJ P11-22 GML zip) & rail/road networks (S3 Tasks 9-11)
    _write_bus_stop_zip(proc / "bus_stop" / "P11-22_13_GML.zip")
    _write_rail_network(proc / "network" / "railnetwork.tsv")
    _write_road_networks(proc / "network")


def _write_bus_stop_zip(zip_path: Path) -> None:
    """Write a deterministic synthetic P11-22_13_GML.zip covering fixture clusters A-D
    while leaving distant NE corner (139.7950, 35.7150) > 500 m from any stop."""
    zip_path.parent.mkdir(parents=True, exist_ok=True)
    stops: list[tuple[float, float]] = []
    # Cluster A (13101 NW)
    for lon in (139.7255, 139.7295, 139.7335, 139.7375):
        for lat in (35.6845, 35.6875, 35.6905):
            stops.append((lon, lat))
    # Cluster B (13101 Central)
    for lon in (139.7495, 139.7535, 139.7575, 139.7615):
        for lat in (35.6765, 35.6795, 35.6825):
            stops.append((lon, lat))
    # Cluster C (13101/13102 NE)
    for lon in (139.7740, 139.7780, 139.7820, 139.7860):
        for lat in (35.6930, 35.6960, 35.6990):
            stops.append((lon, lat))
    # Cluster D (13102 SW)
    for lon in (139.7035, 139.7070, 139.7105):
        for lat in (35.6525, 35.6550, 35.6575):
            stops.append((lon, lat))
    # Household 16..30 spread points
    for lon in (139.7265, 139.7385, 139.7505, 139.7625, 139.7745):
        for lat in (35.6775, 35.6860, 35.6945):
            stops.append((lon, lat))

    lines = [
        '<?xml version="1.0" encoding="UTF-8"?>',
        '<ksj:Dataset xmlns:ksj="http://nlftp.mlit.go.jp/ksj/schemas/ksj-app" '
        'xmlns:gml="http://www.opengis.net/gml/3.2">',
    ]
    for idx, (lon, lat) in enumerate(stops, start=1):
        lines.append(f'  <gml:Point gml:id="n{idx}"><gml:pos>{lat:.7f} {lon:.7f}</gml:pos></gml:Point>')
    lines.append("</ksj:Dataset>")
    xml_bytes = ("\n".join(lines) + "\n").encode("utf-8")

    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zinfo = zipfile.ZipInfo("P11-22_13.xml", date_time=(2020, 1, 1, 0, 0, 0))
        zinfo.compress_type = zipfile.ZIP_DEFLATED
        zinfo.external_attr = 0o644 << 16
        zf.writestr(zinfo, xml_bytes)
    zip_path.write_bytes(buf.getvalue())


def _write_rail_network(rail_path: Path) -> None:
    """Write a 9-column WKT railnetwork.tsv connecting the 4 fixture stations along curved lines."""
    rail_path.parent.mkdir(parents=True, exist_ok=True)
    nodes = {
        101: (139.7285000, 35.6862000),  # ST13101A
        102: (139.7565000, 35.6795000),  # ST13101B
        103: (139.7815000, 35.6962000),  # ST13102A
        104: (139.7080000, 35.6558000),  # ST13102B
        105: (139.7420000, 35.6835000),  # mid-line bend node
    }
    segments = [
        (1, 104, 101, (139.7160000, 35.6730000)),
        (2, 101, 105, (139.7350000, 35.6870000)),
        (3, 105, 102, (139.7495000, 35.6785000)),
        (4, 102, 103, (139.7695000, 35.6850000)),
    ]
    out_lines: list[str] = []
    for gid, u, v, (mx, my) in segments:
        x0, y0 = nodes[u]
        x1, y1 = nodes[v]
        poly_len = (
            tables_distance.straight_m(x0, y0, mx, my)
            + tables_distance.straight_m(mx, my, x1, y1)
        )
        length = round(poly_len * 1.05, 1)
        wkt = f"LINESTRING ({x0:.7f} {y0:.7f}, {mx:.7f} {my:.7f}, {x1:.7f} {y1:.7f})"
        out_lines.append(
            f"{gid}\t{u}\t{v}\t{length:.1f}\t{x0:.7f}\t{y0:.7f}\t{x1:.7f}\t{y1:.7f}\t{wkt}"
        )
    rail_path.write_text("\n".join(out_lines) + "\n", encoding="utf-8", newline="\n")


def _write_road_networks(net_dir: Path) -> None:
    """Write connected 13-column DRM TSV files drm_{11,12,13,14}.tsv meeting at shared border nodes."""
    net_dir.mkdir(parents=True, exist_ok=True)
    nx, ny = 9, 7
    coords: dict[int, tuple[float, float]] = {}
    for iy in range(ny):
        for ix in range(nx):
            nid = 13000 + iy * 10 + ix
            lon = round(139.7040000 + ix * 0.0115000, 7)
            lat = round(35.6520000 + iy * 0.0110000, 7)
            coords[nid] = (lon, lat)

    by_pref: dict[str, list[str]] = {"11": [], "12": [], "13": [], "14": []}
    gid = 50000

    def add_edge(pref: str, u: int, v: int, edge_gid: int) -> str:
        x0, y0 = coords[u]
        x1, y1 = coords[v]
        chord = tables_distance.straight_m(x0, y0, x1, y1)
        length = int(math.ceil(chord * 1.12)) + 2
        wkt = f"LINESTRING ({x0:.7f} {y0:.7f}, {x1:.7f} {y1:.7f})"
        row = f"{edge_gid}\t{u}\t{v}\t{length}\t2\t2\t1\t4\t0\t0\t0\t0\t{wkt}"
        by_pref[pref].append(row)
        return row

    shared_border_row: str | None = None
    for iy in range(ny):
        for ix in range(nx):
            u = 13000 + iy * 10 + ix
            if ix + 1 < nx:
                v = 13000 + iy * 10 + (ix + 1)
                gid += 1
                if iy == ny - 1:
                    pref = "11"
                elif ix + 1 == nx - 1 and iy > 0:
                    pref = "12"
                elif iy == 0:
                    pref = "14"
                else:
                    pref = "13"
                row = add_edge(pref, u, v, gid)
                if iy == ny - 2 and ix == 3 and shared_border_row is None:
                    shared_border_row = row
            if iy + 1 < ny:
                v = 13000 + (iy + 1) * 10 + ix
                gid += 1
                if iy + 1 == ny - 1:
                    pref = "11"
                elif ix == nx - 1:
                    pref = "12"
                elif iy == 0:
                    pref = "14"
                else:
                    pref = "13"
                add_edge(pref, u, v, gid)

    if shared_border_row is not None:
        by_pref["11"].append(shared_border_row)

    for pref, rows in sorted(by_pref.items()):
        (net_dir / f"drm_{pref}.tsv").write_text(
            "\n".join(rows) + "\n", encoding="utf-8", newline="\n"
        )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Write the deterministic V3.3 engine fixture city.")
    parser.add_argument("dest", type=Path, help="target folder (must not already exist)")
    args = parser.parse_args(argv)
    try:
        write_fixture(args.dest)
    except FileExistsError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
    print(args.dest)
    return 0


if __name__ == "__main__":
    sys.exit(main())
