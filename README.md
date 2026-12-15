# METS-R SIM

METS-R simulates road traffic, ride-hailing, microtransit and electric vehicle charging.
Use it to study how travel demand, vehicle controls and fleet operations affect mobility and energy use.

[Documentation](https://umnilab.github.io/METS-R_doc/) · [Video demo](https://user-images.githubusercontent.com/7522913/203042173-8eaa13db-bcdc-4fc3-aa54-40d3640fa6ee.mp4) · [Research paper](https://doi.org/10.1016/j.simpat.2024.102898)

## Run your first experiment

**For Python and Docker**, start with the [METS-R_HPC quick start](https://github.com/umnilab/METS-R_HPC#run-your-first-simulation).
It uses a prebuilt simulator to advance a Town05 scenario by ten ticks.
Then follow the [notebook setup](https://github.com/umnilab/METS-R_HPC/blob/master/docs/installation.md)
and open the [basic tutorial](https://github.com/umnilab/METS-R_HPC/blob/master/tutorials/basic_tutorial.ipynb)
to query traffic and control vehicles.

## Build and run

**For standalone Java**, install JDK 25 or 27 and clone this repository.
The Maven wrapper handles the build. You can run the included New York City scenario offline.

1. In [METS_R/data/Data.properties](METS_R/data/Data.properties), set these four values for a one-minute simulation.
   The supplied settings otherwise run for 1,800 simulated minutes and enable WebSocket and Kafka services.

   ```properties
   V2X = false
   ENABLE_NETWORK = false
   SYNCHRONIZED = false
   SIMULATION_STOP_TIME = 1
   ```

2. From the repository root, build and launch on Linux or macOS.

   ```sh
   sh ./mvnw clean verify
   cd METS_R
   java -Xmx6g -jar target/mets-r.jar
   ```

   On Windows, use PowerShell.

   ```powershell
   .\mvnw.cmd clean verify
   Set-Location METS_R
   java -Xmx6g -jar target/mets-r.jar
   ```

3. Check for `Finished sim` and a successful exit. Open `agg_output/` for CSV reports
   and `trajectory_output/` for the binary recording and its `manifest.json`.
   Use [METS-R Vis](https://engineering.purdue.edu/HSEES/METSRVis/) to explore the recording.

See [installation and troubleshooting](docs/installation.md) for JDK selection and isolated runs.

## Guides and reference

- [Configure a simulation](docs/configuration.md) for offline or interactive runs.
- [Prepare input files and interpret outputs](docs/input-output.md), including binary versions 8 and 9.
- [Use the WebSocket API](docs/websocket-api.md) for queries, vehicle creation and lane access.
- [Develop and deploy SIM](docs/development.md) with Maven, Docker and GitHub Actions.

## Citation and license

If you use METS-R in research, please cite Lei et al. (2024), *METS-R SIM*,
Simulation Modelling Practice and Theory 132, 102898.
See [publications and contributors](docs/publications.md) for the full citation, project history and contacts.

UMNILAB licenses `METS_R/src/mets_r` and `METS_R/data` under [CC BY 4.0](LICENSE).
[Third-party notices](THIRD-PARTY-NOTICES.txt) cover the separate libraries.
