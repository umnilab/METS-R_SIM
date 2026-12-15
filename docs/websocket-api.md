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
need just physical roads. Distance and travel time calculations are unchanged.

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

## Lane access

Send `setAccessControlledLane` with the [lane policy array](configuration.md) in `data`.
Each record replaces a physical lane's complete access policy at a step boundary.
Existing occupants and committed movements continue, and snapshots preserve the changes.

Query `{"messageType": "getLaneAccess"}` for all controlled lanes or select particular
lanes by ID. For example, use this query with the supplied NYC network.

```json
{"messageType": "getLaneAccess", "data": [{"laneOrigId": "-1000767813#0_0"}]}
```
