# METS-R production migration and compute estimate

14 December 2026 · Windows x64 · METS-R revision `eb84c1f` · local NYC workload

**Use Java 25 LTS for production, run CI on Java 25 and 27, and keep the existing traffic model.** [Oracle lists Java 27 as the latest release and 25 as the latest LTS](https://www.oracle.com/java/technologies/downloads/). Compile with [`maven.compiler.release=25`](https://maven.apache.org/guides/mini/guide-java-target.html) for both. Pin [Maven 3.10.3](https://maven.apache.org/download.cgi) with the [Maven Wrapper](https://maven.apache.org/wrapper/). Maven itself supports Java 8. The current [Eclipse configuration](../METS_R/.classpath) targets 1.8 and uses a Repast-managed classpath. This workstation's baseline runs on Repast 2.7's Java 11.0.4.

## What the experiment establishes

**Plan around a 10% reduction in CPU consumption for comparable short, headless jobs.** Treat that as a provisional estimate pending full-horizon runs. Maven helps make builds reproducible when dependency and plugin versions are pinned. Switching build tools alone should save no simulation time.

The first four runs compare the two runtimes using the same Java 11-compiled model, Repast and dependency set. Java 25.0.5.1 saved **10.9% of process CPU time** and **11.3% of elapsed time** on average. The two CPU reductions were 10.7% and 11.2%. Elapsed reductions ranged from 7.4% to 14.8%. Initialization fell from 30.52 to 24.57 seconds and movement including sampling from 69.15 to 63.98 seconds. Long runs spend less of their time starting up.

For 1,000 such jobs the observed difference is **8.32 process CPU-hours** or **3.14 elapsed machine-hours** when run back to back. Use CPU-hours for metered CPU consumption and machine-hours for dedicated instances that can be released when the job finishes. Reserved machines cost the same if left running. For a workload with 60% of its time in the measured work and the rest in unchanged output or controller waits, an 11.3% elapsed reduction translates to about 6.8% overall.

### Individual trials

| Trial | Wall s | CPU s | Init s | Movement s | Peak GiB |
|---|---:|---:|---:|---:|---:|
| repast25-a | 89.12 | 253.42 | 22.37 | 66.04 | 4.14 |
| repast11-a | 104.63 | 283.69 | 32.78 | 70.83 | 5.65 |
| repast11-b | 96.25 | 263.52 | 28.25 | 67.47 | 6.39 |
| repast25-b | 89.14 | 233.89 | 26.78 | 61.93 | 4.87 |
| loop25-a | 75.77 | 213.50 | 22.97 | 52.33 | 5.11 |
| loop25-b | 83.16 | 240.41 | 24.09 | 58.61 | 4.15 |
| repast25-c | 82.96 | 240.66 | 24.16 | 58.35 | 4.09 |

The Java 25 Repast runs B and C bracket the two Java 25 direct-loop trials. The loop averaged 4.3% less CPU and 7.6% less elapsed time against those controls. The second loop trial (83.16 s, 240.41 CPU-s) and the final Repast trial (82.96 s, 240.66 CPU-s) were effectively tied. **Budget no additional saving for the scheduler yet.** The first comparison and this one share a control. Do not add the percentages.

All seven completed at tick 36,000. All 26 non-timing fields matched the prior reference, including 470 taxi requests, 27 bus requests and 393 completed roundabout visits. The roundabout speed-limit and traversal CSVs matched byte for byte. These checks cover selected observations. They do not establish full trajectory or cross-JVM snapshot equivalence.

### Workload and limits

Each row is a fresh JVM, in execution order. NYC simulated two hours at 0.2 s per tick, with 4,000 taxis, 40 buses, no private demand, seed 42, eight partitions and workers, active-road stepping, cached neighbors and a 1–8 GiB JVM heap. The driver sampled vehicle motion. Networking, synchronized control, Kafka, trajectory and aggregate output were off. The [usual configuration](../METS_R/data/Data.properties) enables several of these. The timing series used neither Flight Recorder nor the Repast GUI. It did not measure Java 8 or 27.

Wall time covers process launch through exit. CPU is process user plus kernel time across threads. Init and movement are internal timers and exclude some process overhead. Peak working set measures resident process memory, including native memory. It does not establish the minimum heap size. The direct loop also changes how model code reads the tick. It still uses Repast contexts, geography, graph and initialization. It covers only the free-running parallel fixture. A lower time for this prototype cannot establish savings for removing all of Repast.

The initial unmodified launch on Java 25 failed in Repast's CGLIB callback setup at `ClassLoader.defineClass`. GeoTools 19.1 also reported a buffer cleanup error. For the experiment the Repast runs on 25 opened `java.base/java.lang`, `java.base/java.nio` and `java.base/jdk.internal.ref` to unnamed modules. The direct loop used only the last two. These flags are temporary diagnostic workarounds. Retire them as callbacks and old GIS libraries are replaced.

A previous local Java 11 Flight Recorder profile, taken before a routing optimization, had 5,337 of 8,087 post-warmup Java execution samples in shortest-path computation. Reading from the executing method toward its callers, only six samples encountered Repast scheduler code before any METS-R frame. Sampling misses waits and JVM work. It does not isolate elapsed savings. If throughput is the main reason to invest, profile the current router and signal scans again. Measure those changes separately from the build migration.

### Release test

Run at least five interleaved repetitions per variant on a quiet production-class host. Compare the current baseline, new JVM, new loop, new graph and new GIS layer separately. Include a 30-hour NYC run, representative production output, one synchronized client, serial mode, a small map, reset and save/restore. Report median and spread of CPU-seconds per simulated hour, elapsed time, peak memory, GC pauses, startup and p95 step latency. Record actual output volume and controller wait time. Compare tick traces, vehicle counts, energy and service totals, selected routes, geometry and output schemas before accepting any saving.

## Java 25 build check

I compiled all 74 model sources and 15 local test and benchmark sources with Maven 3.9.6, compiler plugin 3.11.0 and Temurin 25.0.5.1, targeting release 25. The Maven-built model completed a separate 1,500-tick NYC smoke test using the installed Repast runtime and compatibility flags. I ran the 12 regression groups separately. All returned success, but the bus-restart test logged a caught null-pointer exception during acceleration. The fixture omits the junction context. I reproduced the same error on Java 11. Fix that fixture and make unexpected simulation errors fail CI before treating it as a release gate.

This was an offline compilation experiment. It used 26 explicitly staged local artifacts, including selected Repast-provided libraries and JHeaps classes extracted from the existing JGraphT bundle. The first attempt without JHeaps failed at [VehicleRouting](../METS_R/src/mets_r/routing/VehicleRouting.java#L251). The trial POM cannot resolve those local artifacts from a clean checkout. Replace them with published coordinates and normal transitive resolution. Keep the Repast reference runner separate while the production model sheds its last Repast imports.

Local evidence is under `build/production-study-20261214/` in this workspace. The directory is Git-ignored. It contains `maven/pom.xml`, `maven/inputs.sha256`, `direct-loop.diff`, `verified-results.json`, the individual logs and `compare.py`. The comparison used the local `NativeBehaviorBenchmark` and the earlier `routing-performance-results.json` under `METS_R/regression/access_roundabout/benchmark/`. No simulator sources, configuration, Eclipse build files or project dependencies were changed.

## How to migrate

**Keep the traffic model and the partition workers.** Repast imports occur in 15 of 74 Java sources under `METS_R/src/mets_r`. Only [ContextCreator](../METS_R/src/mets_r/ContextCreator.java#L370) imports its scheduling API. The larger changes concern object ownership, GIS and the graph shared with routing.

1. **Freeze the reference outputs.** Keep the Java 11 runner for comparison. Move the driver, small input fixtures and representative regressions into version control. [The ignore rules](../METS_R/.gitignore) currently hide `regression/` and most of `test/`. Wrap the executable regression entry points in JUnit so CI reports the number of tests run. Pin the network, demand, neighbor cache, configuration, seed, worker count and expected results.
2. **Introduce a Maven build alongside Eclipse.** Set `METS_R` as the initial project base. Use the current `src` directory and include `mets_r/**/*.java` while the legacy tree exists. This leaves out the generated Groovy initializer and unrelated utilities. Pass configuration, input and output directories explicitly. [GlobalVariables](../METS_R/src/mets_r/GlobalVariables.java#L51) reads relative to the working directory and [snapshot loading](../METS_R/src/mets_r/SnapshotUtil.java#L1228) writes there. Give each run its own writable directory.
3. **Replace callback dispatch.** Give one thread ownership of logical time and a boundary queue. Keep [ThreadedScheduler](../METS_R/src/mets_r/ThreadedScheduler.java#L218) and its barriers between road phases and transfers. On the serial path, loop over roads once per phase in the same order as the reference. This retires two scheduled callbacks per road. Keep a single JVM per simulation until static state, random streams, workers and output handles belong to each run.
4. **Replace Repast data structures in small changes.** First keep the existing `ContextCreator.get…()` methods and resolve typed fields instead of repeated string searches. Then replace inheritance with the ordered maps already in [FacilityContext](../METS_R/src/mets_r/facility/FacilityContext.java#L12). A removal must update every spatial index and graph. Migrate routing and GIS separately using the checks below.
5. **Ship a headless launcher.** Expose a run object with initialize, advance, reset, restore and close operations. Keep process exit in the CLI. Have the launcher select optional WebSocket, Kafka and output implementations at startup. Default the batch launcher to local execution, and supply an explicit configuration matching today's service outputs. Build one application JAR and a Maven-resolved `lib/` directory with a reproducible launch command. Test from a clean machine without Eclipse, Repast, manually installed JARs or module-opening flags.

### How to build during the transition

Start with one production Maven module and a separate legacy comparison runner. Resolve public artifacts from Maven Central and the OSGeo release repository. For Repast-specific binaries with no published equivalent, have a bootstrap script verify checksums and install the pinned artifacts from an existing Repast installation into a separate local Maven repository for the legacy build. Keep these dependencies out of the final runtime. Avoid absolute paths and Maven `systemPath` dependencies. Add a clean-cache CI job that runs `./mvnw clean verify` and launches the assembled distribution on a small fixture.

Keep the simulation and CLI together initially. Once direct references to Jetty and Kafka have moved out of model classes, make those integrations optional Maven modules. For example, [Road](../METS_R/src/mets_r/facility/Road.java#L2048) can send events through an interface implemented by a Kafka producer or a no-op sink. A batch build can then exclude the client and its transitive dependencies entirely.

### Semantics the loop must preserve

Run only the phases due on each tick. Collection opens first. Apply boundary commands and lane access before speed and network updates. Next come private demand, zones, signals and charging. Then run road phases, transfers and any intersection checks. Publish metrics, close collection and reach the STEP gate or the inclusive stop tick. Record and compare same-priority callbacks before changing their order. Initial refreshes run at tick 0. Road motion and lane access start at 1.

Preserve READY, absolute STEP targets and retry behavior. Block on a condition when paused, waking for commands and the heartbeat. Drain workers before reset or restore. Reject queued requests from earlier runs. Verify restored time, periodic refresh alignment, RNG continuation and the last output frame. Only acknowledge shutdown after writers and producers finish. The current [reset workaround](../METS_R/src/mets_r/ContextCreator.java#L796) exists because Repast may still own callbacks mid-tick.

### Dependency choices

| Area | Change | Compatibility check |
|---|---|---|
| Routing | Replace the [Repast/JUNG copy](../METS_R/src/mets_r/routing/VehicleRouting.java#L144) with one directed JGraphT graph and model-owned edges. Start with the existing algorithm and version. Declare `org.jgrapht:jgrapht-core` and retain its JHeaps dependency. | Compare equal-cost routes, K paths, turn permissions, edge identity, changes to weights, topology and route-cache invalidation. Preserve direct endpoint reads in [SimWeightedGraph](../METS_R/src/mets_r/routing/SimWeightedGraph.java#L15). |
| Geography | Use the [GeoTools BOM and OSGeo release repository](https://docs.geotools.org/stable/userguide/tutorial/quickstart/maven.html) for shapefile and referencing modules. Upgrade JTS to `org.locationtech.jts:jts-core` and migrate `org.opengis` interfaces together following the [upgrade guide](https://docs.geotools.org/stable/userguide/welcome/upgrade.html). | Test SUMO offsets, axis order, distances, exact geometry filtering after index lookup, moving objects and deletion. Preserve CSV-to-shape order and signed facility IDs. Test cold and cached starts on 25 and 27. |
| Communication | Put Jetty WebSocket and `org.apache.kafka:kafka-clients` behind interfaces. Pin a coherent Jetty release and adapt its server API separately. | Test controller responses, boundary commands, Kafka records and output flush. Batch jobs should start without a server or broker. |
| File formats and logging | Keep existing codecs during the clock change. Later consolidate JSON code and use a single logging API with one implementation. Declare Commons Math and the CSV parser explicitly. | Check numeric types, special floating values in snapshots, old save files, binary trajectory schema and API field names. |

The 26 JARs in `METS_R/lib` occupy 41.8 MiB. The two servlet API files have identical SHA-256 hashes. The 24.0 MiB JGraphT bundle duplicates the standalone core and supplies other classes. Removing it requires replacing those dependencies. Smaller downloads and fewer conflicts are packaging benefits. They imply no particular CPU reduction.
