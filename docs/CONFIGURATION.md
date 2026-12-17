# Configuration Guide

## Layered config system

Configuration is loaded by `utils.ConfigLoader` with 4 layers (later wins):

| Priority | File | Location | Committed |
|----------|------|----------|-----------|
| 1 (base) | `config.properties` | `src/main/resources/` | Yes |
| 2 (pref) | `config.pref.<N>.properties` | `src/main/resources/` | Yes |
| 3 (local) | `config.local.properties` | `src/main/resources/` | No (gitignored) |
| 4 (external) | any path via `-Dconfig.file=` | anywhere | No |

Each layer overlays the previous. Only keys present in the later file are overridden; absent keys retain their earlier value.

### Layer 1: Base defaults (`config.properties`)

Committed to the repo. Contains all path roots, markov dataset mappings (pref.1–47), car/bike ownership rates, API endpoints, and model parameter defaults.

### Layer 2: Prefecture overrides (`config.pref.<N>.properties`)

Optional. Create `src/main/resources/config.pref.22.properties` to override any key when running prefecture 22. Loaded only when the generator receives a prefecture argument.

Example — increase walk distance for rural prefecture:

```properties
max.walk.distance=5000
max.destination.search.distance=30000
```

### Layer 3: Machine-local overrides (`config.local.properties`)

Gitignored. Use this for paths and credentials that differ per machine. Copy from the example:

```bash
# Linux
cp src/main/resources/config.local.properties.example src/main/resources/config.local.properties

# Windows
Copy-Item src\main\resources\config.local.properties.windows.example src\main\resources\config.local.properties
```

Then edit with your local paths (use forward slashes on Windows):

```properties
root=/mnt/data/PseudoPFLOW/
inputDir=/mnt/data/PseudoPFLOW/processing/
outputDir=/tmp/pflow_output/
```

### Layer 4: External file (`-Dconfig.file=`)

Highest priority. Pass via Maven or JVM argument:

```bash
mvn exec:java -Dexec.mainClass="pseudo.gen.ActivityGenerator" \
    -Dexec.args="22" \
    -Dconfig.file=/tmp/my_override.properties
```

Useful for CI, batch scripts, or one-off test runs without modifying any committed file.

## Key properties reference

### Paths

| Key | Description | Example |
|-----|-------------|---------|
| `root` | Base data directory | `/data/PseudoPFLOW/` |
| `inputDir` | Input data (processing dataset) | `${root}processing/` |
| `outputDir` | Pipeline output directory | `/tmp/pflow_smoke/` |

### Markov chain datasets

```properties
pref.<N>=markov/<dataset_name>
```

Maps each prefecture (1–47) to a Markov chain calibration dataset. These control activity sequence generation. Current mappings:

| Prefectures | Dataset |
|-------------|---------|
| 1–7 | `markov/asahikawa2002` |
| 8–16 | `markov/tokyo2018` |
| 17–24 | `markov/chukyo2011` |
| 25–47 | `markov/kinki2010` |

### High school table

```properties
student1.includes.high_school.<table set>=true|false
```

Required, one per table set (the value of `pref.<N>`, slashes included, for example `student1.includes.high_school.markov/tokyo2018`). `true` means the set split its student tables by age, so high school pupils read the student1 table; `false` means it split by the survey's two student codes, so they read student2. College and junior college read student2 either way. A missing key or any value but `true` or `false` stops the activity step naming the key. The destination parameters (`mnl/student2_params.csv`) are not affected.

| Table set | Value | Basis |
|-----------|-------|-------|
| `markov/tokyo2018` | `true` | age split; checked on Tokyo 2018 |
| `markov/kinki2010` | `true` | age split, from the builder code and the tables only; no Kinki run has measured it |
| `markov/v2/chukyo2011` | `false` | one student table, so the value has no effect |
| `markov/v2/asahikawa2002` | `false` | split by the two student codes |
| `markov/v2/akita2005` | `false` | split by the two student codes (label inferred from mean age) |
| `markov/v2/kyushu2005` | `false` | split by the two student codes (label inferred from mean age) |

### Vehicle ownership rates

```properties
car.<N>=<rate>    # car ownership rate for prefecture N (0.0–1.0)
bike.<N>=<rate>   # bicycle ownership rate for prefecture N (0.0–1.0)
```

Used by `TripGenerator_WebAPI_refactor` for mode choice probability weighting. Read with null guards — missing keys default to 0.

### API configuration

```properties
api.createSessionURL=https://pflow-api.csis.u-tokyo.ac.jp/webapi/CreateSession
api.getRoadRouteURL=https://pflow-api.csis.u-tokyo.ac.jp/webapi/GetRoadRoute
api.getMixedRouteURL=https://pflow-api.csis.u-tokyo.ac.jp/webapi/GetMixedRoute
api.appDate=20240401
api.maxRadius=1000
api.maxRoutes=6
api.transportCode=3
api.transit.selection=generalized_cost
api.transit.transferPenalty=0
```

- `api.appDate`: timetable date for transit routing (YYYYMMDD)
- `api.maxRadius`: station search radius in meters (required by API; default 1000)
- `api.maxRoutes`: max route alternatives returned (required by API; default 6). All candidates are evaluated; the best is selected by `api.transit.selection`.
- `api.transportCode`: `3` = bus-oriented routing (default), `1` = train-oriented routing. The API returns up to `maxRoutes` candidates matching the requested transport type. Fails fast if set to any other value.
- `api.transit.selection`: how to select the best transit candidate from multiple API alternatives. Options: `generalized_cost` (default, `fare + time/60 * fare.per.hour + transfers * transferPenalty`), `min_time`, `min_fare`, `min_transfers`.
- `api.transit.transferPenalty`: penalty per transfer added to generalized cost (default 0, backward-compatible). Set to e.g. 100 to penalize routes with many transfers.

Credentials are **not** in config files. Set as environment variables:

```bash
# Linux
export PFLOW_API_USER=your_user
export PFLOW_API_PASS=your_pass
```

On Windows, set `PFLOW_API_USER` and `PFLOW_API_PASS` as **System environment variables** (System Properties > Advanced > Environment Variables > System variables). Restart PowerShell after setting.

The generator fails fast with `IllegalStateException` if these are missing or blank.

### Route-service connection security

The login and the session cookies travel on every route-service connection, so all WebAPI generators
(`TripGenerator_WebAPI_refactor` and the five legacy ones) check who they talk to, in
`src/pseudo/gen/RouteServiceHttp.java`. No key in this project's config turns these checks off:

- **https**: the server certificate must chain to a root the JVM trusts (its `cacerts`, or the store
  given with the standard `-Djavax.net.ssl.trustStore=…` flag). It must also name the host in the URL
  (its subject alternative names). A failure stops the run at CreateSession, before the login is sent:
  - `SSLHandshakeException … PKIX path building failed`: the certificate is not trusted;
  - `SSLPeerUnverifiedException: Certificate for <host> doesn't match …`: it names another host.
- **http**: only to a loopback address (127.0.0.0/8, `::1`, or a name such as `localhost` that resolves to
  one). Any other address stops with `ConnectException: plain http is allowed only to a loopback address …`
  before a byte is sent. The check uses the address actually connected to, so it also covers
  `api.connectTo`.
- **Redirects** are not followed. A 3xx stops the call with its HTTP status (`CreateSession failed: HTTP 303 …`).
  Following one would re-send the hand-set session `Cookie` header to whatever host the `Location` names.

Each generator instance prints a `[tls]` line with the checks and any opt-in in force.

**Check the public server's certificate** (this contacts the service; the tests never do). The command prints
`Verify return code: 0 (ok)` when a public CA signed the certificate and it names the host:

```bash
echo | openssl s_client -connect pflow-api.csis.u-tokyo.ac.jp:443 -servername pflow-api.csis.u-tokyo.ac.jp -verify_hostname pflow-api.csis.u-tokyo.ac.jp 2>/dev/null | grep -E "^(subject|issuer)=|Verify return code"
```

OpenSSL and Java keep separate root lists, so the generator's first CreateSession is the final word. A relay or
tunnel needs one of the cases below, set in `config.local.properties`:

| Relay | Settings | What is checked |
|-------|----------|-----------------|
| (a) http relay on this machine, which speaks https to the service itself | `api.baseURL=http://127.0.0.1:8080` | Only that the address is loopback. A relay on another machine must use (b) or (c). Any local user who binds that port first receives the login in the clear, so prefer (b) or (c) on a shared machine. |
| (b) https relay with its own (self-signed or private-CA) certificate | `api.baseURL=https://localhost:8443` and `api.tls.trustStore=…`, `api.tls.trustStorePassword=…` | The relay's certificate must be in the trust store and must name the URL's host (`localhost` here). |
| (c) SSH or TCP tunnel to the real server | `api.connectTo=127.0.0.1:8443` and **no** `api.baseURL` (keep the real host in the URLs) | The real server's certificate, against the real host name. The socket opens at the tunnel. |

- `api.tls.trustStore`: a JKS or PKCS12 file; `${PFLOW_HOME}` is resolved. Its trusted-certificate
  entries are **added** to the JVM's trust, not substituted for it.
  - A file that is missing, cannot be opened, or holds no trusted certificate stops the generator with the
    key named.
  - `api.tls.trustStorePassword` is needed when the file is password-protected (keytool's PKCS12 files
    are). It protects the file's integrity only: the store holds public certificates. The value is taken
    verbatim, and a blank value means no password.
- **Scope.** Every entry is trusted for **every host**, the real service included. Whoever holds the key
  of an entry can therefore impersonate the service.
  - Import only the relay's own certificate, never a CA such as a university or company CA.
  - A CA entry (BasicConstraints `CA:true`) makes the generator print
    `[tls] WARNING: api.tls.trustStore entry '<alias>' … is a CA certificate`.
  - Note that OpenSSL-made self-signed certificates carry `CA:true` by default. For those, the warning is
    accurate: the relay's key could vouch for any host.
- `api.connectTo`: `host:port`, or `[ipv6]:port`. Every connection opens there, while SNI and the
  host-name check keep using the URL's host. It works like curl's `--connect-to`. A blank value means not
  set. It applies to every connection the generator makes. That is only the three `api.*URL` endpoints,
  since redirects are not followed. It applies to plain http too, and the loopback rule is checked
  against the address actually connected to.

Case (b): build the trust store from the relay's certificate file. Copy the file from the relay. Fetching
the certificate over the network trusts whatever answers.

```bash
keytool -importcert -noprompt -alias pflow-relay -file relay.pem -keystore relay-truststore.p12 -storetype PKCS12 -storepass <store-password>
```

The relay's certificate must name the host you put in `api.baseURL`. Generate it with, for example,
`-ext san=dns:localhost,ip:127.0.0.1`. If it names another host (say `relay.lab`), put that name in
`api.baseURL=https://relay.lab:8443` and add `api.connectTo=<relay address>:8443`.

Case (c): open the tunnel, then set only `api.connectTo`:

```bash
ssh -N -L 8443:pflow-api.csis.u-tokyo.ac.jp:443 <gateway>
```

`ssh -L` listens on loopback only by default. Don't add `-g` or a bind address. The certificate check
still protects the login if another local user takes the port first, but keep the tunnel private anyway.

Setting `api.baseURL=https://localhost:8443` instead fails the host-name check, because the server's
certificate names `pflow-api.csis.u-tokyo.ac.jp`, not `localhost`. If the real certificate is not publicly
trusted (see the check above), add its certificate with `api.tls.trustStore` as well.

The five legacy generators outside the Maven build apply the same checks, and also follow no redirects,
but they do not read the two keys.
- Case (b): start them with `-Djavax.net.ssl.trustStore=<file>`, which replaces `cacerts` for that run.
- Case (c): not available to them.
- Their old `PFLOW_API_HOST` variable is gone: it skipped the certificate's names.

### Model parameters

| Key | Default | Unit | Used by |
|-----|---------|------|---------|
| `max.walk.distance` | 3000 | meters | TripGenerator |
| `max.station.search.distance` | 5000 | meters | TripGenerator |
| `min.transit.distance` | 1000 | meters | TripGenerator_WebAPI_refactor |
| `max.destination.search.distance` | 20000 | meters | AbstractActivityGenerator |
| `school.max.distance` | 5000 | meters | StudentActivityGenerator |
| `fare.per.kilometer` | 10 | yen/km | TripGenerator_WebAPI_refactor |
| `fare.per.hour` | 1000 | yen/hr | TripGenerator_WebAPI_refactor |
| `fare.init` | 200 | yen | TripGenerator_WebAPI_refactor |
| `fatigue.walk` | 1.5 | multiplier | TripGenerator_WebAPI_refactor |
| `fatigue.bicycle` | 1.2 | multiplier | TripGenerator_WebAPI_refactor |
| `car.availability` | 0.4 | ratio | TripGenerator_WebAPI_refactor |
| `train.service.start` | 18000 | seconds | AbstractActivityGenerator |
| `min.stay` | 300 | seconds | TripGenerator, DayClock |
| `trajectory.baseYear` | 2020 | year | TripGenerator_WebAPI_refactor, TrajectoryGenerator |
| `activity.time.interval` | 900 | seconds | AbstractActivityGenerator |
| `senior.age.threshold` | 65 | years | NonCommuterActivityGenerator |
| `ecensus.split.shared.meshes` | true | boolean | PersonFactsGenerator, ActivityGenerator |

`min.stay` is required: a stay other than the day's last lasts at least this long (decision D6, 15 Dec 2026). Whole seconds from 0 to 3600; `0` means no minimum. A floor that would reach 24:00 is not applied, so a stay that starts at or after 24:00 minus `min.stay` gets no floor. A missing or invalid value stops the trip step naming the key.

`ecensus.split.shared.meshes` ships as `true` in `config.properties`, apportioning duplicated shared 1-km border-mesh Economic-Census vectors across touching municipalities in proportion to Zenrin building capacity (the `area` of every building in `city_tatemono.csv`, houses included: the file holds no building use; with equal `1/k` fallback when a shared mesh has zero building capacity across all touching municipalities; requires `mesh_ecensus.csv` and `city_tatemono.csv` to include the touching municipalities of shared border meshes). If omitted entirely from a custom standalone `Properties` object (or via the single-argument `PersonFactsGenerator.loadReferenceData(Path)`), the programmatic fallback is `false` (legacy unsplit behavior), whereas any explicit blank or non-boolean value (`""`, `"yes"`, `"1"`) stops the step immediately.

Other legacy keys in the table above have hardcoded fallback defaults. Override per prefecture via `config.pref.<N>.properties` or globally via `config.local.properties`.

### Failure limits of a tables release (`limit.<reason>`, `limit_rate.<reason>`)

Check 6 of `check_tables_release.py` holds each municipality's count of a failure reason (for example `not_in_time`) to a limit. Both keys are release-only settings: no engine step reads them, and neither is shipped in `config.properties`. A run sets them, and `make_tables_release.py` writes them to `run_facts.json` (`limits` and `limit_rates_per_100k`).

- `limit.<reason>` is a whole number of 0 or more: the most failures of that reason a municipality may have. With no rate it is the whole rule, whatever the city's size.
- `limit_rate.<reason>` is a whole number of 0 or more: failures per 100,000 kept persons. It needs `limit.<reason>`, which then serves as the floor.

A municipality passes when its count is at most the larger of the floor and `rate x kept persons / 100000`. It is compared in whole numbers: a count is over when `count > floor` and `count x 100000 > rate x kept persons`. Kept persons are the rows of the municipality's persons table, unweighted, and `make_tables_release.py` records them as `counts.<city>.kept_persons`; with a rate in the release, check 6 requires that number to equal the persons file's rows. A reason with no rate behaves as before. A release built before rates existed has neither new key, and passes as it did.

## Multi-machine setup

To run different prefectures on different machines:

1. Clone the repo on each machine
2. Each machine creates its own `config.local.properties` with local paths:

   ```properties
   # Machine A (has data on /data/)
   root=/data/PseudoPFLOW/
   inputDir=/data/PseudoPFLOW/processing/
   outputDir=/data/output/
   ```

   ```properties
   # Machine B (has data on /srv/pflow/)
   root=/srv/pflow/data/PseudoPFLOW/
   inputDir=/srv/pflow/data/PseudoPFLOW/processing/
   outputDir=/srv/pflow/output/
   ```

3. Run different prefecture ranges on each machine:

   ```bash
   # Machine A: prefectures 1-23
   for p in $(seq 1 23); do
     mvn exec:java -Dexec.mainClass="pseudo.gen.ActivityGenerator" -Dexec.args="$p"
     mvn exec:java -Dexec.mainClass="pseudo.gen.TripGenerator_WebAPI_refactor" -Dexec.args="$p"
   done

   # Machine B: prefectures 24-47
   for p in $(seq 24 47); do
     mvn exec:java -Dexec.mainClass="pseudo.gen.ActivityGenerator" -Dexec.args="$p"
     mvn exec:java -Dexec.mainClass="pseudo.gen.TripGenerator_WebAPI_refactor" -Dexec.args="$p"
   done
   ```

4. Validate on each machine:

   ```bash
   for p in $(seq 1 23); do
     scripts/validate/run_validation.sh $p /data/output/
   done
   ```

Since `config.local.properties` is gitignored, each machine's paths never conflict with the committed config.

## Precedence example

Given these files:

```
# config.properties (committed)
max.walk.distance=3000
outputDir=/default/output/

# config.pref.22.properties (committed)
max.walk.distance=4000

# config.local.properties (local, gitignored)
outputDir=/tmp/my_output/
```

Running with `args="22"`:
- `max.walk.distance` = **4000** (pref override wins over base)
- `outputDir` = **`/tmp/my_output/`** (local wins over base; pref didn't set it)
