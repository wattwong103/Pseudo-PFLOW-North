"""The engine's straight-line distance, ported for the ppflow_tables_v1 checker.

Same formula as jp.ac.ut.csis.pflow.geom2.DistanceUtils.distance(lon0, lat0, lon1, lat1), which the trip
steps import (geom.DistanceUtils, which the activity step imports, is the same code). Five values are
pinned against the engine in src/test/java/pseudo/gen/DistanceUtilsReferenceTest.java. Pure stdlib.
"""
import math

WGS84_EQUATOR_RADIUS_M = 6378137.0
WGS84_ECCENTRICITY_2 = 0.006694379990197585

FORMULA = (
    "Hubeny's formula on the WGS84 ellipsoid (a = 6378137.0 m, e2 = 0.006694379990197585), as in the "
    "engine's jp.ac.ut.csis.pflow.geom2.DistanceUtils.distance: with dy and dx the latitude and longitude "
    "differences in radians and cy the mean latitude in radians, W = sqrt(1 - e2 sin^2 cy), "
    "M = a (1 - e2) / W^3, N = a / W, and straight_m = sqrt((dy M)^2 + (dx N cos cy)^2) metres."
)


def straight_m(lon1: float, lat1: float, lon2: float, lat2: float) -> float:
    """Straight-line metres between two lon/lat points (degrees), as the engine computes it."""
    a = WGS84_EQUATOR_RADIUS_M
    e2 = WGS84_ECCENTRICITY_2
    dy = math.radians(lat1 - lat2)
    dx = math.radians(lon1 - lon2)
    cy = math.radians((lat1 + lat2) / 2.0)
    sc = math.sin(cy)
    w = math.sqrt(1.0 - e2 * sc * sc)
    m = a * (1.0 - e2) / (w * w * w)
    n = a / w
    ym = dy * m
    xn = dx * n * math.cos(cy)
    return math.sqrt(ym * ym + xn * xn)
