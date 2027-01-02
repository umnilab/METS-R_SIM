# Simulation inputs and outputs

Start with the [NYC scenario](https://github.com/umnilab/METS-R_SIM/tree/master/METS_R/data/NYC)
and change paths in [Data.properties](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/data/Data.properties).
Keep the scenario files and configuration in the same run directory.

## Network and facilities

Use the bundled CARLA `.net.xml` files directly. To translate a new OpenDRIVE or
OpenStreetMap source, run `python -m utils.map_converter map.xodr` or
`python -m utils.map_converter map.osm` from the
[METS-R_HPC checkout](https://github.com/umnilab/METS-R_HPC/tree/master/utils/map_converter).
Review the conversion summary and set `NETWORK_FILE` to the resulting `map.net.xml`.

- `NETWORK_FILE` points to the SUMO `.net.xml` network and takes precedence over the road and lane shapefile settings.
  When changing a network or its zones, start with a fresh run directory and omit any old neighboring graph cache
  such as `nyc.json` beside `nyc.net.xml`.
- `ZONES_SHAPEFILE` and `ZONES_CSV` describe zones.
  The sample CSV has columns `Borough,LocationID,Capacity,Type`.
- `CHARGER_SHAPEFILE` and `CHARGER_CSV` describe charging stations.
  The sample header is `FID,OBJECTID,num_L1,num_L2,num_DC,num_Bus`.
  The simulator reads the L2, DC and bus charger counts.
- Keep all shapefile components, including the CRS in `.prj`.
  [ShapefileRows](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/spatial/ShapefileRows.java) pairs each feature with the corresponding CSV row
  after the header and numbers the rows from one. Keep their order and counts aligned.

## Travel demand and service

| Setting | File contents |
| --- | --- |
| `RH_DEMAND_FILE` | JSON object keyed by zero-based origin and destination, e.g. `"(131, 1)"`. Values are arrays of nonnegative hourly demand. |
| `RH_SHARE_PERCENTAGE` | Same keys and time coverage. When `RH_DEMAND_SHARABLE` is enabled, supply probabilities from 0 to 1. |
| `RH_WAITING_TIME` | CSV with a waiting threshold in seconds in the first column for each demand interval. |
| `EV_DEMAND_FILE`, `GV_DEMAND_FILE` | CSV with a header and integer columns `vid,time_ind,origin,destination`. Sort by departure minute and use zero-based zone positions. |
| `EV_CHARGING_PREFERENCE` | CSV with a header and columns `vehID,BatteryCapacity,BatteryLevel,LowerThres,UpperThres`. |
| `BUS_SCHEDULE` | JSON with equally sized `names`, `routes`, `nums` and `gaps` arrays. Each route needs at least two recognized stop locations. Gaps are in minutes. |
| `BT_EVENT_FILE`, `BT_STD_FILE` | Hourly mean and standard deviation of background speed in mph, keyed by original road ID. `BT_START_HOUR` selects the first profile hour. |

[TravelDemand](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/data/input/TravelDemand.java) adds one to each zero-based zone position
from demand files. Position zero therefore refers to the first zone row, whose simulator ID is one.
[Bus schedules](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/data/input/BusSchedule.java) use `LocationID` from the zone CSV.
Keep these identifiers distinct when joining data.

## Aggregate reports

`ENABLE_AGGREGATE_WRITE` controls aggregate reports independently of trajectory collection.
Files appear under `AGG_DEFAULT_PATH` in a folder named for the taxi and bus counts,
such as `agg_output/4000_40/`. Use the CSV headers for exact field names.

| File prefix | What to examine |
| --- | --- |
| `NetworkLog` | Vehicle counts, service requests, completed trips and energy totals. |
| `ZoneLog` | Supply, demand, waits and service outcomes by zone. |
| `LinkLog` | Flow, speed and consumption by link. |
| `EVLog`, `BusLog` | Vehicle trips, energy, occupancy and pickups or drop-offs. |
| `RequestLog` | Request generation, matching, pickup and arrival times, followed by `status`. |
| `ChargerLog` | Waiting and charging durations and initial battery level. |
| `UnfinishedTripLog` | Trips still active when the simulation ends. |

The final `RequestLog` column distinguishes five outcomes. The preceding columns
retain their original order. A missing pickup or arrival is written as `-1`.
Each party has one row, regardless of its passenger count.

| `status` | When the row is written |
| --- | --- |
| `arrived` | The party reached its final destination. |
| `left` | Its wait expired, it was cancelled, or its bus finished without boarding it. |
| `not servable` | A taxi endpoint was invalid or an unboarded party could not be served by the assigned taxi. |
| `waiting` | The party was still in a zone queue at normal shutdown. |
| `ongoing` | The party was assigned or on board at normal shutdown. |

A failed taxi assignment ends the request without counting a pickup or a passenger
leaving the queue voluntarily. The `vehID` is the taxi considered for dispatch, or
`-1` if the request was rejected before a taxi was selected.

When investigating a long trip, search the simulator log for `STUCK_VEHICLE_`.
After a vehicle exhausts `MAX_ROAD_TRAVERSAL_PATIENCE`, the simulator takes the
first of these steps that is possible:

1. It chooses a different next road that the vehicle's own lane leads to
   (`STUCK_VEHICLE_REROUTED`). If that road is full, the vehicle waits for it.
2. It queues the vehicle to depart again (`STUCK_VEHICLE_REQUEUED`), from the last
   road on its way that is long enough for a departure, or else the nearest one.
3. It takes the vehicle off the road (`STUCK_VEHICLE_QUARANTINED`). A quarantined
   vehicle has no recorded arrival.

`STUCK_VEHICLE_REROUTED` also appears as soon as two vehicles need each other's lane and
no longer have the room for that. The standstill duration can then be zero. See
[Exchanging lanes](driver-models.md#exchanging-lanes).

The warnings include the tick, vehicle and road IDs, and the current standstill
duration. Moving more than one millimeter in a tick resets that duration. Once
the vehicle reaches the threshold, it remains eligible for intervention at the
front of its lane on that road.

A vehicle can depart from a road that has at least 1.2 times its length. If the requested
road is shorter, it departs from the first road on its route that is long enough
(`requested departure road ... is not departurable` in the log). Zones offer only
destination roads that can be reached. If a vehicle still finds no route to its
destination, it goes to the nearest road that it can reach (`cannot reach destination road`).

A private EV that charges after its trip has ended drives back to its destination.
`EVLog` records both legs with `tripType` 4 (charging), and the `arrivedPrivateEVTrip`
counters include the trip once. Earlier versions recorded the drive back as a private
trip (`tripType` 8) and counted the trip twice.

[AggregatedLogger](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/data/output/AggregatedLogger.java) defines the headers.
A short run may produce only a header for events that have yet to occur.

## Trajectory recordings

Vehicle coordinates during driving track the **front bumper midpoint**.
To draw a centered vehicle symbol, offset the recorded point backward by half
the vehicle length along its bearing. Use a metric projection or a geodetic
offset for geographic coordinates. Lane distances use the network's logical
length, which can differ from the measured length of the centerline.
During a lane change the bearing follows the direction of travel, limited so
that the rear bumper stays between the centers of the two lanes. A vehicle
that stops during the change keeps its bearing.

Set `ENABLE_DATA_COLLECTION = true` and `ENABLE_TRAJECTORY_BINARY_WRITE = true` for binary output.
By default a timestamped subdirectory of `trajectory_output/` contains `manifest.json` and binary chunks.
Keep the manifest with the chunks. It records byte order, coordinate scale, frame schemas,
dictionaries and the list of chunks. Each chunk starts with full zone and charger state.
Subsequent frames contain changes and removed IDs for those groups.

`JSON_TICKS_BETWEEN_TWO_RECORDS` controls the tick interval even for binary output.
Multiply by `SIMULATION_STEP_SIZE` to obtain simulated seconds between frames.
`TRAJECTORY_BINARY_TICK_LIMIT_PER_FILE` controls chunk size.
Enable `ENABLE_JSON_WRITE` separately for legacy JSON output.

### Binary versions 8 and 9

Check the version in the manifest and chunk header before decoding.

- **Version 9** writes `roadId:int32` for each vehicle. This is the simulation segment ID
  for a road or connector, or `-1` when unavailable. The manifest declares
  `vehicleRoadIdEncoding` as `simulationSegmentId`. Only link `roadIndex` values
  index `roadIdDictionary`.
- **Version 8** advertised `roadId` but omitted its four bytes from each gasoline vehicle,
  private EV, taxi and bus record. Remove that field from vehicle schemas when reading v8.
  The missing road identities cannot be recovered from those bytes.

The [binary writer](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/data/output/BinaryTrajectoryOutputWriter.java) defines the on-disk layout.
See [WebSocket responses](websocket-api.md) for IDs returned by live queries.
