# fixture_webapi_generate: a tiny city for the routed trip step

Input of `pseudo.gen.WebApiGenerateOfflineTest`, which runs `TripGenerator_WebAPI_refactor.generate()` against a
loopback stub of the route service (`LoopbackRouteServiceStub`) and compares the trip and trajectory files with
`golden/`. Hand-made: no row comes from a real input file, and no person is real. The city code (13101) and the
coordinate box (lon 139.70 to 139.80, lat 35.65 to 35.72) follow `fixture_v33`; the city row is copied from it.
This folder is separate so that changes to `fixture_v33` cannot move these golden files.

The folder is `-text` in git (`.gitattributes`): the golden files keep LF line ends on every platform.

## Files, in the layout `main()` reads

| File | Format | Contents |
|---|---|---|
| `city_boundary.csv` | `DataAccessor.loadCityData` | city 13101 (the generator never reads it; `main()` loads it) |
| `base_station.csv` | `DataAccessor.loadLocationData` | 4 stations: the stop precheck's network |
| `network/railnetwork.tsv` | `network.RailLoader` | 4 nodes (8001 to 8004), 3 links, a line A, M, (8003), W |
| `network/drm_13.tsv` | `network.DrmLoader` | 11 nodes (9001 to 9011), 13 two-way links, road class 5 |
| `activity/13/person_13101.csv` | `PersonAccessor.loadActivity` | 7 persons, no header |
| `routes/index.csv` | the stub | the answer to each query, by its exact end points |
| `routes/*.ndjson` | the service's answer | candidate routes, one JSON object per line, CRLF |
| `golden/switches_off/`, `golden/tour/`, `golden/vot_scaling/` | the writers' output | trip and trajectory files of the three golden runs |

Link lengths are great-circle lengths rounded to metres. Every activity point and stop has one clearly nearest road
or rail node, and every shortest path wins by at least 300 m, so no tie decides a route.

## Places

| Name | lon, lat | Nearest road node | Station within 1 km |
|---|---|---|---|
| H_A (home of 1) | 139.7110, 35.6600 | 9001, 90 m | A, 351 m |
| H_C (home of 3) | 139.7120, 35.6605 | 9001, 189 m | A, 246 m |
| W (work, school) | 139.7550, 35.6800 | 9004, 90 m | W, 293 m |
| H_F (home of 6) | 139.7350, 35.6720 | 9003, 379 m | M, 287 m |
| H_B (home of 2) | 139.7705, 35.7095 | 9008, 72 m | none |
| S (school of 2) | 139.7770, 35.7135 | 9009, 56 m | none |
| SH (shop) | 139.7950, 35.6950 | 9010, 143 m | E, 480 m |
| H_E (home of 5) | 139.7020, 35.7150 | none within 3 km (4.5 km) | none |
| H_D (home of 4 and 7) | 139.7400, 35.7000 | (not routed) | none |

H_A and H_C share the route cache's 0.005-degree cell.

## Persons and what the engine decides

The test sets `car.13=1` (owners: age 20 and over), `bike.13=0`, `car.availability=0` and one thread. Value of time
1000 yen/h. Costs in yen, from the engine's formulas.

| Person | Day | Switches off | `tour.enabled=true` |
|---|---|---|---|
| 1, 45, worker, car | H_A, W 09:00, H_A 18:00 | to work: bus then rail (346.7) beats car (374.9); home: the answer is 11024, car (374.9) beats walk (1508.8). The car is stranded at home | car both ways: 749.8 beats rail then walk, 1855.5 |
| 2, 16, pupil, no car | H_B, S 08:00, S 15:00, SH 16:30, H_B 18:30 | walk (736 m, under 1 km: no query); no move; walk and walk (no stop near S or H_B: precheck skip) | the same |
| 3, 70, no labour, car | H_C, W 09:30, H_C 19:00 | as person 1, both answers from the cache (same cells, same 2-hour windows), so the rail trip starts at person 1's home | as person 1 |
| 4, 50, jobless | H_D all day | one stay row | the same |
| 5, 30, worker, car | H_E, W 09:00, H_E 18:00 | no road route (H_E is 4.5 km from the roads) and no stop near H_E: mode 0 both ways | no feasible tour: decided leg by leg (1 fallback) |
| 6, 17, pupil, no car | H_F, W 08:00, H_F 16:00 | rail (300 and 316.7) beats walk (681.5) | the same |
| 7, 25, worker, car | H_D, a work place at NaN, NaN 09:00, H_D 18:00 | no route request for a non-finite end point (2 skips): mode 0 both ways | no feasible tour (a second fallback) |

`vot.scaling=true` with `vot.labor.WORKER=2.0` and `vot.purpose.SCHOOL=0.2` (golden `vot_scaling/`, cost log on): each
tour is costed at the labour factor times the factor of its main purpose (the first non-HOME purpose with the highest
factor). Person 1 (2000 yen/h): car 499.8 beats bus then rail 513.3, both ways by car, so no car is stranded but
person 3's. Person 6 (200 yen/h): walk 136.3 beats rail 180 and 183.3. Person 2's tour (SCHOOL 0.2, FREE 1.0,
SHOPPING 1.0) is costed at FREE, 1000 yen/h. Persons 3, 4, 5 and 7 as with the switches off.

Route service: one session, and four `GetMixedRoute` queries in every run with the route cache on: H_A to W at
09:00, W to H_A at 18:00, H_F to W at 08:00, W to H_F at 16:00. The last two rows of `routes/index.csv` serve the
run with the cache off (`routeCache.maxEntries=0`), which also asks for person 3's legs; they give person 3 person 1's
answers, so that run writes the same files as the switches-off run.

Answers (`routes/`): H_A to W has three candidates. A walk with no station and no fare is dropped; rail only (fare
160, 15 min, 3 stations) scores 410; bus then rail (fare 180, 10 min, 4 stations) scores 346.7 and is kept. The
transit-selection test ranks these two by each `api.transit.selection` rule. H_F to W has a two-station candidate
with fare 0, which is dropped, and rail only at 300. W to H_F is rail only. W to H_A is `11024`.

## The golden files pin today's behaviour, flaws included

They were written by the engine as of `b9a4934` (no commit on this test's branch changes it) and checked by hand
against the code. Known flaws they show; the ids are those of the flaw register, which lives in the PFLOW workspace
outside this repository (`10_people/docs/2026-12-03-engine-flaw-register.md`):

- R7: person 3's rail trip row starts at person 1's home, from the cached answer.
- R10, R11: persons 1 and 3's rail trip departs after it arrives (09:11 against 09:00, 09:41 against 09:30). The
  first leg's departure is moved forward by its own time, and the bus leg is timed at walking speed.
- N1: the walk transfer after the bus run is written as a bus leg.
- R14: the trajectory points of person 2's non-moving leg and persons 5 and 7's no-route legs are stamped seconds
  after midnight (seconds passed as milliseconds).
- M1: person 5's second row is a mode-0 row at W, a place person 5 never reached.
- Not in the register: person 7's NaN work place reaches the output. The engine sends no route request for it
  (C3), but writes a trip row from NaN to NaN and two trajectory points at NaN, NaN.
- Not in the register: person 4's two stay points are written twice (`process()` adds the point list to the person
  twice when the day has one activity).

A fix to any of these changes the golden files; that is the point. Rewrite them as the test's class comment says,
and review the diff.
