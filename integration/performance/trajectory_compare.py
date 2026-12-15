"""Compare completed METS-R schema 9 trajectories without a floating-point tolerance."""
from collections import Counter
from io import BytesIO
from itertools import zip_longest
import json
import math
from pathlib import Path
import struct


CHUNK_HEADER = struct.Struct(">4siiddii")
INT = struct.Struct(">i")
FLOAT = struct.Struct(">f")


def _manifest(folder):
    manifest = json.loads((folder / "manifest.json").read_text(encoding="utf-8"))
    if manifest["version"] != 9 or manifest["byteOrder"] != "bigEndian":
        raise ValueError(f"Expected big-endian schema 9 in {folder}")
    if (manifest["activeChunk"] or not manifest["chunks"]
            or not all(c["closed"] for c in manifest["chunks"])):
        raise ValueError(f"Incomplete trajectory in {folder}")
    return manifest


def _columns(manifest):
    schemas = manifest["schemas"]
    columns = {"frameHeader": schemas["frameHeader"]}
    for name in manifest["frameGroups"]:
        if name in manifest["sparseFrameGroups"]:
            columns[name] = columns[name + "Updates"] = schemas[name + "Record"]
            columns[name + "Removed"] = ["id:int32"]
        else:
            columns[name] = schemas.get(name, schemas["ev_taxi"])
    return columns


def _count(stream):
    count, = INT.unpack(stream.read(4))
    if count < 0:
        raise ValueError(f"Negative record count at byte {stream.tell() - 4}")
    return count


def _rows(stream, count, size):
    block = stream.read(count * size)
    if len(block) != count * size:
        raise ValueError("Truncated trajectory record")
    return [block[i:i + size] for i in range(0, len(block), size)]


def _bus(stream, fields):
    # The bus schema ends with stopZoneCount and a variable-length stop array.
    fixed = stream.read(4 * (len(fields) - 2))
    count = _count(stream)
    stops = stream.read(4 * count)
    if len(stops) != 4 * count:
        raise ValueError("Truncated bus stop array")
    return fixed + INT.pack(count) + stops


def _frames(folder, manifest, columns):
    expected = (b"MRTB", 9, manifest["coordScale"], manifest["initialX"], manifest["initialY"],
                manifest["tickInterval"], manifest["linkSnapshotInterval"])
    for chunk in manifest["chunks"]:
        path = folder / chunk["file"]
        stream = BytesIO(path.read_bytes())
        if CHUNK_HEADER.unpack(stream.read(CHUNK_HEADER.size)) != expected:
            raise ValueError(f"Chunk header disagrees with manifest in {path}")
        # The first frame of each chunk contains the complete facility state.
        state = {name: {} for name in manifest["sparseFrameGroups"]}
        for i in range(chunk["tickCount"]):
            frame = {"frameHeader": _rows(stream, 1, 4 * len(columns["frameHeader"]))}
            tick, = INT.unpack_from(frame["frameHeader"][0])
            if tick != chunk["firstTick"] + i * manifest["tickInterval"]:
                raise ValueError(f"Unexpected tick {tick} in {path}")
            for name in manifest["frameGroups"]:
                count = _count(stream)
                size = 4 * len(columns[name])
                if name == "bus":
                    frame[name] = [_bus(stream, columns[name]) for _ in range(count)]
                elif name in state:
                    updates = _rows(stream, count, size)
                    removed = _rows(stream, _count(stream), 4)
                    state[name].update((row[:4], row) for row in updates)
                    for key in removed:
                        del state[name][key]
                    frame[name + "Updates"] = updates
                    frame[name + "Removed"] = removed
                    # Record order belongs to the raw updates, not held state.
                    frame[name] = sorted(state[name].values())
                else:
                    frame[name] = _rows(stream, count, size)
            yield frame
        if stream.read(1):
            raise ValueError(f"Unparsed bytes in {path}")


def frames(folder: Path):
    """Yield each tick number and its decoded record groups, including held facility state."""
    manifest = _manifest(folder)
    for frame in _frames(folder, manifest, _columns(manifest)):
        yield INT.unpack_from(frame["frameHeader"][0])[0], frame


def _stats():
    return {
        "before_records": 0, "after_records": 0, "different_frames": 0,
        "order_only_frames": 0, "changed_records": 0, "missing_records": 0,
        "added_records": 0, "field_changes": {}, "max_abs_error": {},
    }


def _fields(stats, columns, before, after):
    # Fixed-width fields precede any bus stop IDs. The length field catches
    # different array sizes, and each overlapping stop is compared in order.
    for offset in range(0, min(len(before), len(after)), 4):
        if before[offset:offset + 4] == after[offset:offset + 4]:
            continue
        field, kind = columns[min(offset // 4, len(columns) - 1)].split(":")
        changes = stats["field_changes"]
        changes[field] = changes.get(field, 0) + 1
        decode = FLOAT if kind == "float32" else INT
        error = abs(decode.unpack_from(before, offset)[0] - decode.unpack_from(after, offset)[0])
        maxima = stats["max_abs_error"]
        previous = maxima.get(field, 0)
        maxima[field] = max(previous, error) if previous is not None and math.isfinite(error) else None


def _compare_rows(stats, columns, before, after):
    stats["before_records"] += len(before)
    stats["after_records"] += len(after)
    if before == after:
        return "same"
    if Counter(before) == Counter(after):
        stats["order_only_frames"] += 1
        return "order"
    stats["different_frames"] += 1
    # The first word is the ID (road index for links, tick for the summary).
    left = {r[:4]: r for r in before}
    right = {r[:4]: r for r in after}
    if len(left) != len(before) or len(right) != len(after):
        # Connectors without dictionary entries share road index -1.
        # Exact missing and additional rows are known, but an ID cannot
        # pair these rows unambiguously for field-by-field error estimates.
        stats["missing_records"] += sum((Counter(before) - Counter(after)).values())
        stats["added_records"] += sum((Counter(after) - Counter(before)).values())
        return "different"
    stats["missing_records"] += len(left.keys() - right.keys())
    stats["added_records"] += len(right.keys() - left.keys())
    for key in left.keys() & right.keys():
        if left[key] != right[key]:
            stats["changed_records"] += 1
            _fields(stats, columns, left[key], right[key])
    return "different"


def compare(before_dir: Path, after_dir: Path) -> dict:
    """Compare frames in sequence, ignoring only record order within a group.

    Zone and chargingStation counts describe reconstructed state at each frame.
    Their Updates and Removed groups compare the actual sparse records as well.
    Field errors are maxima over changed records with matching IDs. Equality
    uses encoded bytes, including for floats. No error threshold is applied.
    """
    before, after = _manifest(before_dir), _manifest(after_dir)
    columns = _columns(before)
    if columns != _columns(after):
        raise ValueError("Incompatible trajectory columns")
    # Chunk paths and record counts are storage details. Compare dictionaries
    # and units because they determine how frame identifiers and values decode.
    metadata = sorted(k for k in before.keys() | after.keys()
                      if k not in ("chunks", "chunkTickLimit") and before.get(k) != after.get(k))
    groups = {name: _stats() for name in columns}
    frames = different = reordered = 0
    for left, right in zip_longest(_frames(before_dir, before, columns),
                                   _frames(after_dir, after, columns), fillvalue={}):
        frames += 1
        kinds = {_compare_rows(groups[k], columns[k], left.get(k, []), right.get(k, []))
                 for k in columns}
        if "different" in kinds:
            different += 1
        elif "order" in kinds:
            reordered += 1
    return {
        "matches": frames > 0 and not different and not metadata,
        "frames": frames, "different_frames": different, "order_only_frames": reordered,
        "metadata_differences": metadata, "groups": groups,
    }
