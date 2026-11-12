#!/usr/bin/env python3
"""Checks out ANGLE, builds Android trace test targets, and populates prebuilts/."""

import argparse
import json
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import sys

SCRIPT_DIR = Path(__file__).resolve().parent
OUT_REL_DIR = os.path.join("out", "Android")
ANGLE_REPO_URL = "https://chromium.googlesource.com/angle/angle.git"
DEFAULT_ANGLE_REVISION = "3a15fab06cff664a04188959f35fff33a37c5edb"
DEFAULT_TARGET_CPUS = ["x64", "arm64"]
CPU_TO_ANDROID_ABI = {
    "x64": "x86_64",
    "arm64": "arm64-v8a",
    "x86": "x86",
    "arm": "armeabi-v7a",
}

SELECTED_TRACES = [
    "among_us",  # 2D, Unity
    "bricks_breaker_quest",  # 2D, neon glow
    "words_with_friends_2",  # 2D game UI
    "messenger_lite",  # app UI
    "block_blast",  # 2D puzzle, GLES 3.0 context
    "worms_zone_io",  # 2D sprites and text
    "badland",  # 2D layered parallax and lighting
    "disney_tsum_tsum",  # 2D sprites with blending
    "subway_surfers",  # 3D, Unity
    "klondike_adventures",  # 2.5D isometric
]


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
            f"Refusing to place {label} ({resolved}) inside the repository "
            f"({repo_root}). Run from a scratch directory outside the repo or "
            "pass --work-dir <dir> (or set $ANGLE_TRACES_WORK_DIR)."
        )


def build_env(depot_tools: str | None, require_build_tools: bool) -> dict[str, str]:
    env = os.environ.copy()
    if depot_tools:
        dt_path = os.path.abspath(os.path.expanduser(depot_tools))
        if not os.path.isdir(dt_path):
            raise FileNotFoundError(f"depot_tools directory not found: {dt_path}")
        path_parts = env.get("PATH", "").split(os.pathsep)
        if dt_path not in path_parts:
            env["PATH"] = dt_path + os.pathsep + env.get("PATH", "")

    required = ["git", "gclient"]
    if require_build_tools:
        required.extend(["gn", "autoninja"])
    missing = [
        tool for tool in required if shutil.which(tool, path=env.get("PATH")) is None
    ]
    if missing:
        raise RuntimeError(
            f"Required tool(s) not found on PATH: {', '.join(missing)}. "
            "Install Chromium depot_tools and add it to PATH, or pass "
            "--depot-tools <dir> (or set $DEPOT_TOOLS)."
        )
    return env


def run_cmd(cmd: list[str], cwd: str, env: dict[str, str]) -> None:
    print(f"[prepare] Running in {cwd}: {' '.join(cmd)}", flush=True)
    subprocess.run(cmd, cwd=cwd, env=env, check=True)


def write_gclient(angle_dir: str, traces: list[str]) -> None:
    custom_vars_lines = [
        f'      "checkout_angle_restricted_trace_{trace}": True,' for trace in traces
    ]
    custom_vars_block = "\n".join(custom_vars_lines)
    gclient_content = f"""solutions = [
  {{
    "name": ".",
    "url": "{ANGLE_REPO_URL}",
    "deps_file": "DEPS",
    "managed": False,
    "custom_vars": {{
{custom_vars_block}
    }},
  }},
]
target_os = ['android']
"""
    gclient_path = os.path.join(angle_dir, ".gclient")
    with open(gclient_path, "w", encoding="utf-8") as f:
        f.write(gclient_content)
    print(f"[prepare] Wrote {gclient_path}", flush=True)


def checkout_and_sync_angle(
    angle_dir: str,
    angle_revision: str,
    traces: list[str],
    force_sync: bool,
    env: dict[str, str],
) -> None:
    parent_dir = os.path.dirname(angle_dir)
    os.makedirs(parent_dir, exist_ok=True)
    git_dir = os.path.join(angle_dir, ".git")
    if not os.path.isdir(git_dir):
        run_cmd(["git", "clone", ANGLE_REPO_URL, angle_dir], cwd=parent_dir, env=env)

    # ANGLE's src/commit_id.py reads .git/HEAD and .git/packed-refs directly and fails when Git
    # defaults to the reftable backend (.git/HEAD = "ref: refs/heads/.invalid").
    if os.path.isdir(os.path.join(git_dir, "reftable")):
        run_cmd(
            ["git", "refs", "migrate", "--ref-format=files"],
            cwd=angle_dir,
            env=env,
        )

    current_head = subprocess.run(
        ["git", "rev-parse", "HEAD"],
        cwd=angle_dir,
        env=env,
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()
    revision_changed = bool(
        angle_revision
        and current_head != angle_revision
        and not current_head.startswith(angle_revision)
    )
    if revision_changed:
        run_cmd(["git", "fetch", "origin", angle_revision], cwd=angle_dir, env=env)
        run_cmd(["git", "checkout", angle_revision], cwd=angle_dir, env=env)

    write_gclient(angle_dir, traces)

    traces_present = all(
        os.path.isfile(
            os.path.join(
                angle_dir,
                "src",
                "tests",
                "restricted_traces",
                trace,
                f"{trace}.angledata.gz",
            )
        )
        for trace in traces
    )
    third_party_ready = os.path.isdir(
        os.path.join(angle_dir, "third_party", "android_sdk")
    )

    if force_sync or revision_changed or not (traces_present and third_party_ready):
        run_cmd(["gclient", "sync", "-D"], cwd=angle_dir, env=env)
    else:
        print(
            "[prepare] ANGLE dependencies and selected restricted traces are already synced.",
            flush=True,
        )


def resolve_trace_entries(angle_dir: str, traces: list[str]) -> list[str]:
    restricted_json = os.path.join(
        angle_dir, "src", "tests", "restricted_traces", "restricted_traces.json"
    )
    if not os.path.isfile(restricted_json):
        raise FileNotFoundError(f"Missing {restricted_json}")

    with open(restricted_json, "r", encoding="utf-8") as f:
        data = json.load(f)

    version_map = {}
    for entry in data.get("traces", []):
        parts = entry.split()
        if len(parts) >= 2:
            version_map[parts[0]] = f"{parts[0]} {parts[1]}"

    unknown = [trace for trace in traces if trace not in version_map]
    if unknown:
        raise ValueError(
            f"Unknown trace(s) not listed in {restricted_json}: {', '.join(unknown)}"
        )

    return [version_map[trace] for trace in traces]


def out_rel_dir_for_cpu(base_out_rel_dir: str, cpu: str, num_cpus: int) -> str:
    if num_cpus == 1:
        return base_out_rel_dir
    return f"{base_out_rel_dir}_{cpu}"


def build_angle(
    angle_dir: str,
    out_rel_dir: str,
    target_cpu: str,
    traces: list[str],
    env: dict[str, str],
) -> None:
    out_dir = os.path.join(angle_dir, out_rel_dir)
    os.makedirs(out_dir, exist_ok=True)

    trace_entries = resolve_trace_entries(angle_dir, traces)
    traces_gn_list = ", ".join(f'"{entry}"' for entry in trace_entries)

    args_gn_path = os.path.join(out_dir, "args.gn")
    args_gn_content = f"""target_os = "android"
target_cpu = "{target_cpu}"
is_component_build = false
is_debug = false
angle_assert_always_on = true
angle_debug_layers_enabled = false
angle_enable_vulkan = true
angle_enable_vulkan_validation_layers = false
angle_enable_vulkan_api_dump_layer = false
build_angle_trace_perf_tests = true
angle_restricted_traces = [{traces_gn_list}]
"""
    with open(args_gn_path, "w", encoding="utf-8") as f:
        f.write(args_gn_content)
    print(f"[prepare] Wrote {args_gn_path}", flush=True)

    run_cmd(["gn", "gen", out_rel_dir], cwd=angle_dir, env=env)
    run_cmd(
        ["autoninja", "-C", out_rel_dir, "angle_trace_tests"],
        cwd=angle_dir,
        env=env,
    )


def copy_file(src: str, dst: str) -> None:
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    if os.path.exists(dst):
        os.remove(dst)
    shutil.copy2(src, dst)
    print(f"[prepare] Copied {src} -> {dst}", flush=True)


def build_multi_abi_apk(
    angle_dir: str,
    out_rel_dirs: list[str],
    target_cpus: list[str],
    dst_apk: str,
    env: dict[str, str],
) -> None:
    if len(target_cpus) != 2:
        raise ValueError(
            f"Multi-ABI APK packaging supports 1 or 2 target CPUs, got {target_cpus}"
        )
    primary_out_dir = os.path.join(angle_dir, out_rel_dirs[0])
    secondary_out_dir = os.path.join(angle_dir, out_rel_dirs[1])
    primary_abi = CPU_TO_ANDROID_ABI[target_cpus[0]]
    secondary_abi = CPU_TO_ANDROID_ABI[target_cpus[1]]

    secondary_config_path = os.path.join(
        secondary_out_dir,
        "gen",
        "src",
        "tests",
        "angle_trace_tests__apk.build_config.json",
    )
    with open(secondary_config_path, "r", encoding="utf-8") as f:
        secondary_config = json.load(f)
    secondary_libs = secondary_config["native"]["libraries"]
    secondary_libs_rel = [
        os.path.relpath(os.path.join(secondary_out_dir, lib), primary_out_dir)
        for lib in secondary_libs
    ]

    bundled_python = os.path.join(
        angle_dir, "third_party", "cpython3", "host", "bin", "python3"
    )
    python_bin = bundled_python if os.path.isfile(bundled_python) else sys.executable
    bundled_ninja = os.path.join(angle_dir, "third_party", "ninja", "ninja")
    ninja_bin = (
        bundled_ninja
        if os.path.isfile(bundled_ninja)
        else shutil.which("ninja", path=env.get("PATH")) or "ninja"
    )

    ninja_cmd_out = subprocess.run(
        [
            ninja_bin,
            "-t",
            "commands",
            "-s",
            "angle_trace_tests_apk/angle_trace_tests-debug.apk",
        ],
        cwd=primary_out_dir,
        env=env,
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()
    cmd_lines = [line.strip() for line in ninja_cmd_out.splitlines() if line.strip()]
    if not cmd_lines:
        raise RuntimeError(
            "Failed to query apkbuilder.py command from ninja in " f"{primary_out_dir}."
        )
    tokens = shlex.split(cmd_lines[-1])
    apkbuilder_idx = next(
        (i for i, tok in enumerate(tokens) if tok.endswith("apkbuilder.py")),
        None,
    )
    if apkbuilder_idx is None:
        raise RuntimeError(f"Unexpected APK build command from ninja: {cmd_lines[-1]}")

    overridden_flags = {
        "--output-apk",
        "--secondary-android-abi",
        "--secondary-native-libs",
        "--depfile",
    }
    cmd = [python_bin, tokens[apkbuilder_idx]]
    i = apkbuilder_idx + 1
    while i < len(tokens):
        tok = tokens[i]
        if tok in overridden_flags:
            i += 2
            continue
        if any(tok.startswith(f"{flag}=") for flag in overridden_flags):
            i += 1
            continue
        cmd.append(tok)
        i += 1

    os.makedirs(os.path.dirname(dst_apk), exist_ok=True)
    cmd.extend(
        [
            f"--output-apk={os.path.abspath(dst_apk)}",
            f"--secondary-android-abi={secondary_abi}",
            f"--secondary-native-libs={json.dumps(secondary_libs_rel)}",
        ]
    )
    run_cmd(cmd, cwd=primary_out_dir, env=env)
    print(
        f"[prepare] Built multi-ABI APK ({primary_abi}, {secondary_abi}) -> {dst_apk}",
        flush=True,
    )


def populate_prebuilts(
    angle_dir: str,
    out_rel_dirs: list[str],
    target_cpus: list[str],
    prebuilts_dir: str,
    traces: list[str],
    env: dict[str, str],
) -> None:
    traces_src_dir = os.path.join(angle_dir, "src", "tests", "restricted_traces")

    required_build_outputs = []
    for out_rel_dir in out_rel_dirs:
        out_dir = os.path.join(angle_dir, out_rel_dir)
        # The APK bundles only the trace libraries it was built with, so refuse to pair a stale
        # build with a different trace selection (e.g. --skip-build after changing --traces).
        trace_list_src = os.path.join(out_dir, "gen", "trace_list.json")
        if os.path.isfile(trace_list_src):
            with open(trace_list_src, "r", encoding="utf-8") as f:
                built_traces = json.load(f)
            if built_traces != traces:
                raise RuntimeError(
                    f"{trace_list_src} lists {built_traces}, but the selected traces are "
                    f"{traces}. Rebuild without --skip-build."
                )
        required_build_outputs.append(
            os.path.join(
                out_dir, "angle_trace_tests_apk", "angle_trace_tests-debug.apk"
            )
        )

    copies = [
        (
            os.path.join(
                angle_dir,
                "src",
                "tests",
                "perf_tests",
                "angle_trace_tests_expectations.txt",
            ),
            "angle_trace_tests_expectations.txt",
        ),
    ]
    if len(target_cpus) == 1:
        copies.insert(0, (required_build_outputs[0], "angle_trace_tests-debug.apk"))

    for trace in traces:
        for filename in (f"{trace}.json", f"{trace}.angledata.gz"):
            copies.append(
                (
                    os.path.join(traces_src_dir, trace, filename),
                    os.path.join("restricted_traces", trace, filename),
                )
            )

    # Check everything up front so a broken build never leaves prebuilts/ half-populated.
    missing = [
        src
        for src in [*required_build_outputs, *(s for s, _ in copies)]
        if not os.path.isfile(src)
    ]
    if missing:
        raise FileNotFoundError(
            "Missing build outputs or trace data:\n  "
            + "\n  ".join(dict.fromkeys(missing))
        )

    # prebuilts/ is fully generated by this script; start clean so traces dropped from the
    # selection don't leave stale files behind.
    if os.path.isdir(prebuilts_dir):
        shutil.rmtree(prebuilts_dir)
    os.makedirs(prebuilts_dir)

    if len(target_cpus) > 1:
        build_multi_abi_apk(
            angle_dir,
            out_rel_dirs,
            target_cpus,
            os.path.join(prebuilts_dir, "angle_trace_tests-debug.apk"),
            env,
        )

    for src, rel_dst in copies:
        copy_file(src, os.path.join(prebuilts_dir, rel_dst))

    trace_list_dst = os.path.join(prebuilts_dir, "trace_list.json")
    with open(trace_list_dst, "w", encoding="utf-8") as f:
        json.dump(traces, f, indent=2)
        f.write("\n")
    print(f"[prepare] Wrote {trace_list_dst}", flush=True)


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Check out ANGLE, build trace test binaries, and populate prebuilts/."
    )
    parser.add_argument(
        "--work-dir",
        default=os.environ.get("ANGLE_TRACES_WORK_DIR", os.getcwd()),
        help="Base working directory for angle/ and prebuilts/ "
        "(default: $ANGLE_TRACES_WORK_DIR or current directory).",
    )
    parser.add_argument(
        "--angle-dir",
        help="Directory for the ANGLE checkout (default: <work-dir>/angle).",
    )
    parser.add_argument(
        "--angle-revision",
        default=DEFAULT_ANGLE_REVISION,
        help=f"ANGLE git revision to check out (default: {DEFAULT_ANGLE_REVISION}).",
    )
    parser.add_argument(
        "--prebuilts-dir",
        help="Output directory for prebuilts (default: <work-dir>/prebuilts).",
    )
    parser.add_argument(
        "--depot-tools",
        default=os.environ.get("DEPOT_TOOLS"),
        help="Optional path to Chromium depot_tools (default: $DEPOT_TOOLS or PATH).",
    )
    parser.add_argument(
        "--sync",
        action="store_true",
        help="Force running gclient sync even if dependencies are already present.",
    )
    parser.add_argument(
        "--skip-build",
        action="store_true",
        help="Skip gn/autoninja build and only copy existing outputs to prebuilts/.",
    )
    parser.add_argument(
        "--out-dir",
        default=OUT_REL_DIR,
        help="Relative build output directory prefix inside angle/ (default: out/Android; "
        "appends _<cpu> when building multiple target CPUs).",
    )
    parser.add_argument(
        "--target-cpu",
        nargs="+",
        default=DEFAULT_TARGET_CPUS,
        choices=list(CPU_TO_ANDROID_ABI.keys()),
        help="GN target_cpu value(s) for the Android APK build (default: x64 arm64).",
    )
    parser.add_argument(
        "--traces",
        nargs="+",
        default=SELECTED_TRACES,
        metavar="TRACE",
        help="Restricted traces to check out, build, and copy into prebuilts/ "
        "(default: SELECTED_TRACES).",
    )
    args = parser.parse_args()

    work_dir = os.path.abspath(os.path.expanduser(args.work_dir))
    angle_dir = os.path.abspath(
        os.path.expanduser(args.angle_dir or os.path.join(work_dir, "angle"))
    )
    prebuilts_dir = os.path.abspath(
        os.path.expanduser(args.prebuilts_dir or os.path.join(work_dir, "prebuilts"))
    )

    try:
        ensure_outside_repo(angle_dir, "angle_dir")
        ensure_outside_repo(prebuilts_dir, "prebuilts_dir")
        env = build_env(args.depot_tools, require_build_tools=not args.skip_build)
    except Exception as exc:
        print(f"[prepare] Error: {exc}", file=sys.stderr)
        return 1

    traces = list(dict.fromkeys(args.traces))
    target_cpus = list(dict.fromkeys(args.target_cpu))
    out_rel_dirs = [
        out_rel_dir_for_cpu(args.out_dir, cpu, len(target_cpus)) for cpu in target_cpus
    ]

    checkout_and_sync_angle(angle_dir, args.angle_revision, traces, args.sync, env)
    if not args.skip_build:
        for cpu, out_rel_dir in zip(target_cpus, out_rel_dirs):
            build_angle(angle_dir, out_rel_dir, cpu, traces, env)
    populate_prebuilts(angle_dir, out_rel_dirs, target_cpus, prebuilts_dir, traces, env)
    print(f"[prepare] Successfully populated {prebuilts_dir}.", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
