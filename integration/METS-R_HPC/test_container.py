"""Run the local image through a patched checkout of METS-R_HPC, without Kafka."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
from types import SimpleNamespace

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
IMAGE = "ghcr.io/umnilab/mets-r_sim:local"


def launch(hpc, run):
    sys.path.insert(0, str(hpc.resolve()))
    from utils.simulation_launch import run_simulation_in_docker

    source = ROOT / "METS_R" / "data"
    settings = {
        "SYNCHRONIZED": "true", "ENABLE_NETWORK": "true", "V2X": "false",
        "NETWORK_LISTEN_PORT": "52731", "ENABLE_DATA_COLLECTION": "true",
        "ENABLE_JSON_WRITE": "false", "ENABLE_TRAJECTORY_BINARY_WRITE": "true",
        "JSON_TICKS_BETWEEN_TWO_RECORDS": "2", "TRAJECTORY_BINARY_TICK_LIMIT_PER_FILE": "2",
        "TRAJECTORY_BINARY_DEFAULT_PATH": "trajectory_output",
        "ENABLE_AGGREGATE_WRITE": "false", "ENABLE_METRICS_DISPLAY": "false",
    }
    config = (source / "Data.properties").read_text(encoding="utf-8")
    config = re.sub(r"(?m)^(\w+\s*=\s*)data/", r"\1/opt/metsr-inputs/", config)
    for key, value in settings.items():
        config, count = re.subn(rf"(?m)^{key}\s*=.*$", f"{key} = {value}", config)
        if count != 1:
            raise ValueError(f"Expected one setting for {key}")
    (run / "data").mkdir()
    (run / "data/Data.properties").write_text(config, encoding="utf-8")
    options = SimpleNamespace(
        num_simulations=1, sim_dirs=[str(run)], verbose=False,
        sim_dir="/opt/METS-R_SIM/METS_R/", repast_plugin_dir="/opt/Eclipse/plugins/",
        java_path="/opt/jdk/bin/", java_options="-Xms1G -Xmx5G",
        docker_image=IMAGE, docker_cpus=min(4, os.cpu_count() or 1), docker_memory="7g",
        docker_network="bridge", docker_args=["-p", "127.0.0.1:52731:52731"],
        enable_jfr=True, jfr_unlock_commercial_features=True,
        thin_run=True, thin_run_data_source=str(source),
    )
    return run_simulation_in_docker(options)[0]


def check_trajectories(run):
    # The three runs are initial, loaded from tick 10, and reset. In
    # particular, a load must not fabricate records for the previous run.
    sys.path.insert(0, str(HERE.parent / "performance"))
    from trajectory_compare import frames

    recorded = []
    for path in (run / "trajectory_output").glob("*/manifest.json"):
        metadata = json.loads(path.read_text(encoding="utf-8"))
        first_ticks = {chunk["firstTick"] for chunk in metadata["chunks"]}
        ticks = []
        for tick, frame in frames(path.parent):
            ticks.append(tick)
            if tick in first_ticks:
                for group in ("zone", "chargingStation"):
                    expected = len(metadata[group + "Dictionary"])
                    if not expected or len(frame[group]) != expected:
                        raise RuntimeError(f"Incomplete {group} state at tick {tick}")
        recorded.append(ticks)
    if sorted(recorded) != [[2, 4], [2, 4, 6, 8, 10, 12], [12, 14]]:
        raise RuntimeError(f"Unexpected output around load/reset: {recorded}")


def exercise(handle, run):
    try:
        print("Launching", handle.command, flush=True)
        # Register before sending END because the launcher uses docker --rm.
        with subprocess.Popen(["docker", "wait", handle.container_id],
                              stdout=subprocess.PIPE, text=True) as waiter:
            try:
                # A published Docker port can accept TCP before Jetty has bound
                # the socket. Wait for the simulator itself to announce readiness.
                deadline = time.monotonic() + 180
                log_path = run / "logs/mets_r.log"
                while not (log_path.exists() and "WebSocket listening on port 52731"
                           in log_path.read_text(encoding="utf-8", errors="replace")):
                    if waiter.poll() is not None or time.monotonic() > deadline:
                        raise RuntimeError("Simulator failed to start the control API")
                    time.sleep(0.5)
                node = ["node"]
                if subprocess.check_output(["node", "-p", "typeof WebSocket"], text=True).strip() != "function":
                    node.append("--experimental-websocket")
                subprocess.run([*node, str(HERE / "smoke.mjs")], check=True, timeout=315)
                status, _ = waiter.communicate(timeout=45)
                if waiter.returncode or status.strip() != "0":
                    raise RuntimeError(f"Container exit status {status!r}")
            finally:
                if waiter.poll() is None:
                    waiter.terminate()
        if not (run / "profiles/metsr_0.jfr").stat().st_size:
            raise RuntimeError("Expected nonempty Flight Recorder profile")
        check_trajectories(run)
        log = (run / "logs/mets_r.log").read_text(encoding="utf-8")
        for event in ("Building subcontexts", "VehicleContext creation", "Finished sim"):
            if not re.search(rf"(?m)^\d+ .*{event}", log):
                raise RuntimeError(f"Missing startup or shutdown log event {event}")
    except BaseException:
        subprocess.run(["docker", "logs", "--tail", "40", handle.container_id])
        if (run / "logs/mets_r.log").exists():
            print((run / "logs/mets_r.log").read_text(encoding="utf-8")[-4000:])
        handle.cleanup()
        raise


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("hpc", type=Path, help="Patched METS-R_HPC checkout")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="metsr-smoke-") as temp_dir:
        run_dir = Path(temp_dir).resolve()
        exercise(launch(args.hpc, run_dir), run_dir)
