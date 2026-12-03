import pytest

import tables_distance as td
import tables_schema as ts

# The five pairs and metres pinned from the engine in DistanceUtilsReferenceTest.java.
ENGINE_CASES = [
    ((139.741542, 35.682479, 139.775286, 35.687492), 3104.765035),
    ((139.741542, 35.682479, 139.741542, 35.682479), 0.0),
    ((139.0, 35.0, 140.0, 35.0), 91288.169646),
    ((139.0, 35.0, 139.0, 36.0), 110949.759268),
    ((141.35, 43.06, 130.40, 33.59), 1421909.816961),
]


@pytest.mark.parametrize("pair,expected", ENGINE_CASES)
def test_straight_m_matches_the_engine(pair, expected):
    assert abs(td.straight_m(*pair) - expected) < 0.01


def test_same_point_is_exactly_zero():
    assert td.straight_m(139.7, 35.6, 139.7, 35.6) == 0.0


@pytest.mark.parametrize("profile", ts.PROFILES)
def test_both_schemas_carry_the_formula(profile):
    assert ts.load_schema(profile)["straight_m_formula"] == td.FORMULA
