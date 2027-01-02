# Simulator WebSocket API

[Enable networking](configuration.md) to connect a controller. The sample port is 51671.
The server accepts one WebSocket client at a time. Each request is a JSON object with a
case-sensitive `messageType` and any data the operation requires.
See the [query handler](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/communication/QueryMessageHandler.java) and
[control handler](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/communication/ControlMessageHandler.java) for the operation lists.

## Read and advance the clock

Send `{"messageType": "tick"}` to get the current tick. At the beginning of a synchronized
run a typical reply is `{"messageType": "tick", "status": "ok", "tick": 0}`.
To advance ten ticks from that point, send the following message.

```json
{"messageType": "step", "tick": 0, "tickCount": 10}
```

Use the current tick in each request. The acknowledgement includes `targetTick`.
Wait for the simulator to report that tick before sending the next step.
On `TICK_MISMATCH`, query the clock again.
Send `{"messageType": "end"}` to shut down and wait for the `end` acknowledgement after output is flushed.

Check `status` on every response. A `partial` response can contain both successful and
failed records. Check `data` for individual `status`, `errorCode` and `message` fields.

## Query response schema

For clients migrating from earlier SIM builds, update the response fields below.
Selectors and input aliases still work, including explicit distance threshold inputs in miles.

### Vehicle timing and distance

Use `pos_ref` to choose the vehicle point represented by a pose or a distance.

For a 4 m vehicle facing east on a level 100 m lane, with its front 10 m
from the entrance, the same vehicle has the following three representations.

| `pos_ref` | Local x from entrance | `distanceToSegmentEnd` |
| --- | ---: | ---: |
| `frontBumper` (default) | 10 m | 90 m |
| `center` | 8 m | 92 m |
| `rearBumper` | 6 m | 94 m |

The server uses the vehicle's actual length and bearing. Native poses include
the current grade. External poses supply a bearing and base elevation, so
their offsets are horizontal. The server converts coordinates in metres
before returning WGS84 or projected coordinates. Previous poses use the
heading saved with that pose. Trail waypoints use the current vehicle heading.

The front bumper determines road, connector and lane membership. Distances
refer to that segment's downstream end and can exceed its length while the
body spans a boundary. Route metrics, trip endpoints, map geometry, traffic
counts and the `boundaryDist` filter keep their original meanings.

| Operation | Where to send `pos_ref` |
| --- | --- |
| `vehicle`, `vehicleRoute`, `initializeCoSimVeh`, `teleportCoSimVeh`, `teleportDigitalTwinVeh`, `dispatchTaxi` | On each vehicle record or once at the top level as a default |
| `taxi`, `bus` | Top level, as a single string or one entry per ID in order |
| `coSimVehicle`, `boundaryVehicle`, `availableTaxis`, `almostFinishedTaxis`, `setCoSimRoad` diagnostics | One string at the top level |
| `advanceAndSnapshot` | In `data`, as a single string or one entry per `taxiIds` element |

For example, this request returns vehicle 42's center and vehicle 43's rear
bumper. The second record overrides the request default.

```json
{
  "messageType": "vehicle",
  "pos_ref": "center",
  "data": [
    {"vehicleId": 42, "isPrivate": true},
    {"vehicleId": 43, "isPrivate": true, "pos_ref": "rearBumper"}
  ]
}
```

For dispatch and snapshot coordinates, include `"coordinates"` in `fields`.
Unknown references and mismatched list sizes are errors. A snapshot request
validates its references before advancing the clock. Responses use `pos_ref`.

For a digital twin coordinate teleport, supply the target `bearing` in degrees
clockwise from north or omit it to use the existing vehicle heading. Segment
teleports convert the requested distance to the front **before** clamping it
to the lane. Both `requestedDistance` and `distanceToSegmentEnd` in the reply
use the requested reference.

When a queue releases a vehicle onto a physical road, its front starts one vehicle
length into the lane. A 5 m car entering a 100 m lane has 95 m remaining.
During a crossing, the front enters the next segment at its upstream boundary.
Native queued departures still require 1.2 vehicle lengths of entrance clearance.
The rear of a vehicle that is leaving the lane counts, even after its front has
entered the next segment.
A controlled physical origin must fit at least the vehicle itself. An explicit
controlled trip request with no suitable lane returns `NO_DEPARTURE_LANE`.
These checks apply to new departures. Through traffic can span several segments.

### CARLA observations and control handoff

Driving vehicle queries report the selected `pos_ref` and the vehicle's
length in metres (`vehicleLength`).
Both `initializeCoSimVeh` and `teleportCoSimVeh` convert the supplied point
to the front before checking overlaps, projecting or transferring control.
The CARLA bridge already computes the front from the actor's bounding box,
so it sends `frontBumper`. A client sending the body center directly should
use `center` and leave the offset to METS-R.

For a CARLA update in projected metres, send a record like this one.

```json
{
  "vehicleId": 42, "isPrivate": true, "transformCoordinates": true,
  "x": 103.6, "y": 27.8, "z": 0, "bearing": 90, "speed": 7,
  "pos_ref": "frontBumper", "segmentResolution": "routeProjection"
}
```

| `segmentResolution` | Segment selection | Result |
| --- | --- | --- |
| `routeProjection` | Omit segment and lane/path selectors | Project onto the current lane or its neighbours and connected paths along the assigned route. A native match transfers control. |
| `explicit` | Supply `segmentId`, optionally `laneIndex` or `connectorPathId` | The supplied segment is authoritative. A native segment transfers control. |
| `retain` | Omit selectors | Keep the existing controlled membership and update the pose only. |

Omitting the mode selects `explicit` with a segment ID and `retain` otherwise.
These legacy modes discard the assigned route during controlled updates and
can leave stale lane distances. Use `routeProjection` from the first update
for vehicles following METS-R routes.

In projected mode, CARLA controls the observed pose and speed. METS-R maintains
the lane distance and remaining route. The forward boundary margin defaults
to 0.05 m (`COSIM_SEGMENT_HYSTERESIS` in Data.properties) and is capped at
one quarter of the receiving lane length. A missed match returns
`segmentRetained: true`, preserves the last membership and distance, and
accepts the new pose. A matched record includes `segmentInferred: true`,
`distanceToSegmentEnd` and projection diagnostics. Stop sending updates when
`releasedFromCoSim` is true. Native motion resumes at the projected position.

### Vehicle query field changes

The \`capabilities\` response reports \`taxiPickupLocation: "roadEntry"\` for
simulators that board riders at the entrance of the pickup road.

When a taxi needs to return from a dead end, its \`taxi\` record includes
\`lastDeparturableRoadId\` and \`deadEndRecoverySeconds\`. The first identifies the
road whose downstream end is the origin of the next route. The second gives
the remaining physical return time, excluding idle time and delays entering
traffic. For a trip down B ? C with C a dead end, the road ID is B and only
the time spent traversing C counts toward the return delay. Both keys are
absent during normal operation. A delay of zero with a road ID means the
taxi can route from that junction without further return travel.

- Replace `recoveryReadyTick`, `recoveryWaitSeconds` and `earliestEntryTick` with
  `entryWaitSeconds` in vehicle state, availability, pickup and vehicle-specific route queries.
  This is the remaining planned or recovery delay in seconds. `recoveryRoadId` appears during recovery.
- In remaining-distance and almost-finished taxi queries, use `remainingDistance`,
  `remainingConnectorDistance` and `distanceThreshold` in meters. These replace
  `remainingDistanceMiles`, `remainingConnectorDistanceMiles` and `distanceThresholdMiles`.
- For entering queues, read IDs from `queue` and the road from the enclosing `segmentId`.
  Use the item's effective `departureTick` and response-level `tick` in place of
  `enteringVehicleIds`, `ready`, individual timing fields and `recoveryRoadId`.
  A null deadline means entry is unavailable. Otherwise, compute the delay in seconds
  as `max(0, departureTick - tick) * SIMULATION_STEP_SIZE`. Queue order, gap checks and
  co-simulation controls still apply once the delay expires. Snapshot recovery deadlines are unchanged.

### Roads and connectors

- On a connector, use `segmentId` and `distanceToSegmentEnd` in place of
  `connectorId` and `connectorDistanceRemaining`. The latter distance applies to the current
  segment. `remainingConnectorDistance` covers all remaining connectors along the route.
- Fetch details from `road` and pass the vehicle's `segmentId` as `connectorId` together with
  `connectorPathId` to `connectorPath`. Cache this topology if needed.
  Vehicle records no longer repeat `internalEdgeIds`, `connectorPathInternalEdgeIds`,
  `connectorPathViaLaneIds`, `sourceRoadId`, `targetRoadId`, `intersectionId`,
  `connectorDistance`, `connectorTravelTime` or `connectorTravelTimeP90`.
- In `routingGraphUpdates` use `segmentId` in place of `roadId`.
  In `activeRoads` and `coSimRoad` use `data[].segmentId` and `data[].segmentType`
  in place of top-level `roadIds` and `connectorIds`. Each `activeRoads` record also
  contains `vehicleCount`, `queuedVehicleCount` and `status`.
  ID-only inventory queries retain their lists.

### Assigned routes

Request `vehicleRoute` after dispatch or rerouting to refresh the assigned route.
This replaces `routeRoadIds` in `coSimVehicle` and `boundaryVehicle`.

For one route, `segmentIds` replaces separate `roadIds` and `connectorIds`.
For K alternatives, `segmentIdLists` replaces `roadIdLists` and `connectorIdLists`.
Each list preserves the traversal order of roads and connectors. Count its entries
instead of reading `routeSegmentCount` and filter by cached segment types when you
need just physical roads.

If a newly generated private vehicle returns `ROUTE_NOT_AVAILABLE` while
`queuedRoadId` equals its origin, request a departure forecast at the same
simulation tick with `routesBwRoads`. Pass the vehicle ID so the query uses
its entry point, access permissions and remaining entry wait.

```json
{
  "messageType": "routesBwRoads",
  "data": [
    {"originRoadId": "r1", "destinationRoadId": "r2", "vehicleId": 42, "isPrivate": true}
  ]
}
```

This query calculates a shortest path without assigning it. The path can
differ from the one the vehicle receives when it enters traffic. Record the
forecast source and tick when comparing predictions with trip logs.

For a signalized movement, route forecasts include expected red-light delay
in `roadTravelTime` on the approaching road. The estimate assumes uniform
arrivals over the signal cycle. Vehicles pass at yellow only if they are too close
to [stop normally](driver-models.md#traffic-lights-and-stop-signs). Only the share
based on free flow receives this correction, since measured traversals can
already include waiting. The same share of red-wait variance sets a lower
bound on the segment variance used for `travelTimeP90`. Route P90 combines
segment variances assuming independence. Correlated delays and future
congestion can reduce coverage. These adjustments leave individual road
queries, connector travel times and routing weights unchanged.

### Taxi pickup eligibility

Zone demand and `addTaxiRequests` select pickup roads that allow both arrivals
and departures. `addTaxiReqBwRoads` preserves the specified endpoints and rejects
an invalid pickup. A reachable dead end remains a valid drop-off.

Check each response record. If generation or `dispatchTaxi` returns
`status="error"` with `action="notServable"`, the request ID is terminal.
A failed approach to a pickup can also end a previously assigned request.
The journal reports `notServable` and the [request log](input-output.md#aggregate-reports)
records `not servable`. The party is removed, so do not retry its ID.
Ordinary capacity errors leave a pending request available for another taxi.

### Passenger waiting time

`addTaxiRequests`, `addTaxiReqBwRoads` and `addBusRequests` accept a positive
`maxWaitTicks` for each party. The `request` and `pendingRequests` queries
report `currentWaitingTime` in simulation ticks. Newly submitted requests
are visible immediately. Waiting time advances by one zone refresh interval
only while a request is in an active queue.

Each party expires on the first refresh when its wait reaches or exceeds
its own limit, regardless of queue position. With a 10-tick interval,
a party with a 35-tick limit expires after 40 ticks of accumulated wait.
Dispatch freezes the reported wait. If `cancelRequests` returns a taxi
request to the queue with `rematch: true`, the simulator adds the ticks
since matching once and preserves the original limit.

## Vehicle creation parameters

`addTaxi`, `addBus`, `generateTrip`, `generateTripsByRoad` and `initializeCoSimVeh`
accept optional electric vehicle settings in each `data` record.
Omitted fields use vehicle-type defaults. Trips for registered vehicles preserve
their existing parameters and battery state.

| Field | Meaning / units | Valid values |
| --- | --- | --- |
| `vehicleLength` | Vehicle length, meters (existing option) | Finite, greater than zero |
| `vehicleMass` | Unladen vehicle mass, kg | Finite, greater than zero |
| `batteryCapacity` | Battery capacity, kWh | Finite, greater than zero |
| `initialSoc` | Initial battery charge as a fraction, e.g. `0.8` = 80% | Finite, from 0 to 1 |
| `metersPerKwh` | Range estimate used for charging planning, m/kWh | Finite, greater than zero |
| `energyParameters` | Optional overrides for the existing electric energy model | Object with the fields below |

For example, send this request to create two taxis in an existing zone.

```json
{
  "messageType": "addTaxi",
  "data": [{
    "zoneId": 20,
    "vehicleCount": 2,
    "vehicleLength": 4.8,
    "vehicleMass": 1900,
    "batteryCapacity": 75,
    "initialSoc": 0.8,
    "metersPerKwh": 6000,
    "energyParameters": {
      "frontalArea": 2.3,
      "dragCoefficient": 0.28,
      "motorEfficiency": 0.94,
      "auxiliaryPower": 1200
    }
  }]
}
```

For `addBus`, use an existing `routeName` in place of `zoneId`. Set `serviceType`
to `MICROTRANSIT` or use the default `FIXED_ROUTE`.
For private vehicles, include the options with the trip or co-simulation initialization fields.
Trip commands take no passenger count, since the energy model covers it with a load allowance.

SIM validates each record before creating its vehicles. Invalid numeric values produce
`INVALID_VEHICLE_PARAMETERS`. Each record applies the same overrides to all vehicles
it creates. The overrides persist in snapshots and leave global defaults unchanged.

### Energy model

In `energyParameters`, use a positive `frontalArea` in m².
Set `motorEfficiency` and `gearEfficiency` to fractions above zero and at most one.
`dragCoefficient`, `rollingCoefficient`, `rollingC1`, `rollingC2`,
`auxiliaryPower` (watts) and `regenCoefficient` accept nonnegative values.
All parameters must be finite. Omitted values follow EV, taxi or bus defaults.
Air density and gravity are global settings.

Rolling force equals loaded mass times gravity times
`rollingCoefficient / 1000 × (rollingC1 × speed + rollingC2)` with speed in m/s.
`regenCoefficient` is the coefficient in `exp(-regenCoefficient / abs(acceleration))`.
Private EVs use a 5% load allowance. Taxis and buses add passenger mass.

Vehicle length affects geometry and admission. Car-following and acceleration limits
remain unchanged. `metersPerKwh` affects charging plans only.
Changing capacity preserves the recharge thresholds and the default random
initial charge fractions unless you specify `initialSoc`.

## Charging commands

Send `goCharging` to interrupt a vehicle's trip for a charging stop.
It then continues that trip, with any passengers still on board.

```json
{
  "messageType": "goCharging",
  "data": [{"vehicleId": 42, "isPrivate": true, "chargerType": 1, "chargingStationId": 0}]
}
```

| Field | Meaning |
| --- | --- |
| `isPrivate` | Use `true` for a private EV and `false` for a taxi or bus. |
| `chargerType` | Optional. Use `0` for Level 2 or `1` for DC fast charging on private EVs and taxis. Buses require `2`. |
| `chargingStationId` | Give a negative station ID, or omit the field or use `0` for automatic selection. |

With `chargerType`, the controller bypasses the vehicle's charging behavior and
requires an exact match. Automatic selection looks for the nearest station with
that type, preferring a free charger. A busy station can still accept a queue.

An invalid value or a type incompatible with the vehicle returns
`INVALID_CHARGER_TYPE`. If the specified station cannot serve that type or the
automatic search finds no suitable station, the record returns
`CHARGER_TYPE_UNAVAILABLE`. The vehicle keeps its trip and the other records
are processed independently.

Omit `chargerType` to let the vehicle choose or the specified station assign
a charger. The legacy `chargerLevel` preference still allows fallback and
applies only when `chargerType` is absent.

## Lane access

Send `setAccessControlledLane` with the [lane policy array](configuration.md) in `data`.
Each record replaces a physical lane's complete access policy at a step boundary.
Existing occupants and committed movements continue, and snapshots preserve the changes.

Query `{"messageType": "getLaneAccess"}` for all controlled lanes or select particular
lanes by ID. For example, use this query with the supplied NYC network.

```json
{"messageType": "getLaneAccess", "data": [{"laneOrigId": "-1000767813#0_0"}]}
```
