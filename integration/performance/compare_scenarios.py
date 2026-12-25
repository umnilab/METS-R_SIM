"""Run two METS-R distributions over short NYC scenarios and require identical records.

The scenarios cover each driving model, private trips, taxis, buses and charging, including
stations that lack one charger type. Use them to check a change that should not affect results.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import random
import re
import subprocess
import tempfile
import time

from compare_nyc import ROOT, fingerprint, scenario
from trajectory_compare import compare

NYC = ROOT / "METS_R/data/NYC/facility"
# minutes, private trips, departure window in minutes and number of Manhattan zones
DENSE = {"minutes": 6, "trips": 900, "window": 3, "zones": 8}
# Small batteries, early thresholds and fast chargers let charging sessions finish.
CHARGING = {
    "minutes": 40, "trips": 400, "window": 20, "zones": 60,
    "RH_DEMAND_FACTOR": 1.0, "PROACTIVE_CHARGING": "true",
    "TAXI_RECHARGE_LEVEL_LOW": 0.6, "TAXI_BATTERY": 6,
    "BUS_RECHARGE_LEVEL_LOW": 0.95, "BUS_RECHARGE_LEVEL_HIGH": 0.5, "BUS_BATTERY": 60,
    "CHARGING_SPEED_L2": 80.0, "CHARGING_SPEED_DCFC": 200.0, "CHARGING_SPEED_BUS": 200.0,
}
SCENARIOS = {
    "herman_ahmed": DENSE,
    "krauss_lc2013": {**DENSE, "CAR_FOLLOWING_MODEL": "KRAUSS", "LANE_CHANGING_MODEL": "LC2013"},
    "idm_ahmed": {**DENSE, "CAR_FOLLOWING_MODEL": "IDM"},
    "wiedemann74_lc2013": {**DENSE, "CAR_FOLLOWING_MODEL": "WIEDEMANN74", "LANE_CHANGING_MODEL": "LC2013"},
    "wiedemann99_ahmed": {**DENSE, "CAR_FOLLOWING_MODEL": "WIEDEMANN99"},
    "charging": CHARGING,
    "charging_without_dc": {**CHARGING, "minutes": 24, "without": "num_DC"},
    "charging_without_l2": {**CHARGING, "minutes": 24, "without": "num_L2"},
    "charging_without_bus": {**CHARGING, "minutes": 24, "without": "num_Bus"},
    # Builds without mets_r.behavior crash in the first of these and take hours in the second.
    # The optimistic range estimate lets EVs depart that cannot arrive without charging.
    "queued_ev_trips": {**CHARGING, "minutes": 24, "queued": True, "EV_METERS_PER_KWH": 9000},
    "k_shortest_paths": {**DENSE, "K_SHORTEST_PATH": "true"},
}


def private_inputs(folder, trips, window, zone_count, queued):
    """Write repeatable private EV and gasoline trips between Manhattan zones.

    A third of the EV trips use EVs with little charge. They make one trip each and charge
    first or, with queued set, make two and often run short with the second trip waiting.
    """
    rng = random.Random(7)
    names = (NYC / "zone/zone_centroid.csv").read_text(encoding="utf-8").splitlines()[1:]
    zones = [i for i, row in enumerate(names) if row.startswith("Manhattan")][:zone_count]
    low = trips // 3
    level, thresholds = ((5, 25), "5,80") if queued else ((0.5, 2.2), "0.3,0.8")  # percent of capacity
    ev = [(rng.randrange(window), v % (low // 2 if queued else low) if v < low else low + rng.randrange(trips // 2))
          for v in range(trips)]
    gv = [(rng.randrange(window), 100000 + rng.randrange(trips * 2 // 3)) for _ in range(trips)]
    for name, rows in (("ev.csv", ev), ("gv.csv", gv)):
        (folder / name).write_text("vid,time_ind,origin,destination\n" + "".join(
            f"{v},{t},{rng.choice(zones)},{rng.choice(zones)}\n" for t, v in sorted(rows)), encoding="utf-8")
    (folder / "preference.csv").write_text("vehID,BatteryCapacity,BatteryLevel,LowerThres,UpperThres\n" + "".join(
        f"{v},8,{round(rng.uniform(*level), 3)},{thresholds}\n" if v < low else f"{v},60,55,0.1,0.8\n"
        for v in range(trips * 2)), encoding="utf-8")


def stations_without(folder, column):
    head, *rows = (NYC / "charging_station/Real.csv").read_text(encoding="utf-8").splitlines()
    drop = head.split(",").index(column)
    rows = [",".join("0" if i == drop else x for i, x in enumerate(row.split(","))) for row in rows]
    (folder / "chargers.csv").write_text("\n".join([head, *rows]) + "\n", encoding="utf-8")


def prepare(folder, name):
    (folder / "data").mkdir(parents=True)
    settings = dict(SCENARIOS[name])
    text = scenario(settings.pop("minutes"))
    private_inputs(folder, settings.pop("trips"), settings.pop("window"), settings.pop("zones"),
                   settings.pop("queued", False))
    settings = {"RH_DEMAND_FACTOR": 1.5, "EV_DEMAND_FILE": (folder / "ev.csv").as_posix(),
                "GV_DEMAND_FILE": (folder / "gv.csv").as_posix(),
                "EV_CHARGING_PREFERENCE": (folder / "preference.csv").as_posix(), **settings}
    if "without" in settings:
        stations_without(folder, settings.pop("without"))
        settings["CHARGER_CSV"] = (folder / "chargers.csv").as_posix()
    for key, value in settings.items():
        text, count = re.subn(rf"(?m)^{key}\s*=.*$", lambda _: f"{key} = {value}", text)
        if count != 1:
            raise ValueError(f"Expected one setting for {key}")
    (folder / "data/Data.properties").write_text(text, encoding="utf-8")


def run(java, jar, folder, name):
    prepare(folder, name)
    start = time.perf_counter()
    with (folder / "console.log").open("wb") as log:
        subprocess.run([java, "-Xms1g", "-Xmx4g", "-jar", str(jar.resolve())],
                       cwd=folder, stdout=log, stderr=subprocess.STDOUT, check=True)
    print(f"{folder.parent.name}/{name} finished in {time.perf_counter() - start:.0f}s", flush=True)
    logs = list((folder / "agg_output").rglob("*.csv"))
    if len(logs) != 8:
        raise RuntimeError(f"Expected eight aggregate reports in {folder}")
    trajectory, = (folder / "trajectory_output").glob("*/manifest.json")
    return {p.name.split("-")[0]: fingerprint(p, order_bus_rows=True) for p in logs}, trajectory.parent


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("baseline", type=Path, help="Prior mets-r.jar with its sibling lib directory")
    parser.add_argument("--candidate", type=Path, default=ROOT / "METS_R/target/mets-r.jar")
    parser.add_argument("--java", default="java")
    parser.add_argument("--only", help="Comma-separated scenario names")
    parser.add_argument("--jobs", type=int, default=2, help="Simulations to run at once, each using up to 4 GB")
    args = parser.parse_args()
    names = args.only.split(",") if args.only else list(SCENARIOS)
    if unknown := set(names) - SCENARIOS.keys():
        parser.error(f"unknown scenarios {sorted(unknown)}, choose from {list(SCENARIOS)}")
    (ROOT / "build").mkdir(exist_ok=True)
    study = Path(tempfile.mkdtemp(dir=ROOT / "build", prefix="scenarios-"))
    print(study, flush=True)
    report = {}
    with ThreadPoolExecutor(args.jobs) as pool:
        runs = {name: [pool.submit(run, args.java, jar, study / label / name, name)
                       for label, jar in (("baseline", args.baseline), ("candidate", args.candidate))]
                for name in names}
        for name, pair in runs.items():
            (before, left), (after, right) = (r.result() for r in pair)
            trajectory = compare(left, right)
            changed = sorted(k for k in before.keys() | after.keys() if before.get(k) != after.get(k))
            report[name] = {"changed_csv_values": changed, "trajectory": trajectory}
            print(f"{name}: {trajectory['different_frames']} of {trajectory['frames']} trajectory frames differ, "
                  f"changed reports: {', '.join(changed) or 'none'}", flush=True)
    (study / "results.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    if any(r["changed_csv_values"] or not r["trajectory"]["matches"] for r in report.values()):
        raise SystemExit(f"Outputs differ. See {study / 'results.json'}")
    print(f"All records match in {len(names)} scenarios.")


if __name__ == "__main__":
    main()
