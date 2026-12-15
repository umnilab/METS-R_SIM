"""Check the Maven distribution and, optionally, the matching Linux image."""
import argparse
from hashlib import sha256
from pathlib import Path
import subprocess
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
TARGET = ROOT / "METS_R/target"
LEGAL = TARGET / "legal"


def check_distribution():
    report = (LEGAL / "dependencies.txt").read_text(encoding="utf-8").splitlines()
    reported = set()
    for row in report[2:]:
        coordinates, license_names = row.split(" | ", 1)
        _, artifact, version = coordinates.split(":")
        if not license_names.strip() or "unknown license" in license_names.lower():
            raise ValueError(f"Missing license for {coordinates}")
        reported.add(f"{artifact}-{version}.jar")
    shipped = {path.name for path in (TARGET / "lib").glob("*.jar")}
    if not shipped or shipped != reported or len(reported) != len(report) - 2:
        raise ValueError(f"License inventory differs from runtime JARs: {sorted(shipped ^ reported)}")

    with ZipFile(TARGET / "mets-r.jar") as jar:
        files = [ROOT / "LICENSE", ROOT / "THIRD-PARTY-NOTICES.txt"]
        files.extend(path for path in (ROOT / "licenses").rglob("*") if path.is_file())
        for source in files:
            name = source.relative_to(ROOT).as_posix()
            if (LEGAL / name).read_bytes() != source.read_bytes():
                raise ValueError(f"Changed notice in distribution: {name}")
            if jar.read(f"META-INF/{name}") != source.read_bytes():
                raise ValueError(f"Changed notice in application JAR: {name}")
        if jar.read("META-INF/dependencies.txt") != (LEGAL / "dependencies.txt").read_bytes():
            raise ValueError("Stale dependency inventory in application JAR")

    for directory in ("sources", "embedded"):
        if not any(p.is_file() for p in (LEGAL / directory).rglob("*")):
            raise ValueError(f"Missing legal/{directory} contents")
    for source in (LEGAL / "sources").iterdir():
        binary = source.stem.removesuffix("-sources") + ".jar"
        if binary not in shipped:
            raise ValueError(f"Source archive has no corresponding library: {source.name}")
    print(f"Verified notices and license inventory for {len(shipped)} runtime JARs.")


def check_image(image):
    # Compare bytes inside the image without mounting the host build into it.
    files = [TARGET / "mets-r.jar", *(TARGET / "lib").glob("*.jar")]
    files.extend(path for path in LEGAL.rglob("*") if path.is_file())
    checksums = "".join(
        f"{sha256(path.read_bytes()).hexdigest()}  {path.relative_to(TARGET).as_posix()}\n"
        for path in files
    )
    subprocess.run(["docker", "run", "--rm", "--network", "none", "--pull=never",
                    "-i", "-w", "/opt/metsr", image, "sha256sum", "--quiet", "--check", "-"],
                   input=checksums.encode(), check=True)
    print(f"Verified {len(files)} distribution files in {image}.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", help="Also verify this locally built Docker image")
    args = parser.parse_args()
    check_distribution()
    if args.image:
        check_image(args.image)
