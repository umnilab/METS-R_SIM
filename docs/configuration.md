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
| `LANE_CHANGING_MODEL` | Select `AHMED` or `LC2013`. |

A controller can take over dispatching, repositioning or charging through
`DISPATCHING_CONTROLLED_BY_CONTROL_APIS`, `REPOSITIONING_CONTROLLED_BY_CONTROL_APIS`
or `CHARGING_CONTROLLED_BY_CONTROL_APIS`. Enable only the decisions the controller will make.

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
