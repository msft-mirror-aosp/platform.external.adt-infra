#!/usr/bin/env python3
"""Packages prebuilts/ and golden/ into angle_traces.zip for the @angle_traces GCS archive."""

import argparse
from datetime import date
import hashlib
import json
import os
from pathlib import Path
import struct
import sys
import zipfile

SCRIPT_DIR = Path(__file__).resolve().parent
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
GCS_BUCKET_PREFIX = "gs://emu-next-bazel/angle_traces"
REQUIRED_APK_ABIS = ("x86_64", "arm64-v8a")


def find_repo_root() -> Path | None:
    for parent in [SCRIPT_DIR, *SCRIPT_DIR.parents]:
        if (parent / ".repo").is_dir():
            return parent
    for parent in [SCRIPT_DIR, *SCRIPT_DIR.parents]:
        if (parent / ".git").exists():
            return parent
    return None


def ensure_outside_repo(path_str: str, label: str) -> None:
    repo_root = find_repo_root()
    if repo_root is None:
        return
    resolved = Path(path_str).resolve()
    if resolved == repo_root or repo_root in resolved.parents:
        raise RuntimeError(
            f"Refusing to write {label} ({resolved}) inside the repository "
            f"({repo_root}). Run from a scratch directory outside the repo or "
            "pass --work-dir / --output outside the repo."
        )


def read_png_size(path: str) -> tuple[int, int]:
    with open(path, "rb") as f:
        header = f.read(24)
    if len(header) < 24 or header[:8] != PNG_SIGNATURE or header[12:16] != b"IHDR":
        raise ValueError(f"{path} is not a valid PNG file")
    return struct.unpack(">II", header[16:24])


def validate_apk_abis(
    apk_path: str, required_abis: tuple[str, ...] = REQUIRED_APK_ABIS
) -> None:
    with zipfile.ZipFile(apk_path, "r") as zf:
        names = set(zf.namelist())
    missing_abis = [
        abi
        for abi in required_abis
        if f"lib/{abi}/libangle_trace_tests__library.so" not in names
    ]
    if missing_abis:
        raise ValueError(
            f"{apk_path} is missing native libraries for ABI(s): "
            f"{', '.join(missing_abis)}. Run prepare.py with both x64 and arm64."
        )


def sha256_of_file(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def collect_archive_entries(
    prebuilts_dir: str, golden_dir: str
) -> tuple[list[str], list[tuple[str, str]]]:
    trace_list_path = os.path.join(prebuilts_dir, "trace_list.json")
    if not os.path.isfile(trace_list_path):
        raise FileNotFoundError(
            f"Missing {trace_list_path}. Run prepare.py to populate prebuilts/ first."
        )

    with open(trace_list_path, "r", encoding="utf-8") as f:
        traces = json.load(f)
    if not isinstance(traces, list) or not traces:
        raise ValueError(f"{trace_list_path} must contain a non-empty list of traces.")

    apk_path = os.path.join(prebuilts_dir, "angle_trace_tests-debug.apk")
    entries: list[tuple[str, str]] = [
        (
            apk_path,
            "prebuilts/angle_trace_tests-debug.apk",
        ),
        (
            os.path.join(prebuilts_dir, "angle_trace_tests_expectations.txt"),
            "prebuilts/angle_trace_tests_expectations.txt",
        ),
        (trace_list_path, "prebuilts/trace_list.json"),
    ]

    for trace in traces:
        trace_dir = os.path.join(prebuilts_dir, "restricted_traces", trace)
        trace_json = os.path.join(trace_dir, f"{trace}.json")
        trace_gz = os.path.join(trace_dir, f"{trace}.angledata.gz")
        golden_png = os.path.join(golden_dir, f"angle_vulkan_{trace}.png")
        entries.extend(
            [
                (trace_json, f"prebuilts/restricted_traces/{trace}/{trace}.json"),
                (trace_gz, f"prebuilts/restricted_traces/{trace}/{trace}.angledata.gz"),
                (golden_png, f"golden/angle_vulkan_{trace}.png"),
            ]
        )

    missing = [src for src, _ in entries if not os.path.isfile(src)]
    if missing:
        raise FileNotFoundError(
            "Missing required prebuilt or golden files (run prepare.py and "
            "AngleTracesTest with screenshot_output_dir first):\n  "
            + "\n  ".join(missing)
        )

    validate_apk_abis(apk_path)

    for trace in traces:
        trace_json = os.path.join(
            prebuilts_dir, "restricted_traces", trace, f"{trace}.json"
        )
        golden_png = os.path.join(golden_dir, f"angle_vulkan_{trace}.png")
        with open(trace_json, "r", encoding="utf-8") as f:
            meta = json.load(f)["TraceMetadata"]
        expected_size = (int(meta["DrawSurfaceWidth"]), int(meta["DrawSurfaceHeight"]))
        actual_size = read_png_size(golden_png)
        if actual_size != expected_size:
            raise ValueError(
                f"Golden image {golden_png} is {actual_size[0]}x{actual_size[1]}, "
                f"expected {expected_size[0]}x{expected_size[1]} from {trace_json}."
            )

    entries.sort(key=lambda item: item[1])
    return traces, entries


def build_zip(entries: list[tuple[str, str]], output_zip: str) -> None:
    os.makedirs(os.path.dirname(output_zip), exist_ok=True)
    tmp_zip = f"{output_zip}.tmp"
    if os.path.exists(tmp_zip):
        os.remove(tmp_zip)

    with zipfile.ZipFile(
        tmp_zip, mode="w", compression=zipfile.ZIP_DEFLATED, compresslevel=6
    ) as zf:
        for src, arcname in entries:
            # .angledata.gz and .png are already compressed; store them directly for speed.
            compress_type = (
                zipfile.ZIP_STORED
                if arcname.endswith((".gz", ".png"))
                else zipfile.ZIP_DEFLATED
            )
            info = zipfile.ZipInfo(arcname, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = compress_type
            info.external_attr = 0o644 << 16
            with open(src, "rb") as src_f, zf.open(info, "w") as dst_f:
                while chunk := src_f.read(1 << 20):
                    dst_f.write(chunk)

    os.replace(tmp_zip, output_zip)


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Validate prebuilts/ and golden/ and package angle_traces.zip "
        "for the @angle_traces GCS archive."
    )
    parser.add_argument(
        "--work-dir",
        default=os.environ.get("ANGLE_TRACES_WORK_DIR", os.getcwd()),
        help="Base working directory containing prebuilts/ and golden/ "
        "(default: $ANGLE_TRACES_WORK_DIR or current directory).",
    )
    parser.add_argument(
        "--prebuilts-dir",
        help="Path to prebuilts directory (default: <work-dir>/prebuilts).",
    )
    parser.add_argument(
        "--golden-dir",
        help="Path to golden screenshots directory (default: <work-dir>/golden).",
    )
    parser.add_argument(
        "-o",
        "--output",
        help="Output zip path (default: <work-dir>/angle_traces.zip).",
    )
    args = parser.parse_args()

    work_dir = os.path.abspath(os.path.expanduser(args.work_dir))
    prebuilts_dir = os.path.abspath(
        os.path.expanduser(args.prebuilts_dir or os.path.join(work_dir, "prebuilts"))
    )
    golden_dir = os.path.abspath(
        os.path.expanduser(args.golden_dir or os.path.join(work_dir, "golden"))
    )
    output_zip = os.path.abspath(
        os.path.expanduser(args.output or os.path.join(work_dir, "angle_traces.zip"))
    )

    try:
        ensure_outside_repo(output_zip, "output zip")
        traces, entries = collect_archive_entries(prebuilts_dir, golden_dir)
        print(
            f"[package] Packaging {len(traces)} traces ({len(entries)} files) -> {output_zip}...",
            flush=True,
        )
        build_zip(entries, output_zip)
    except Exception as exc:
        print(f"[package] Error: {exc}", file=sys.stderr)
        return 1

    sha256 = sha256_of_file(output_zip)
    size_mib = os.path.getsize(output_zip) / (1024 * 1024)
    today = date.today().isoformat()
    gcs_url = f"{GCS_BUCKET_PREFIX}/{today}/angle_traces.zip"

    print(f"[package] Created {output_zip} ({size_mib:.1f} MiB)", flush=True)
    print(f"[package] sha256: {sha256}", flush=True)
    print("\nTo upload and update @angle_traces in qemu-next:", flush=True)
    print(f"  gcloud storage cp {output_zip} {gcs_url}", flush=True)
    print(
        "\nUpdate build/bazel/registry/modules/goldfish_test/<version>/MODULE.bazel:\n"
        "  gcs_archive(\n"
        '      name = "angle_traces",\n'
        "      build_file_content = _generic_build,\n"
        f'      sha256 = "{sha256}",\n'
        f'      url = "{gcs_url}",\n'
        "  )",
        flush=True,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
