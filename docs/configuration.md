# Configure a simulation

Start from the complete [Data.properties](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/data/Data.properties)
in the `data/` folder of your run. Change individual values there.
The simulator reads relative paths from the directory containing `data/`.
See [standalone installation](installation.md) for a one-minute example.

## Choose who controls the clock

| Run mode | `ENABLE_NETWORK` | `SYNCHRONIZED` | How time advances |
| --- | --- | --- | --- |
| Offline | `false` | `false` | SIM runs until the stop time. |
| Observe a running simulation | `true` | `false` | SIM runs independently and accepts WebSocket requests. |
| Step from a controller | `true` | `true` | The client requests steps and ends the run. |

Synchronized runs require networking. The sample configuration enables WebSocket
connections on `NETWORK_LISTEN_PORT = 51671`. Assign a different port to each concurrent server.
`V2X` controls the Kafka producer separately. Set it to `false` if you have no Kafka broker.

## Time, fleet and traffic

| Setting | Meaning |
| --- | --- |
| `SIMULATION_STEP_SIZE` | Simulated seconds per tick. Multiply ticks by this value for elapsed seconds. |
| `SIMULATION_STOP_TIME` | Duration in whole simulated minutes for a free-running simulation. |
| `SIMULATION_DEMAND_REFRESH_INTERVAL` | Seconds between demand updates. Keep the demand profiles long enough to cover the run. |
| `RANDOM_SEED` | Starting seed for random draws. Record it with your results. |
| `NUM_OF_EV`, `NUM_OF_BUS` | Initial numbers of shared electric taxis and buses. Private trips use separate demand files. |
| `RH_DEMAND_FACTOR` | Multiplier for ride-hailing demand. |
| `EV_BATTERY`, `TAXI_BATTERY`, `BUS_BATTERY` | Battery capacities in kWh for private EVs, taxis and buses. |
| `CAR_FOLLOWING_MODEL` | Select `HERMAN`, `KRAUSS`, `IDM`, `WIEDEMANN74` or `WIEDEMANN99`. |
| `HERMAN_MIN_GAP` | Bumper clearance in metres for [predictive stopping](driver-models.md#predictive-stopping-for-herman). Defaults to 2.5 when omitted. Applies only to `HERMAN`. |
| `DESIRED_SPEED_STD` | Standard deviation in m/s of the random variation in a driver's desired speed. Defaults to 0.5 when omitted. Set 0 to give every driver exactly the free speed of the lane, for example in deterministic checks. Negative values stop the run at startup. |
| `LANE_CHANGING_MODEL` | Select `AHMED` or `LC2013`. |
| `K_SHORTEST_PATH` | With `true`, drivers choose among the `K_VALUE` fastest routes by a logit model with scale `THETA_LOGIT` (per second). With `false`, they take the fastest route. |

An unknown car-following or lane-changing model stops the run at startup.
See [driver models and reference checks](driver-models.md) for the lane-changing
rules, car-following assumptions and changes to sample settings.

Automatic departures prefer a lane that serves the first turn when there is
room to enter. For passing and keeping right, both models exclude lanes with
no exit. A different receiving lane on the planned road is eligible when it
also fits the following turn. The vehicle updates its receiving lane when
the maneuver finishes.

A temporary move into a lane serving a different road requires room to
change out and back before the junction buffer. The estimate uses the
larger of current speed, desired speed and the candidate lane's free speed.
Drivers still check actual gaps before each move.

`AHMED` permits temporary moves only in the first quarter of a road.
`LANE_CHANGING_PROB_PART1` and `LANE_CHANGING_PROB_PART2` apply to optional
changes in the first and second quarters. A vehicle already in a lane that
serves its route makes an optional change only into a lane with fewer
vehicles, not counting itself. Vehicles that are changing lanes count in the
lane they are entering. Required changes normally take
priority halfway along the road, or earlier when the distance to the
junction falls to twice the required preparation distance. Before a
[short road](driver-models.md#short-roads) they take priority from the start.
Vehicles already
in the required lane may form a queue, so their length does not count as
available distance.

The desired speed is the lane's free speed plus a normally distributed draw
with standard deviation `DESIRED_SPEED_STD`. It has a lower bound of half the
free speed before applying any roundabout cap. Traffic, braking and signals can still
bring vehicles to a complete stop.

A controller can take over dispatching, repositioning or charging through
`DISPATCHING_CONTROLLED_BY_CONTROL_APIS`, `REPOSITIONING_CONTROLLED_BY_CONTROL_APIS`
or `CHARGING_CONTROLLED_BY_CONTROL_APIS`. Enable only the decisions the controller will make.
Under controller charging, no vehicle charges on its own. The controller has to send taxis,
buses and private EVs to a charger with `goCharging`. It should watch their battery levels,
because a vehicle with an empty battery keeps driving. Earlier versions let buses and private
EVs charge on their own, so controllers written for them need to add both.

## Charging stations

Set both values as fractions of battery capacity in `Data.properties`. They
apply to Level 2, DC fast and bus chargers. Older files use the defaults below.

| Setting | Default | Effect |
| --- | --- | --- |
| `CHARGING_TAPER_START_SOC` | `0.8` | The charger delivers rated power up to this state of charge, then gradually reduces power. Accepts 0 through 1. |
| `CHARGING_TARGET_SOC` | `0.9` | The station ends the session once the battery reaches this level. Accepts values greater than 0 and up to 1. |

This example reduces power after 70% and releases the charger at 85%.

```properties
CHARGING_TAPER_START_SOC = 0.7
CHARGING_TARGET_SOC = 0.85
```

Set the taper start to `1.0` or any value at or above the target to charge
at rated power throughout. With a `1.0` target, the exponential curve approaches
full charge gradually. The station fills the last millionth of capacity once
it fits within the rated energy for the update.

Private EVs choose between Level 2 and DC fast charging when they pick a station.
They weigh cost, charging time and the queues there, and keep that choice on arrival.
Among stations with a free charger they prefer the cheapest, then the nearest.
Taxis go to the nearest station with a fast charger. If it also has Level 2 chargers,
the station assigns them one by the same criteria.

Both choices use the taper start for the high-charge preference. Charging-time
estimates use the target and rated power. The `RECHARGE_LEVEL_LOW` and
`RECHARGE_LEVEL_HIGH` settings and their taxi and bus equivalents govern when
vehicles seek charging.

Loading a snapshot restores the saved charging thresholds. A reset to the
in-memory starting state restores the original run settings.

## Roundabouts and timed access

Roundabout entry follows yielding relationships from the SUMO network.
For validated circular road groups, `ROUNDABOUT_LATERAL_ACCELERATION`
sets the lateral acceleration used to calculate the speed cap from geometry.
The default is 2.5 m/s².

To restrict a physical lane at startup, set `LANE_ACCESS_FILE = data/lane_access.json`.
For example, this policy reserves a lane for buses and microtransit from tick 100
through tick 199. Replace the example SUMO lane ID with one from your network.

```json
[
  {
    "laneOrigId": "-1000767813#0_0",
    "defaultAllowedVehicles": ["all"],
    "rules": [
      {"beginTick": 100, "endTick": 200, "allowedVehicles": ["bus", "microtransit"]}
    ]
  }
]
```

Use exactly one of `laneOrigId` (SUMO string) or `laneId` (internal integer).
Intervals must start at or after zero, have a positive duration and never overlap.
The end tick is exclusive. Allowed categories are `private_gv`, `private_ev`, `taxi`,
`bus` and `microtransit`. Use `["all"]` to admit every category or `[]` to close the lane.
See [WebSocket controls](websocket-api.md) for runtime changes.

## Parallel runs

`MULTI_THREADING` enables workers within one simulation. `N_THREADS` sets the worker
count and `N_PARTITION` sets the number of network partitions. Use a power of two
greater than one for the partition count. `ACTIVE_ROAD_STEPPING` lets workers skip
roads without queued or moving vehicles. When comparing experiments, save these settings,
the input files and the simulator revision with the [outputs](input-output.md).
