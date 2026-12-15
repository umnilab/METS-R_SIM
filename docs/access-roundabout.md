# Roundabouts and timed lane access

Roundabout entry now follows directed SUMO right-of-way information. A vehicle yields to approaching priority traffic and occupied conflicting movements, and existing downstream-clearance checks still apply. Vehicles already circulating are not given a mandatory stop simply because they reach another segment of the circle.

The importer uses a junction's `<request>` index and right-to-left response bits; the traffic-light `linkIndex` is a different identifier. Approaching lanes are prepared once at network construction, with bounded lookback across short upstream segments. Admission uses nearby lane heads, vehicle length, speed, acceleration, and a safety margin. Priority ordering and list changes remain in the existing transfer stage, including parallel runs. These checks do not depend on the optional swept-collision diagnostic.

Validated, connected SUMO roundabout loops also receive a curve-speed cap:

```
radius = physical circle perimeter / (2 * pi)
speed cap = sqrt(ROUNDABOUT_LATERAL_ACCELERATION * radius)
```

The perimeter includes the connecting intersection paths. `ROUNDABOUT_LATERAL_ACCELERATION` defaults to `2.5` m/s² and must be finite and positive. Vehicles brake before the circle using cached route lookahead across short approach segments; this does not run a route search each tick. The cap survives background/API target-speed changes. Malformed or disconnected roundabout metadata is not treated as a single circle. This is a geometric approximation; it does not establish agreement with measured traffic speeds or travel times. Actual congestion can still stop vehicles within the circle, and movement across several segment boundaries in one tick is not introduced by this change.

## Lane permissions

`AccessControlledLane` extends `Lane`. An ordinary lane remains unrestricted. Converting a physical lane preserves its ID, geometry, length, speed, random state, occupants, and linked-list order. Persistent consumers use a shared `LaneRef` containing the owning road and lane index, and resolve the current lane by direct array lookup. Conversion replaces the owning road's slot and updates the context/importer registries at a safe simulation boundary; vehicles and connectors need no reference repair or global scan. It does not remove or reinsert vehicles. Connector-internal lanes cannot be converted.

The road maintains lane indexes when adding or sorting lanes, including updating shared references if an insertion changes their positions. Lane references are reused, so movement and projection lookups allocate no new handles. Public vehicle/connector methods still accept and return `Lane`; snapshot and control API formats are unchanged. Local calculation variables can retain a `Lane` within a simulation step, while persistent vehicle, connector, priority, geometry, and access-schedule state use the road/index address.

Five independently configurable categories are supported:

| Category | Vehicle classification |
| --- | --- |
| `private_gv` | Private gasoline vehicle |
| `private_ev` | Private electric vehicle |
| `taxi` | Electric taxi |
| `bus` | `ElectricBus` with `FIXED_ROUTE` service |
| `microtransit` | `ElectricBus` with `MICROTRANSIT` service |

Use `all` to allow every category, or an empty array to prohibit all new admissions. Permission does not override vehicle-length, entrance-gap, road-control, or geometry checks.

Each lane has default permissions and non-overlapping timed rules. A rule applies on the half-open interval `[beginTick, endTick)`. Times are nonnegative integer **simulation ticks**, relative to the simulation clock, not wall-clock times or seconds. To convert a duration in seconds to ticks, divide by `SIMULATION_STEP_SIZE` and round up; convert time-of-day schedules relative to the configured simulation start. For example, at a 0.2-second step, ticks 3000–6000 represent minutes 10–20 after simulation start. Adjacent intervals are permitted. Outside all intervals the default permissions apply.

Permissions change at scheduled boundaries before routing, dispatch, and road movement. New road departures, lane changes, and connector commitments check the active permission mask. Existing occupants can leave, and a lane change or connector movement already committed before closure can complete. Authoritative CoSim pose imports retain the observed position; subsequent native admission decisions enforce access rules.

Temporary denial defers a departing vehicle without blocking an allowed vehicle behind it. The effective entry time respects the planned departure, recovery deadline, and the next permitted opening. Access waiting does not rewrite `recoveryReadyTick` or the physical recovery checkpoint. Existing `entryWaitSeconds` and queue `departureTick` include the known delay. An unavailable entry has no ordinary finite ETA: vehicle estimates expose `entryUnavailable: true` and null waiting/travel values.

## Control and query API

Send `setAccessControlledLane` to convert existing physical lanes or replace the complete rules of lanes already converted:

```json
{
  "messageType": "setAccessControlledLane",
  "data": [{
    "laneOrigId": "existing_sumo_edge_0",
    "defaultAllowedVehicles": ["all"],
    "rules": [{
      "beginTick": 3000,
      "endTick": 6000,
      "allowedVehicles": ["bus", "microtransit"]
    }]
  }]
}
```

Replace the example identifier with a lane present in the loaded network. Supply exactly one selector: `laneOrigId` for the original network lane ID, or integer `laneId` for the internal ID. `defaultAllowedVehicles` is required. Omitted or empty `rules` installs only the default permission.

Each data record is validated before its lane changes. Invalid masks/categories, unknown lanes, overlaps, invalid tick intervals, or unsupported lane layouts produce a record with `status: "error"`, `errorCode: "INVALID_LANE_ACCESS"`, and a message. Other valid records in the same request can succeed; the response then has `status: "partial"`. Updates in a control request apply in record order, so arrange multi-lane updates to keep each intermediate road layout supported.

A successful response means the change has **already been applied**, and response-level `tick` identifies the logical application time. If the simulation is waiting at a STEP gate, the change executes there while holding the gate lock. During a running simulation, it executes at the next safe scheduler boundary; the connection waits for the result. If no boundary is reached within ten seconds, a command that has not started is cancelled and returns `SIMULATION_BOUNDARY_UNAVAILABLE`; it cannot apply later. Once execution has started, the connection waits for its actual outcome rather than reporting a false cancellation.

To remove all restrictions, retain the same selector and submit:

```json
{
  "messageType": "setAccessControlledLane",
  "data": [{"laneId": 123, "defaultAllowedVehicles": ["all"], "rules": []}]
}
```

The lane remains an `AccessControlledLane` with unrestricted permissions; its identity is not replaced again.

Query the actual applied configuration with:

```json
{
  "messageType": "getLaneAccess",
  "data": [{"laneId": 123}]
}
```

The response contains `tick` and `data` records with `laneId`, `laneOrigId`, `accessControlled`, current `allowedVehicles`, `defaultAllowedVehicles`, and the complete `rules`. Omit `data` to list configured access-controlled lanes. Supplying an ordinary lane reports unrestricted permissions and `accessControlled: false`. This query is also evaluated at a safe boundary.

`addBus` accepts optional `serviceType: "FIXED_ROUTE"` or `"MICROTRANSIT"`. Existing creation requests default to `FIXED_ROUTE`; the `bus` query exposes the service type. This flag changes lane-access classification. It does not add a microtransit dispatcher or change bus itinerary semantics.

## Startup configuration and snapshots

Set optional `LANE_ACCESS_FILE` in `data/Data.properties` to a JSON file containing an array of the same policy records shown above, without the message envelope. Paths resolve relative to the simulation working directory. The loader validates the complete file and its final lane layout before applying it. This supports the loaded physical lanes regardless of whether the network came from SUMO or the CSV/shapefile loader.

Snapshots persist lane policies and bus service type. Active masks and future boundary events are rebuilt from restored logical time before departure queues and vehicle states are restored. Policies absent from a snapshot become unrestricted, matching legacy snapshot behavior and clearing later API changes. Network reset clears runtime-only rules before reapplying `LANE_ACCESS_FILE`.

Fast restore establishes the saved logical clock before calculating queued entry deadlines, including departures originally planned before a restriction began. Reset and both restore paths also replace the native stop event at the configured logical horizon; rewinding the model clock does not make an old physical scheduler deadline terminate the restored run early. Shutdown cleanup and synchronized-mode explicit shutdown retain their existing behavior.

## Routing scope and cost

Routing uses current permissions and separates category-specific cached routes. Permission changes invalidate affected cached access results, and assigned routes are checked when used. Current occupants can route out of a closed origin; a new departure does not receive that exception. Recovery and authoritative external pose attachment retain their distinct semantics.

Coordinate/road route queries accept optional `accessCategory` with one category name from the table above; the default is `private_gv`. A query carrying an actual vehicle context uses that vehicle's classification and entry waiting instead.

The initial implementation requires each category's permitted lanes to form at most one contiguous group on a road at every rule boundary. A normal curbside bus lane satisfies this constraint. A restricted middle lane separating two permitted groups is rejected because the existing road-level graph cannot faithfully represent that lane-level separation.

Known waiting at the origin is included in vehicle estimates. General route searches use current permissions; they do not forecast every permission window at future arrival times. Travel-time estimates remain road-based, so this change does not independently estimate a bus lane's speed advantage.

Ordinary admission adds a permission-mask check. Schedule work occurs at permission boundaries, not by scanning every vehicle's rules each tick. Roundabout admission examines bounded, precomputed approaches. Lane conversion updates the owning slot and registries without scanning vehicle or connector references. Class-aware routing has additional cache/filter work while restrictions exist; use the benchmark harness to measure the complete effect for a particular network and demand.

## Reproducing tests

The focused suite is self-contained under [`METS_R/regression/access_roundabout`](../METS_R/regression/access_roundabout). It compiles production sources and the checked-in regression fixtures, without requiring `METS_R/test`, `METS_R/bin`, or the ignored local build harness. Java 11, the repository's `METS_R/lib` dependencies, and Repast Simphony 2.7 are required.

From the repository root:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File METS_R/regression/access_roundabout/run.ps1 -RepastHome "C:/Users/your-user/RepastSimphony-2.7"
```

Use `-OnlyCheck LaneAccessControlApiRegression` to select a test, or `-SkipCompile` to rerun already compiled tests. Generated classes go into ignored `build/access-roundabout/regressions`.

The suite checks request-index import, yielding and lookback, length-aware admission, physical roundabout motion, speed-cap persistence, queue fairness, waiting estimates, recovery invariance, committed lane changes, routing/cache isolation, concurrent deadline-cache readers, conversion state, snapshot boundaries, restored logical stop times, and control-boundary races/timeouts. The [benchmark instructions and report](../METS_R/regression/access_roundabout/benchmark/README.md) describe complete simulation runs, dataset requirements, timing methodology, and metric definitions. Lower travel time alone is not evidence of realism; assess priority behavior, stopping, speed bounds, and the network/demand context together.

The subsequent `LaneRef` refactor passed all eight focused groups and nineteen integrated groups, including new checks for unregistered consumers, retained geometry, sorting, and indexed insertion. Two matched one-hour native NYC pairs reproduced every non-timing metric and identical roundabout traversal CSVs. Before/after total runtimes were 84.08/79.64 and 80.52/79.08 seconds: no observed slowdown, without claiming a general speedup from two samples. The timed-lane snapshot probe also resumed to logical tick 18,000 with correct permissions and entry deadlines. These refactor-specific checks are recorded in [lane-reference-results.json](../METS_R/regression/access_roundabout/benchmark/lane-reference-results.json); they are separate from the earlier 30-hour feature evaluation.

The NYC follow-up adds three focused groups: `NativeDepartureSelectionRegression`, `BusRestartRegression`, and `BinaryTrajectorySchemaRegression`. Native departures try other lanes when the preferred lane cannot admit them, retaining permission, geometry, vehicle-length and safety checks on every attempt. A known upstream turn to another physical road does not block entry; unknown movements and explicit connector entry retain their conservative guard. A full entrance still delays recovery beyond its fixed ready tick, without changing that deadline or duplicating queue membership.

Ordinary physical-road entry also checks vehicles already committed to each incoming connector path. The incoming vehicle must have room for the new vehicle's normal entry clearance plus its own braking distance. Looking only at the upstream physical lane misses a vehicle that has already left that lane and reached the connector exit.

A bus completing its last stop now preserves its normal recovery deadline before detaching. A subsequent timetable or idle layover consumes that absolute delay; it does not add another delay at departure. Idle buses remain unqueued until assigned a new run. A same-zone schedule-start activity advances to its first driving leg at the effective deadline without traversing the old stop road or clearing pending recovery. That driving leg still enters through the ordinary road-start admission path. The binary schema test verifies the corrected version 9 vehicle road-ID fields; see the repository README for version 8 reader compatibility.
