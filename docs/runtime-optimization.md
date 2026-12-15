# Java 25 performance study, 15 December 2026

## What changed

The reference is the standalone Java 25 distribution from 14 December, before this optimization pass. Both builds use Maven, the same Java runtime and the same model settings. The figures below isolate this pass from the earlier Java and Repast migration.

A baseline Java Flight Recorder run contained 4,412 execution samples after startup. Of those, 1,896 included deterministic routing, 572 included a signal partition task, and 392 included the transfer-priority calculation. These are inclusive sample counts. They exclude most waits and cannot predict wall-time savings directly.

- [Routing](../METS_R/src/mets_r/routing/IndexedRouting.java) indexes the directed graph for unrestricted, deterministic route searches. The index keeps the original adjacency order and references the live edge weights. Each search reuses predecessor arrays and clears its heap handles on completion. Changes to topology rebuild the index. Filtered searches, K-shortest paths and single-source queries retain their JGraphT implementations.
- [Signals](../METS_R/src/mets_r/facility/SignalContext.java) are grouped by deadline. The existing five-tick refresh still defines when NYC signal changes become visible. The code skips signals whose deadline is in the future and catches up short phases in the existing state machine. Timing controls, restoring state, adding and removing signals invalidate the schedule. This avoids scanning all 53,786 signals at each of 7,201 refreshes.
- [Vehicle transfers](../METS_R/src/mets_r/mobility/VehicleContext.java) evaluate movement priority once per queued vehicle. The four priority groups are processed in order and sorted stably by vehicle ID within each group. The road phases still finish before transfers begin.

The two JVM switches `-Dmetsr.indexedRouting=false` and `-Dmetsr.signalCalendar=false` independently restore the old graph search or signal scan for diagnostics. Place JVM options before `-jar`. The transfer change remains active with either switch.

## Results

Five fresh JVMs per build ran in the order shown. Each simulated two hours of NYC at 0.2 seconds per tick, 4,000 taxis, 40 buses, seed 42, no private demand, eight workers and partitions, cached neighbors and active-road stepping. Windows x64, Temurin 25.0.5.1 and a 1–8 GiB heap were common to all trials. The local benchmark sampled vehicles on every tick. WebSocket synchronization, Kafka, trajectory and aggregate writers, and Flight Recorder were off for these timings.

| Build | Wall s | Process CPU s | Startup s | Simulation and sampling s | Peak working set MiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| Optimized A | 31.37 | 126.77 | 10.71 | 20.31 | 4,729 |
| Reference A | 38.57 | 156.16 | 10.51 | 27.73 | 3,800 |
| Reference B | 38.77 | 143.52 | 10.81 | 27.55 | 5,544 |
| Optimized B | 31.21 | 134.20 | 10.87 | 20.03 | 4,714 |
| Optimized C | 29.77 | 127.91 | 11.02 | 18.42 | 4,631 |
| Reference C | 39.47 | 142.44 | 10.96 | 28.16 | 4,825 |
| Reference D | 39.08 | 154.64 | 10.66 | 28.08 | 4,699 |
| Optimized D | 28.35 | 119.36 | 10.60 | 17.45 | 3,805 |
| Optimized E | 28.28 | 119.77 | 10.25 | 17.70 | 4,686 |
| Reference E | 38.92 | 151.45 | 10.32 | 28.32 | 4,804 |

Mean wall time fell from 38.96 to 29.80 seconds (23.5%). Process CPU time fell from 149.64 to 125.60 seconds (16.1%). The simulation and sampling phase fell from 27.97 to 18.78 seconds (32.9%). Median wall and CPU reductions were 23.5% and 16.3%. Startup was essentially flat. Peak memory varied substantially, so keep existing memory limits.

Per 1,000 comparable jobs, the measured difference is approximately 6.68 process CPU-hours or 2.55 hours of serial machine occupancy. These numbers apply to this workload on this host. Billing depends on how hosts are allocated. The comparison measures the combined effect of the three changes. It does not isolate each one's contribution. Separate profiling, exploratory and output-validation runs are excluded from the table.

### Where to measure next

A separate optimized profile showed deterministic routing in 946 of 2,832 samples and worker synchronization in 763. The next useful experiment is to measure completed simulations per host-hour at different worker counts, holding the total CPU allocation fixed. In particular, compare two four-worker runs with one eight-worker run on the same eight CPUs. Preserve the random seed and recheck outputs for each partition count. These are opportunities for further tests and carry no assumed savings.

## Behavior checks

All ten runs reached tick 36,000 and matched on all 26 non-timing fields, including 470 taxi requests, 27 bus requests and 393 completed roundabout visits. Both the speed-limit and traversal CSV files matched byte for byte across all ten runs. The [trial data and checksums](runtime-optimization-results.json) include the raw process times and matched metrics.

## Output-enabled runs

The original binary writer read live zones and chargers after the simulation had advanced. Two runs of the same reference build disagreed on 50,820 of 928,800 reconstructed zone records and 12 charger records. The energy totals also depended on worker completion order. All 815,897 vehicle records and 169,010 link records agreed when compared by content.

The [collector](../METS_R/src/mets_r/data/output/DataCollector.java) now captures facility changes at the sampled tick boundary and retains frames even if no vehicle moved. The [binary writer](../METS_R/src/mets_r/data/output/BinaryTrajectoryOutputWriter.java) drains the queue without a fixed five-millisecond delay after each frame. Each chunk starts with a full sample, including after loading a snapshot. Schema 9 stays unchanged. [TickSnapshot](../METS_R/src/mets_r/data/output/TickSnapshot.java) sums energy in vehicle ID order within each group, using double precision until the final conversion. Consumers comparing to old output should expect corrected facility timing and small differences in energy rounding.

The packaged CLI ran the same NYC scenario with aggregate CSV and binary output on. In order, optimized A took 27.75 s, reference A 40.94 s, reference B 41.34 s and optimized B 29.68 s. The mean fell from 41.14 to 28.71 s (30.2%). This smaller exploratory sample includes writer changes and excludes the benchmark's extra per-tick sampling. The final change to sort link records by internal segment ID came after these timings. Treat this figure separately from the headless measurements above.

### Verification

To isolate model changes from the output correction, a copy of the reference JAR received only the final `DataCollector`, `TickSnapshot`, `LinkSnapshot` and `BinaryTrajectoryOutputWriter` classes, including nested classes. Two comparisons with this control matched byte for byte across all 18 binary chunks, all 3,600 frames and the manifest. The eight CSVs agreed after excluding the NetworkLog wall-clock column and allowing BusLog rows within one tick to appear in a different order. No numeric tolerance was applied.

The first pair overlapped other builds and integration tests (80.86 s control, 83.02 s optimized). A sequential repeat without those jobs took 49.35 s and 32.11 s respectively. Both pairs served as correctness checks. The five runs per build above provide the basis for the CPU estimate.

All 27 Maven tests passed on Windows with Java 25 and on Linux with Java 27. All 18 upstream HPC launcher tests passed with the one-file patch. Docker Desktop ran the Linux amd64 image through the patched launcher with WebSocket control, save, load, reset, signal changes, replay, trajectory chunk checks, JFR and shutdown. The publication workflow passed actionlint and a local simulation of the publish commands. A live GHCR push and a run on an HPC cluster remain unverified.

## Reproduce the output check

Keep the previous standalone distribution, including its sibling `lib/`, then build the candidate. From the repository root run

```sh
python integration/performance/compare_nyc.py /path/to/previous/mets-r.jar --minutes 120
```

The script creates two working directories under `build/` and writes `results.json` with file fingerprints, per-group differences and maximum field errors. The comparison checks all encoded values including sparse updates, removals and reconstructed states. It ignores record order within a trajectory group or a BusLog tick, and drops the wall-clock column from NetworkLog. Use `--strict` to also check ordering and layout via SHA-256. Comparing with the original writer will flag the timing and rounding differences above. To check repeatability, pass `METS_R/target/mets-r.jar` as the baseline too.
