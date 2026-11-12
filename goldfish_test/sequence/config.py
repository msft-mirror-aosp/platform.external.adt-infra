"""Library to help creating and running test sequencer configs.

The *_type functions below are intended to be used as the type argument to add_argument().
"""

import argparse
from collections.abc import Callable
import os

from google.protobuf import text_format
from python.runfiles import Runfiles
from sequence import run

from test_seq.proto import test_sequencer_pb2


def path_type(value: str) -> str:
    """Turns a rlocationpath into an absolute path."""
    runfiles = Runfiles.Create()
    return runfiles.Rlocation(value)


def dir_type(value: str) -> str:
    resolved = value if os.path.isabs(value) else path_type(value)
    return resolved if os.path.isdir(resolved) else os.path.dirname(resolved)


def symlink_dir_type(value: str) -> str:
    sym_dir = os.path.join(os.environ["TEST_TMPDIR"], os.path.basename(value))
    os.symlink(dir_type(value), sym_dir, target_is_directory=True)
    return sym_dir


def main(
    parser: argparse.ArgumentParser,
    get_config: Callable[[argparse.Namespace], list[test_sequencer_pb2.AgentConfig]],
):
    _add_args(parser)
    # Process the config once using the FlagRegister to register any flags used from agent_common.py.
    # This ensures only used flags are registered as they are all considered required if used.
    get_config(_FlagRegister(parser))

    # Now parse the flags and create the config.
    args = parser.parse_args()
    cfg = text_format.MessageToString(
        test_sequencer_pb2.TestSequence(agent=get_config(args))
    )

    if args.mode == "print":
        print(cfg)
    elif args.mode == "run":
        # NOTE: All of the java tools are passed in, just use the first.
        java_paths = [args.java_path[0]] if args.java_path else []
        run.run(args.test_seq_path, cfg, java_paths)


def _add_args(parser: argparse.ArgumentParser):
    parser.add_argument(
        "--mode",
        choices=["print", "run"],
        default="run",
        help="Mode to run, print: print .txtpb, run: run the sequence",
    )
    parser.add_argument(
        "--test_seq_path",
        type=path_type,
        help="Path to the test sequencer binary",
        required=True,
    )
    parser.add_argument(
        "--java_path",
        nargs="*",
        type=dir_type,
        help="Paths to the java tools to put in PATH",
        default=[],
    )


_KNOWN_FLAGS = {
    "abi": lambda p: p.add_argument(
        "--abi", help="ABI to run the tests as", required=True
    ),
    "angle_traces_dir": lambda p: p.add_argument(
        "--angle_traces_dir",
        type=dir_type,
        help="Path to the extracted ANGLE traces archive with prebuilts/ and golden/",
    ),
    "avd_ini": lambda p: p.add_argument(
        "--avd_ini",
        action="append",
        default=[],
        help="Extra AVD config.ini entries (comma-separated key=value), e.g. hw.lcd.width=1080."
        " May be repeated; all occurrences are applied in order.",
    ),
    "build_tools_extract_dir": lambda p: p.add_argument(
        "--build_tools_extract_dir",
        type=dir_type,
        help="Path to the extracted build tools",
        required=True,
    ),
    "cts_verifier_extract_dir": lambda p: p.add_argument(
        "--cts_verifier_extract_dir",
        type=dir_type,
        help="Path to the extracted cts-verifier",
        required=True,
    ),
    "device_hub_dir": lambda p: p.add_argument(
        "--device_hub_dir",
        type=path_type,
        help="Path to the extracted android-device-hub directory",
    ),
    "display_dir": lambda p: p.add_argument(
        "--display_dir",
        type=dir_type,
        help="Path to the display testlib directory (Xvfb and ffmpeg)",
    ),
    "emulator_access_json": lambda p: p.add_argument(
        "--emulator_access_json",
        type=path_type,
        help="Path to the emulator_access.json",
        required=True,
    ),
    "ets_plan": lambda p: p.add_argument(
        "--ets_plan",
        help="ETS plan to run (ets, presubmit, ...)",
        required=True,
    ),
    "goldfish_zip": lambda p: p.add_argument(
        "--goldfish_zip", type=path_type, help="Path to the goldfish zip"
    ),
    "is_prebuilt_emulator": lambda p: p.add_argument(
        "--is_prebuilt_emulator",
        action="store_true",
        help="If true, the emulator is prebuilt and does not support -not-in-bazel",
    ),
    "gears_extract_dir": lambda p: p.add_argument(
        "--gears_extract_dir",
        type=dir_type,
        help="Path to the extracted gears app",
        required=True,
    ),
    "gltf_viewer_extract_dir": lambda p: p.add_argument(
        "--gltf_viewer_extract_dir",
        type=dir_type,
        help="Path to the extracted gltf-viewer app",
        required=True,
    ),
    "hellovk_extract_dir": lambda p: p.add_argument(
        "--hellovk_extract_dir",
        type=dir_type,
        help="Path to the extracted hellovk app",
        required=True,
    ),
    "qr_generator_extract_dir": lambda p: p.add_argument(
        "--qr_generator_extract_dir",
        type=dir_type,
        help="Path to the extracted qr-generator app",
        required=True,
    ),
    "triangle_extract_dir": lambda p: p.add_argument(
        "--triangle_extract_dir",
        type=dir_type,
        help="Path to the extracted triangle app",
        required=True,
    ),
    "vulkan_samples_extract_dir": lambda p: p.add_argument(
        "--vulkan_samples_extract_dir",
        type=dir_type,
        help="Path to the extracted vulkan_samples app",
        required=True,
    ),
    "vulkancapsviewer_extract_dir": lambda p: p.add_argument(
        "--vulkancapsviewer_extract_dir",
        type=dir_type,
        help="Path to the extracted vulkancapsviewer app",
        required=True,
    ),
    "image_extract_dir": lambda p: p.add_argument(
        "--image_extract_dir",
        type=dir_type,
        help="Path to the extracted image",
        required=True,
    ),
    "memtest_vulkan_dir": lambda p: p.add_argument(
        "--memtest_vulkan_dir",
        type=dir_type,
        help="Path to the extracted memtest_vulkan archive with ABI subdirectories",
    ),
    "platform_tools_extract_dir": lambda p: p.add_argument(
        "--platform_tools_extract_dir",
        type=dir_type,
        help="Path to the extracted platform tools",
        required=True,
    ),
    "emulator_args": lambda p: p.add_argument(
        "--emulator_args",
        help=(
            "Extra arguments appended to every emulator launch of the sequence (comma-separated),"
            " e.g. -no-snapshot."
        ),
        required=False,
        default="",
    ),
    "relaunch_emulator_args": lambda p: p.add_argument(
        "--relaunch_emulator_args",
        help=(
            "Extra arguments appended only to the emulator relaunches of the snapshot sequence"
            " (comma-separated), e.g. -snapshot,ets_named to boot the relaunches from a named"
            " snapshot. Requires --snapshot_relaunch_rounds."
        ),
        required=False,
        default="",
    ),
    "skip_snapshot_relaunch": lambda p: p.add_argument(
        "--skip_snapshot_relaunch",
        action="store_true",
        help="If true, do not relaunch the emulator for a second ETS_SNAPSHOT pass after ets_close",
    ),
    "snapshot_relaunch_rounds": lambda p: p.add_argument(
        "--snapshot_relaunch_rounds",
        type=int,
        default=0,
        help=(
            "If set, run the ETS plan with snapshot_phase=cold_boot, then this many times: shut the"
            " emulator down through gRPC (which saves its snapshot), relaunch it from the snapshot"
            " and run the plan again with snapshot_phase=load_<N>. Replaces the ETS_SNAPSHOT pass."
        ),
    ),
    "tradefed_args": lambda p: p.add_argument(
        "--tradefed_args",
        help="Arguments to pass to tradefed (comma-separated)",
        required=False,
        default="",
    ),
    "tradefed_extract_dir": lambda p: p.add_argument(
        "--tradefed_extract_dir",
        type=symlink_dir_type,
        help="Path to the extracted tradefed zip",
        required=True,
    ),
    "tradefed_zip": lambda p: p.add_argument(
        "--tradefed_zip",
        type=path_type,
        help="Path to the android-ets zip",
        required=True,
    ),
}


class _FlagRegister(argparse.Namespace):
    """Calls add_argument() for any known flag associated with a reference attribute."""

    def __init__(self, parser: argparse.ArgumentParser):
        self._parser = parser
        self._seen = set()

    def __getattr__(self, name):
        if name not in self._seen and name in _KNOWN_FLAGS:
            self._seen.add(name)
            _KNOWN_FLAGS[name](self._parser)
        return ""
