# Develop and deploy METS-R SIM

## Build and test

Use [JDK 25 or 27](installation.md) and run the Maven wrapper from the repository root.
The build compiles Java 25 bytecode, runs JUnit and packages the simulator, libraries
and distribution notices. Check `METS_R/target/surefire-reports/` for the test results.

```sh
sh ./mvnw clean verify
```

On Windows use `.\mvnw.cmd clean verify` in PowerShell.

VS Code and Eclipse use `METS_R/build/m2e/` for automatic builds so they can run
while Maven writes to `METS_R/target/`. If an existing workspace still uses
`target/classes` and Maven reports missing `.class` files during `testCompile`,
run **Java: Reload Projects** in VS Code or **Maven > Update Project** in Eclipse.

| Area | Source |
| --- | --- |
| Initialization, tick boundaries and shutdown | [ContextCreator](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/ContextCreator.java) |
| Run settings | [GlobalVariables](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/GlobalVariables.java) |
| Decision rules of drivers, travelers, taxis and chargers | [behavior](https://github.com/umnilab/METS-R_SIM/tree/master/METS_R/src/mets_r/behavior) |
| Server requests | [Connection](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/communication/Connection.java) |
| Tests | [JUnit suites](https://github.com/umnilab/METS-R_SIM/tree/master/METS_R/src/test/java/mets_r) |

To check that a change leaves results untouched, copy `mets-r.jar` and `lib/` from an
earlier build and compare it with the current one. The script runs short NYC scenarios
that cover each driving model, private trips, taxis, buses and charging.

```sh
python integration/performance/compare_scenarios.py ../baseline/mets-r.jar
```

Pass scenario names to `--only` to run a subset and raise `--jobs` to run more at once.

The scenarios `queued_ev_trips` and `k_shortest_paths` need a baseline that contains
the `mets_r.behavior` package. Older builds crash in the first and take hours in the second.

When changing a configuration property, update the sample [Data.properties](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/data/Data.properties)
and [configuration guide](configuration.md) together. Include client migration advice for
[WebSocket](websocket-api.md) and [output format](input-output.md) changes.

## Change a decision rule

Each kind of decision has an interface in `mets_r.behavior` that extends `Behavior`.
[Behaviors](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/src/mets_r/behavior/Behaviors.java)
holds the implementation in use, chosen once at startup.

| Interface | Decides | Implementations |
| --- | --- | --- |
| `CarFollowingBehavior` | Acceleration, given the vehicle ahead | `HermanCarFollowing`, `KraussCarFollowing`, `IdmCarFollowing`, `Wiedemann74CarFollowing`, `Wiedemann99CarFollowing` |
| `LaneChangingBehavior` | When to change lanes and which gaps to accept | `AhmedLaneChanging`, `Lc2013LaneChanging` |
| `RouteChoiceBehavior` | How many shortest paths to compare and which one to take | `ShortestPathChoice`, `LogitPathChoice` |
| `PassengerBehavior` | Bus or taxi, ride sharing and how long to wait | `LogitPassenger` |
| `TaxiBehavior` | Matching requests to taxis and relocating idle taxis | `ZoneBasedTaxi` |
| `ChargingVehicleBehavior` | When, where and with which charger to charge | `PrivateCharging`, `FleetCharging` |
| `ChargingStationBehavior` | Which charger a car gets if it has not chosen one, and how fast it charges | `TaperedCharging` |

To add a rule, implement the interface and select the new class in `Behaviors`.
Add a setting to choose between rules once there are two.

- Keep no state in the class. One instance serves all agents and worker threads.
  Store values of a vehicle, zone or station on that object.
- Take random numbers only from the generator passed in or owned by the agent.
  Changing how many are drawn, or their order, changes the results of every run.

## Package the runtime

Distribute `METS_R/target/mets-r.jar` alongside `target/lib/` and `target/legal/`.
The latter contains the generated dependency inventory `dependencies.txt`, licenses and
library source archives. See the [project license](https://github.com/umnilab/METS-R_SIM/blob/master/LICENSE)
and [third-party notices](https://github.com/umnilab/METS-R_SIM/blob/master/THIRD-PARTY-NOTICES.txt).

To build a local container after Maven succeeds, run from the repository root.

```sh
docker build -t mets-r-sim:local .
```

The [Dockerfile](https://github.com/umnilab/METS-R_SIM/blob/master/Dockerfile) places the runtime under `/opt/metsr/`
and starts Java in `/home/test` as user 10001. Mount a writable run directory containing
`data/Data.properties` at `/home/test`. For example, from the repository root on Linux
or macOS, use the offline `nyc-run` directory prepared in the [installation guide](installation.md).
Ensure user 10001 can write to the directory.

```sh
run_dir=$(cd ../nyc-run && pwd) && docker run --rm -v "$run_dir:/home/test" mets-r-sim:local
```

For a managed launch with Python, follow the [HPC quick start](https://github.com/umnilab/METS-R_HPC#run-your-first-simulation).
[Scenic](https://docs.scenic-lang.org/en/latest/language_reference.html) scenarios and Kafka experiments are optional workflows.

## Verify and publish images

The [simulator workflow](https://github.com/umnilab/METS-R_SIM/blob/master/.github/workflows/simulator.yml)
tests the Java build on both JDKs. On Java 25 it also checks the image's license inventory,
checks out the pinned HPC launcher and applies the [integration patch](https://github.com/umnilab/METS-R_SIM/blob/master/integration/METS-R_HPC/simulation_launch.patch).
The [container test](https://github.com/umnilab/METS-R_SIM/blob/master/integration/METS-R_HPC/test_container.py) exercises launch,
WebSocket control, snapshots and shutdown.

For an upstream master push, published release or authorized manual master build with
`publish` enabled, the workflow publishes the tested image to
`ghcr.io/umnilab/mets-r_sim` with a `sha-` tag followed by the full commit hash.
Only a build of the current master head updates `java25`.

For repeatable experiments, copy the verified image reference with its `sha256` digest
from the workflow summary. Record the SIM and HPC revisions, JDK, seed, configuration,
input data and worker count. When benchmarking, compare identical workloads and record
the output settings and elapsed time alongside the [aggregate reports](input-output.md).
