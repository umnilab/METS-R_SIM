# Deploying standalone METS-R SIM

The Java 25 distribution consists of `METS_R/target/mets-r.jar` and its sibling `lib/` and `legal/` directories. The executable manifest names the runtime dependencies. The [Maven build](../METS_R/pom.xml) compiles only the model under `src/mets_r` and packages the logging configuration. The runtime uses a fixed tick sequence, the existing parallel road workers, a single JGraphT graph, JTS geometry and spatial indexing, GeoTools for coordinate transforms and shapefiles, Jetty for WebSocket control and Log4j 2 for logging. The old Repast scenario, Eclipse launcher, Groovy initializer and bundled libraries have been retired.

## Build the image

### How an update works

The [Dockerfile](../Dockerfile) describes what goes into every release. Make simulator changes in Java, dependency changes in Maven, and runtime changes in the Dockerfile. A `docker run -it ... /bin/bash` session is useful for inspection. Changes made inside that shell disappear when the container is removed. The automated workflow never calls `docker commit`.

| Familiar command | What happens in this project |
| --- | --- |
| `docker run -it IMAGE /bin/bash` | Optional for inspection. GitHub Actions starts a test container through METS-R_HPC. |
| `docker commit CONTAINER IMAGE` | Maven builds the simulator. Then `docker build` assembles a new image from the Java runtime, application JAR and dependencies. |
| `docker push IMAGE` | After tests pass, GitHub Actions pushes the tested image to GitHub Container Registry (GHCR). Only the current master build moves the `java25` tag. |

The GHCR address and a Docker Hub repository such as `ennuilei/mets-r_sim` are separate destinations. The current workflow publishes only to GHCR. The [HPC patch](../integration/METS-R_HPC/simulation_launch.patch) uses that exact repository name to select the standalone Java launch command. Retagging the image under a different repository name would also require updating that check.

### Local build and inspection

From the simulator repository root with a JDK and Docker running Linux containers, use

```sh
sh ./mvnw -B -ntp clean verify
docker build -t ghcr.io/umnilab/mets-r_sim:local .
docker run --rm -it --pull=never ghcr.io/umnilab/mets-r_sim:local /bin/bash
```

Use `.\mvnw.cmd -B -ntp clean verify` on Windows. See the [Windows Java setup](../README.md#build-and-run) if Maven cannot find a JDK. Inside the optional shell, use `java -version` and `ls /opt/metsr` to inspect the runtime, then `exit` to return to the host. These commands create and inspect the local image without publishing it. The [Dockerfile](../Dockerfile) copies the verified JARs and `legal/` into a Temurin 25 JRE image. Scenarios, logs, outputs, the Maven cache and simulator source tree stay on the host.

The image runs `java -jar /opt/metsr/mets-r.jar` by default in `/home/test` as UID/GID 10001. For a prepared run on Linux, set `RUN` to an absolute directory containing `data/Data.properties` and its inputs. The following offline example assumes the server, synchronization and V2X are disabled in that file.

```sh
docker run --rm --network none --memory 8g --user "$(id -u):$(id -g)" \
  --mount "type=bind,source=$RUN,target=/home/test" \
  ghcr.io/umnilab/mets-r_sim:local java -Xmx5g -jar /opt/metsr/mets-r.jar
```

Size the heap below the container memory limit to leave room for thread stacks, native memory, and mapped files. The example limits are for the NYC test. Keep the run mount writable, including `data/Data.properties`, which snapshot restore replaces. Supply private run directories for each JVM. Inputs can be shared through a separate read-only mount. Use container paths in the properties file, including the correct filename case. When changing networks, zones or chargers, regenerate the adjacent neighbor cache or remove that scenario's stale cache before sharing the inputs.

## Check the distribution notices

Maven generates `target/legal/dependencies.txt` from the resolved compile and runtime dependencies, including transitive libraries. It copies [LICENSE](../LICENSE), [THIRD-PARTY-NOTICES.txt](../THIRD-PARTY-NOTICES.txt) and [supplemental notices](../licenses/) into the same directory and into the application JAR's `META-INF/`. The full `legal/` directory also carries notices extracted from individual libraries and selected library source archives. Source archives stay outside the JVM classpath.

From the repository root, verify the Maven output and local image together with Python 3.10 or later.

```sh
python integration/check_distribution_licenses.py --image ghcr.io/umnilab/mets-r_sim:local
docker run --rm --pull=never ghcr.io/umnilab/mets-r_sim:local cat /opt/metsr/legal/dependencies.txt
```

The same check runs before publication. Omit `--image` to check just the Maven output. The check compares the report with the shipped libraries, verifies the notices inside the application JAR, and checks the image against the build using SHA-256.

When dependencies change, use a clean build. Maven fails if a dependency has no license declaration. Verify the upstream release terms before adding a version-specific [metadata override](../METS_R/src/license/override-THIRD-PARTY.properties). Review supplemental notices, bundled data, native components and library source availability as part of the upgrade. The generated inventory cannot infer file-specific terms such as those in the [GeoTools notices](../licenses/GeoTools-35.3-NOTICES.md).

The OSGeo repository lacks a sources classifier for jgridshift-core 1.3. Its [source ZIP](../METS_R/src/license/sources/jgridshift-core-1.3-sources.zip) contains the four core Java files, both relevant POMs and `lgpl.txt` from [the pinned upstream revision](https://github.com/geosolutions-it/jgridshift/tree/dc0cc5768341a0f4c125cb6a0c5f0ac4a0ea1e15). Refresh or retire that archive if the dependency changes. The Eclipse EMF 2.15.0 POMs list EPL 1.0 while their bundled `about.html` files identify EPL 2.0. Both texts and the original notices are retained for review.

## Change one file in METS-R_HPC

The [patch](../integration/METS-R_HPC/simulation_launch.patch) targets [utils/simulation_launch.py at a32dd0e](https://github.com/umnilab/METS-R_HPC/blob/a32dd0e7af0a3770e9740cf30c75d8ad6b3470f2/utils/simulation_launch.py). Run the following inside an HPC checkout alongside this repository.

```sh
git apply --check ../METS-R_SIM/integration/METS-R_HPC/simulation_launch.patch
git apply ../METS-R_SIM/integration/METS-R_HPC/simulation_launch.patch
```

Choose the image using the existing `docker_image` option or the environment variable below. An explicit option takes precedence. Existing callers that select the legacy image keep using the Repast command. Unset the override to return to the old default. The local Java and interactive launch paths in HPC are unchanged.

| Use | Image setting |
| --- | --- |
| Local build, never pull | `ghcr.io/umnilab/mets-r_sim:local` |
| Published Java 25 channel | `ghcr.io/umnilab/mets-r_sim:java25` |
| One published revision | `ghcr.io/umnilab/mets-r_sim:sha-<full-commit-sha>` |
| Reproducible experiment | `ghcr.io/umnilab/mets-r_sim@sha256:<digest>` |

```sh
export METSR_DOCKER_IMAGE=ghcr.io/umnilab/mets-r_sim:local
```

```powershell
$env:METSR_DOCKER_IMAGE = 'ghcr.io/umnilab/mets-r_sim:local'
```

Then use the existing HPC Docker launch command or notebook. The patch preserves JVM heap and profiling arguments, resource limits, network mode, working directory, scoped cleanup and both ordinary and thin input mounts. It removes obsolete commercial-feature and Log4j 1 switches. On Linux it maps the launching user's UID/GID unless the caller supplies a user. It recognizes the same GHCR path with a `docker://` prefix for the Apptainer exec command. Only the Docker path has been exercised with a live container.

- Use `SYNCHRONIZED = true` with `ENABLE_NETWORK = true` for controller-driven runs. Use a unique port per concurrent job. The API accepts commands that change state and access files. Keep it on a trusted network. HPC defaults to host networking. The integration test publishes a loopback-only port on a bridge.
- Set `V2X = false` when no broker is running. With V2X enabled, the default broker is `localhost:29092`. Use Docker's `--env METSR_KAFKA_BOOTSTRAP_SERVERS=host:port` through HPC's existing `docker_args` to change it.
- In thin mode, HPC mounts the shared data tree at `/opt/metsr-inputs` and the private working directory at `/home/test`. The latter holds the generated properties, logs, recordings, output and snapshots. Log entries in `logs/mets_r.log` retain the relative millisecond column used for HPC timings.

## Verify and publish

[Copy the short deployment note](docker-sticky-note.txt) for routine releases.

Run the integration check from this repository after building the local image and applying the patch. It needs Python 3.10+, Node 22+ with WebSocket support, Docker, at least 7 GiB of Docker memory, and loopback port 52731 free. The test requests up to four CPUs, uses the tracked NYC data and creates a temporary working directory. It starts the image via the real HPC launcher, checks READY and STEP, saves at tick 10, advances to 12, loads tick 10, advances to 14 and resets to zero. It changes a signal at tick 3, retries an `advanceAndSnapshot` command and checks that the second response replays tick 5 with the expected signal phase. It verifies exit status, logs, a nonempty JFR recording and the recorded ticks across save, load and reset. Every binary chunk must start with the full facility state.

```sh
python integration/METS-R_HPC/test_container.py ../METS-R_HPC
```

The [GitHub Actions workflow](../.github/workflows/simulator.yml) verifies Java 25 and 27, applies the patch to the pinned HPC revision and tests the Linux amd64 image. After the workflow and simulator changes land on `master`, a push or merge triggers publication automatically. Only the publishing job can write packages. It loads the tested image from the verification job, pushes `sha-<full-commit-sha>`, and writes the full digest reference to the Actions summary. The `java25` tag advances only for the current head of `master`. Older pending builds may be superseded by newer pushes.

Pull requests run verification only. Publishing a GitHub release creates a revision tag without changing `java25`. To retry manually, select **Actions → Build and publish METS-R SIM → Run workflow**, choose `master`, and check **Publish the verified image to GHCR**. For repeatable experiments or rollback, set the HPC image option to the full digest reference from a successful run. Changes take effect on the next launch. Running simulations continue with the image they started with.

The workflow uses the repository's [GitHub Actions token to publish a Docker image](https://docs.github.com/en/actions/tutorials/publish-packages/publish-docker-images). Check [GHCR visibility and access](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-container-registry) after the first push. For anonymous HPC pulls, make the package public. Private packages require read access and a registry login on each launch host.

For offline transfer, use `docker save -o mets-r-sim-java25-linux-amd64.tar ghcr.io/umnilab/mets-r_sim:local` on the build host and `docker load -i mets-r-sim-java25-linux-amd64.tar` on the launch host. Select the `:local` tag in HPC.

## Performance and validation

The [15 December performance study](runtime-optimization.md) covers the additional optimizations, binary trajectory verification and the measured CPU and wall time impact.

### Original migration on 14 December 2026

The final Java 25 build on Windows and the Java 27 clean-cache build in a Linux container each passed 14 tests. The one-file patch passed all 18 upstream launcher tests. The live Linux container passed the controller test above with the Windows Docker Desktop bridge. In a separate one-minute single-threaded Java 25 run, the simulator closed the binary trajectory at tick 300 with 30 sampled frames and wrote the aggregate CSV files. A live Kafka broker, Apptainer and the remote publication workflow remain untested. GeoTools reports a deprecated `Unsafe.invokeCleaner` call on Java 25.

The following comparison uses two fresh JVMs per build on the same Windows host. The baseline is revision `eb84c1f` running on Repast 2.7 and Java 11.0.4. The new runs use the final standalone JAR on Java 25.0.5.1 with the packaged Log4j 2 configuration. Each run simulated two NYC hours with seed 42, 4,000 taxis, 40 buses, eight workers and partitions, active-road stepping, cached neighbors and a 1–8 GiB heap. The same sampling logic collected vehicle and roundabout behavior. Private demand, networking, Kafka and trajectory and aggregate output were disabled. Timings include startup and sampling.

| Build and run | Wall seconds | Process CPU seconds | Peak working set MiB |
| --- | ---: | ---: | ---: |
| Repast 11 A | 104.63 | 283.69 | 5,789 |
| Repast 11 B | 96.25 | 263.52 | 6,540 |
| Standalone 25 C | 72.91 | 211.09 | 4,294 |
| Standalone 25 D | 70.79 | 224.56 | 3,818 |
| Reduction in mean | **28.5%** | **20.4%** | **34.2%** |

Two earlier standalone trials had a legacy logging flag and averaged 72.44 wall seconds and 220.59 CPU seconds. Including those trials gives a 28.2% wall and 19.9% CPU reduction. All four standalone runs matched the baseline on 26 non-timing fields at tick 36,000, including 470 taxi requests, 27 bus requests and 393 completed roundabout visits. The speed-limit CSV was byte-identical. All 393 traversal identifiers, entry ticks, exit ticks and durations matched. Nineteen peak speeds differed by at most 1.09 × 10⁻⁸ m/s. These comparisons cover selected observations only.

For 1,000 comparable jobs the final comparison amounts to roughly **15.5 process CPU-hours** saved or **7.9 hours** of serial machine occupancy. The runs were sequential groups with some overlapping development activity. They measure the combined migration, including library and runtime changes. Timing excludes Docker image pulls, live controller waits and production output workloads. Recheck representative full-length jobs before changing resource allocations or forecasting a cloud bill.
