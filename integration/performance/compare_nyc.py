"""Compare two standalone METS-R distributions with NYC CSV and binary output enabled."""
import argparse
from hashlib import sha256
from itertools import groupby
import json
from pathlib import Path
import re
import subprocess
import tempfile
import time

from trajectory_compare import compare

ROOT = Path(__file__).resolve().parents[2]


def scenario(minutes):
    data = ROOT / "METS_R/data"
    text = (data / "Data.properties").read_text(encoding="utf-8")
    text = re.sub(r"(?m)^(\w+\s*=\s*)data/", lambda m: m[1] + data.as_posix() + "/", text)
    settings = {
        "SIMULATION_STOP_TIME": minutes, "RANDOM_SEED": 42,
        "V2X": "false", "ENABLE_NETWORK": "false", "SYNCHRONIZED": "false",
        "ENABLE_AGGREGATE_WRITE": "true", "ENABLE_DATA_COLLECTION": "true",
        "ENABLE_TRAJECTORY_BINARY_WRITE": "true", "ENABLE_JSON_WRITE": "false",
        "ENABLE_METRICS_DISPLAY": "false",
        "AGG_DEFAULT_PATH": "agg_output", "TRAJECTORY_BINARY_DEFAULT_PATH": "trajectory_output",
    }
    for key, value in settings.items():
        text, count = re.subn(rf"(?m)^{key}\s*=.*$", f"{key} = {value}", text)
        if count != 1:
            raise ValueError(f"Expected one setting for {key}")
    return text


def fingerprint(path, *, order_bus_rows=False):
    digest = sha256()
    with path.open("rb") as stream:
        if path.name.startswith("NetworkLog-"):
            # Only the final wall-clock timestamp is independent of the model.
            for row in stream:
                digest.update(row.rsplit(b",", 1)[0] + b"\n")
        elif order_bus_rows and path.name.startswith("BusLog-"):
            # Bus workers can write in either order within the same tick.
            digest.update(next(stream))
            for _, rows in groupby(stream, key=lambda r: r.split(b",", 1)[0]):
                for row in sorted(rows):
                    digest.update(row)
        else:
            for block in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(block)
    return digest.hexdigest()


def run(java, jar, folder, properties):
    (folder / "data").mkdir(parents=True)
    (folder / "data/Data.properties").write_text(properties, encoding="utf-8")
    start = time.perf_counter()
    with (folder / "console.log").open("wb") as log:
        subprocess.run([java, "-Xms1g", "-Xmx8g", "-jar", str(jar.resolve())],
                       cwd=folder, stdout=log, stderr=subprocess.STDOUT, check=True)
    elapsed = time.perf_counter() - start
    manifest, = (folder / "trajectory_output").glob("*/manifest.json")
    metadata = json.loads(manifest.read_text(encoding="utf-8"))
    chunks = metadata["chunks"]
    if not chunks or metadata["activeChunk"] or not all(c["closed"] for c in chunks):
        raise RuntimeError(f"Incomplete trajectory in {folder}")
    outputs = {c["file"]: fingerprint(manifest.parent / c["file"]) for c in chunks}
    outputs["manifest.json"] = fingerprint(manifest)
    logs = list((folder / "agg_output").rglob("*.csv"))
    if len(logs) != 8:
        raise RuntimeError(f"Expected eight aggregate reports in {folder}")
    for log in logs:
        outputs[log.name.split("-")[0]] = fingerprint(log)
    frames = sum(c["tickCount"] for c in chunks)
    print(f"{folder.name} finished in {elapsed:.2f}s with {frames} frames", flush=True)
    return {"elapsed": elapsed, "frames": frames, "outputs": outputs}


def compare_runs(study, results, strict=False):
    folders = [study / label for label in results]
    before, after = (v["outputs"] for v in results.values())
    changed = sorted(k for k in before.keys() | after.keys() if before.get(k) != after.get(k))
    trajectory = compare(*(next((folder / "trajectory_output").glob("*/manifest.json")).parent
                           for folder in folders))
    print(f"Trajectory content differs in {trajectory['different_frames']} of {trajectory['frames']} frames.")
    csv_changes = [key for key in changed if key.endswith("Log")]
    if "BusLog" in csv_changes:
        bus = [next((folder / "agg_output").rglob("BusLog-*.csv")) for folder in folders]
        if fingerprint(bus[0], order_bus_rows=True) == fingerprint(bus[1], order_bus_rows=True):
            print("Only row order within a tick changed in BusLog.")
            csv_changes.remove("BusLog")
    report = {"runs": results, "changed_fingerprints": changed,
              "changed_csv_values": csv_changes, "trajectory": trajectory}
    (study / "results.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    if not trajectory["matches"] or csv_changes or (strict and changed):
        raise SystemExit(f"Outputs differ. See {study / 'results.json'}")
    print(f"All records match. {len(changed)} file fingerprints differ.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path, help="Prior mets-r.jar with its sibling lib directory")
    parser.add_argument("--candidate", type=Path, default=ROOT / "METS_R/target/mets-r.jar")
    parser.add_argument("--java", default="java")
    parser.add_argument("--minutes", type=int, default=120)
    parser.add_argument("--strict", action="store_true",
                        help="Also fail on row order or file layout changes")
    args = parser.parse_args()
    if args.minutes < 1:
        parser.error("--minutes must be positive")
    (ROOT / "build").mkdir(exist_ok=True)
    study = Path(tempfile.mkdtemp(dir=ROOT / "build", prefix="nyc-output-"))
    print(study, flush=True)
    properties = scenario(args.minutes)
    results = {label: run(args.java, jar, study / label, properties)
               for label, jar in [("baseline", args.baseline), ("candidate", args.candidate)]}
    compare_runs(study, results, args.strict)


if __name__ == "__main__":
    main()
