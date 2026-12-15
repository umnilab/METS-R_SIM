# Run the standalone Java simulator

Use this workflow to run the supplied NYC data locally or test changes to the simulator.
For interactive Python experiments with a prebuilt image, use [METS-R_HPC](https://github.com/umnilab/METS-R_HPC#run-your-first-simulation).

## Choose a JDK

Install JDK 25 or 27. The [Maven build](https://github.com/umnilab/METS-R_SIM/blob/master/METS_R/pom.xml) targets Java 25
and downloads dependencies from Maven Central and OSGeo. You can build and run directly from a terminal without Eclipse, Repast or a separate Maven installation.

```sh
git clone https://github.com/umnilab/METS-R_SIM.git
cd METS-R_SIM
```

From the repository root, check `java -version` and `sh ./mvnw -v`
(`.\mvnw.cmd -v` on Windows). Both should report Java 25 or 27.

### Choose Java for a Windows session

If Windows finds an older runtime, point `JAVA_HOME` to the JDK directory containing
both `bin\java.exe` and `bin\javac.exe`. Replace the example path in PowerShell.

```powershell
$env:JAVA_HOME = 'C:\path\to\jdk-25'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\mvnw.cmd -v
java -version
```

Alternatively, put the absolute JDK path on one line without quotes in the ignored file
`.mvn\java-home.txt`. The Windows Maven wrapper reads this fallback only when
`JAVA_HOME` is missing or lacks `bin\javac.exe`. To select the same Java runtime
for direct launches, run these commands from the repository root.

```powershell
$env:JAVA_HOME = Get-Content .\.mvn\java-home.txt -First 1
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
```

Update the path if an IDE or JDK upgrade moves that directory.

## Build and prepare an isolated run

Run `sh ./mvnw clean verify` on Linux or macOS, or `.\mvnw.cmd clean verify` on Windows.
The build runs the unit tests and creates `METS_R/target/mets-r.jar`.
Keep `lib/` and `legal/` beside the JAR when copying it.

SIM reads `data/Data.properties` relative to the current working directory.
Use a separate writable directory per run to keep scenario changes and output files together.
For example, make a new directory alongside the repository on Linux or macOS.

```sh
mkdir ../nyc-run
cp -R METS_R/data ../nyc-run/
cd ../nyc-run
```

On Windows, use PowerShell.

```powershell
New-Item -ItemType Directory -Path ..\nyc-run
Copy-Item -LiteralPath METS_R\data -Destination ..\nyc-run -Recurse
Set-Location ..\nyc-run
```

## Run one simulated minute

Edit the copied `data/Data.properties` and replace these four values.
This runs without a Kafka broker, WebSocket client or Docker.

```properties
V2X = false
ENABLE_NETWORK = false
SYNCHRONIZED = false
SIMULATION_STOP_TIME = 1
```

From `nyc-run` launch the JAR in the adjacent checkout.

```sh
java -Xmx6g -jar ../METS-R_SIM/METS_R/target/mets-r.jar
```

Look for `Events scheduled!` and `Finished sim`, then check the process exited successfully.
With the supplied 0.2-second step the last tick is 300.
Open `agg_output/4000_40/` for CSV files and the timestamped directory inside
`trajectory_output/` for `manifest.json` and the binary recording.

If SIM cannot read `data/Data.properties`, check the working directory.
If it waits at tick zero, check `SYNCHRONIZED`.
See [configuration](configuration.md) for longer runs and [input and output files](input-output.md) for the data formats.
