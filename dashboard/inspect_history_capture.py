#!/usr/bin/env python3
"""
Read-only inspector for WHOOP 4.0 historical packets captured in
captures/whoop_history_test_20261231T050711Z.jsonl.
Writes a concise Markdown report to docs/history_packet_analysis.md.
"""

from __future__ import annotations

import json
import struct
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parent.parent
CAPTURE_PATH = ROOT / "captures" / "whoop_history_test_20261231T050711Z.jsonl"
REPORT_PATH = ROOT / "docs" / "history_packet_analysis.md"

TARGET_TS_MIN = int(datetime(2026, 12, 30, 0, 0, tzinfo=timezone.utc).timestamp())
TARGET_TS_MAX = int(datetime(2027, 1, 1, 0, 0, tzinfo=timezone.utc).timestamp())


def find_candidate_timestamps(raw: bytes) -> list[dict[str, Any]]:
    hits: list[dict[str, Any]] = []
    # Scan payload bytes (skip 4-byte header, stop before 4-byte CRC32 trailer)
    end = max(4, len(raw) - 4)
    for offset in range(4, end - 3):
        val = struct.unpack_from("<I", raw, offset)[0]
        if TARGET_TS_MIN <= val <= TARGET_TS_MAX:
            dt = datetime.fromtimestamp(val, tz=timezone.utc).isoformat().replace("+00:00", "Z")
            hits.append({"offset": offset, "value": val, "iso_utc": dt})
    return hits


def format_hex_dump(raw: bytes) -> str:
    lines = []
    for i in range(0, len(raw), 16):
        chunk = raw[i : i + 16]
        hex_part = " ".join(f"{b:02X}" for b in chunk)
        ascii_part = "".join(chr(b) if 32 <= b <= 126 else "." for b in chunk)
        lines.append(f"  {i:02d} (0x{i:02X}): {hex_part:<47}  {ascii_part}")
    return "\n".join(lines)


def inspect_capture() -> dict[str, Any]:
    if not CAPTURE_PATH.exists():
        raise FileNotFoundError(f"Capture file not found: {CAPTURE_PATH}")

    type_counts: Counter[str] = Counter()
    crc_valid_count = 0
    total_count = 0
    packets_2f: list[dict[str, Any]] = []
    packets_31: list[dict[str, Any]] = []

    with CAPTURE_PATH.open("r", encoding="utf-8") as f:
        for idx, line in enumerate(f, start=1):
            line = line.strip()
            if not line:
                continue
            rec = json.loads(line)
            total_count += 1
            ptype = rec.get("packetType") or "none"
            type_counts[ptype] += 1
            if rec.get("crcValid"):
                crc_valid_count += 1

            raw = bytes.fromhex(rec["hex"].replace(" ", ""))
            if ptype == "0x2F":
                packets_2f.append(
                    {
                        "line": idx,
                        "timestamp": rec["timestamp"],
                        "uuid": rec["uuid"],
                        "length": rec["length"],
                        "crcValid": rec["crcValid"],
                        "hex": rec["hex"],
                        "raw": raw,
                        "timestamps": find_candidate_timestamps(raw),
                        "byte5_subtype": f"0x{raw[5]:02X}" if len(raw) > 5 else None,
                    }
                )
            elif ptype == "0x31":
                packets_31.append(
                    {
                        "line": idx,
                        "timestamp": rec["timestamp"],
                        "uuid": rec["uuid"],
                        "length": rec["length"],
                        "crcValid": rec["crcValid"],
                        "hex": rec["hex"],
                        "raw": raw,
                        "timestamps": find_candidate_timestamps(raw),
                        "byte5_subtype": f"0x{raw[5]:02X}" if len(raw) > 5 else None,
                    }
                )

    return {
        "capture_file": str(CAPTURE_PATH.relative_to(ROOT)),
        "total_packets": total_count,
        "crc_valid_packets": crc_valid_count,
        "type_counts": dict(sorted(type_counts.items())),
        "packets_2f": packets_2f,
        "packets_31": packets_31,
    }


def write_report(info: dict[str, Any]) -> None:
    REPORT_PATH.parent.mkdir(parents=True, exist_ok=True)
    lines: list[str] = [
        "# WHOOP 4.0 Historical Packet Analysis (`0x2F` & `0x31`)",
        "",
        f"- **Source capture:** `{info['capture_file']}`",
        f"- **Total packets:** `{info['total_packets']}` (`{info['crc_valid_packets']}/{info['total_packets']}` CRC-valid)",
        "- **Safety status:** Read-only offline analysis (zero `0x17` trim commands sent)",
        "",
        "## Packet Type Counts",
        "",
        "| Packet Type | Count | Notes |",
        "| --- | ---: | --- |",
    ]
    notes = {
        "0x24": "Command response / ACK",
        "0x2F": "Historical record frame",
        "0x30": "Event frame",
        "0x31": "Metadata / trim / stats frame",
        "0x32": "Buffered console / debug log",
    }
    for ptype, count in info["type_counts"].items():
        lines.append(f"| `{ptype}` | `{count}` | {notes.get(ptype, 'Observed')} |")

    lines.extend(["", f"## `0x2F` Historical Frames ({len(info['packets_2f'])})", ""])
    for i, pkt in enumerate(info["packets_2f"], start=1):
        lines.append(
            f"### `0x2F` #{i} (line {pkt['line']}, len={pkt['length']}, subtype={pkt['byte5_subtype']}, crcValid={pkt['crcValid']})"
        )
        lines.append(f"- Received: `{pkt['timestamp']}` on `{pkt['uuid']}`")
        if pkt["timestamps"]:
            ts_str = ", ".join(
                f"offset `{h['offset']}` → `{h['value']}` (`{h['iso_utc']}`)" for h in pkt["timestamps"]
            )
            lines.append(f"- Candidate Unix UTC timestamps: {ts_str}")
        else:
            lines.append("- Candidate Unix UTC timestamps (2026-12-30..2027-01-01): none")
        raw = pkt["raw"]
        if len(raw) >= 24:
            cand_hr_12 = raw[12] if 12 < len(raw) else None
            cand_hr_14 = raw[14] if 14 < len(raw) else None
            cand_u16_12 = struct.unpack_from("<H", raw, 12)[0]
            lines.append(
                f"- Sample candidate fields: byte[12]=`{cand_hr_12}` (`0x{cand_hr_12:02X}`), "
                f"byte[14]=`{cand_hr_14}` (`0x{cand_hr_14:02X}`), u16_le[12..13]=`{cand_u16_12}`"
            )
        lines.append("")
        lines.append("```text")
        lines.append(format_hex_dump(raw))
        lines.append("```")
        lines.append("")

    lines.extend([f"## `0x31` Metadata Frames ({len(info['packets_31'])})", ""])
    for i, pkt in enumerate(info["packets_31"], start=1):
        lines.append(
            f"### `0x31` #{i} (line {pkt['line']}, len={pkt['length']}, subtype={pkt['byte5_subtype']}, crcValid={pkt['crcValid']})"
        )
        lines.append(f"- Received: `{pkt['timestamp']}` on `{pkt['uuid']}`")
        if pkt["timestamps"]:
            ts_str = ", ".join(
                f"offset `{h['offset']}` → `{h['value']}` (`{h['iso_utc']}`)" for h in pkt["timestamps"]
            )
            lines.append(f"- Candidate Unix UTC timestamps: {ts_str}")
        else:
            lines.append("- Candidate Unix UTC timestamps (2026-12-30..2027-01-01): none")
        lines.append("")
        lines.append("```text")
        lines.append(format_hex_dump(pkt["raw"]))
        lines.append("```")
        lines.append("")

    lines.extend(
        [
            "## Next Steps Before Wiring Live History Sync",
            "",
            "- Cross-check `0x2F` payload offsets against a fresh capture containing known on-wrist activity/sleep intervals.",
            "- Confirm whether `0x2F` carries compressed/sub-second sensor records or summary records on this firmware version.",
            "- Keep `0x17` (`HISTORICAL_DATA_RESULT` ACK/trim) disabled until decoded records are verified 100%.",
            "",
        ]
    )

    REPORT_PATH.write_text("\n".join(lines), encoding="utf-8")


def main() -> None:
    info = inspect_capture()
    write_report(info)
    print(f"Analyzed {info['total_packets']} packets ({info['crc_valid_packets']} CRC-valid)")
    print("Type counts:", info["type_counts"])
    print(f"0x2F frames: {len(info['packets_2f'])}")
    for i, pkt in enumerate(info["packets_2f"], start=1):
        print(f"  0x2F #{i}: len={pkt['length']} subtype={pkt['byte5_subtype']} ts_hits={pkt['timestamps']}")
    print(f"0x31 frames: {len(info['packets_31'])}")
    for i, pkt in enumerate(info["packets_31"], start=1):
        print(f"  0x31 #{i}: len={pkt['length']} subtype={pkt['byte5_subtype']} ts_hits={pkt['timestamps']}")
    print(f"Saved report to {REPORT_PATH}")


if __name__ == "__main__":
    main()
