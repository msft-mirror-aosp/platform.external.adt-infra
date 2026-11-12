"""Common agent configurations."""

import argparse
import os
import re

from test_seq.proto import adb_pb2
from test_seq.proto import android_home_pb2
from test_seq.proto import avd_pb2
from test_seq.proto import crashreport_pb2
from test_seq.proto import extract_pb2
from test_seq.proto import goldfish_pb2
from test_seq.proto import junit_xml_result_pb2
from test_seq.proto import test_sequencer_pb2
from test_seq.proto import tradefed_pb2

_adb_counter = 0


def adb(
    ns: argparse.Namespace,
    args: list[str],
    timeout_seconds=60,
    run_dir="",
    goldfish_id="goldfish",
) -> test_sequencer_pb2.AgentConfig:
    global _adb_counter
    _adb_counter += 1
    return test_sequencer_pb2.AgentConfig(
        id=f"adb-{_adb_counter}",
        adb=adb_pb2.ADB(
            args=args,
            run_dir=run_dir,
            timeout_seconds=timeout_seconds,
        ),
        imports=[
            test_sequencer_pb2.Import(
                id="android_home",
                src="android_home",
            ),
            test_sequencer_pb2.Import(
                id=goldfish_id,
                src="serial_number",
            ),
        ],
    )


def android_home(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    return test_sequencer_pb2.AgentConfig(
        android_home=android_home_pb2.AndroidHome(
            extract_dir=ns.platform_tools_extract_dir,
        )
    )


def avd(
    ns: argparse.Namespace,
    id: str = "avd",
    display_name: str = "UTF8🤖",
) -> test_sequencer_pb2.AgentConfig:
    return test_sequencer_pb2.AgentConfig(
        id=id,
        avd=avd_pb2.AVD(
            avd_config_ini=[
                f"avd.ini.displayname={display_name}",
                "avd.ini.encoding=UTF-8",
                "disk.dataPartition.size=4G",
                "hw.accelerometer=yes",
                "hw.audioInput=yes",
                "hw.battery=yes",
                "hw.camera.back=emulated",
                "hw.camera.front=emulated",
                "hw.cpu.ncore=4",
                "hw.device.hash2=MD5:2fa0e16c8cceb7d385183284107c0c88",
                "hw.device.manufacturer=Google",
                "hw.device.name=Pixel 7 Pro",
                "hw.dPad=no",
                "hw.gps=yes",
                "hw.gpu.enabled=yes",
                "hw.keyboard=yes",
                "hw.lcd.density=560",
                "hw.lcd.height=3120",
                "hw.lcd.width=1440",
                "hw.mainKeys=no",
                "hw.ramSize=8192",
                "hw.sdCard=no",
                "hw.sensors.orientation=yes",
                "hw.sensors.proximity=yes",
                "hw.trackBall=no",
                "skin.dynamic=no",
                "skin.name=1440x3120",
                "skin.path=1440x3120",
                "tag.display=Google Play",
                "tag.id=google_apis_playstore",
            ],
            cleanup=True,
            extract_dir=ns.image_extract_dir,
        ),
    )


def avd_ets(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    ret = avd(ns)
    ret.avd.avd_config_ini[:] = [
        "avd.ini.displayname=UTF8🤖",
        "hw.ramSize=8192",  # Make sure we do not run under low memory conditions.
    ]
    # Plans can add entries, e.g. the //ets/ui plans set a phone sized screen.
    # Split only on commas followed by key=value so comma-separated values like
    # hw.sensor.posture_list=1, 2, 3 stay intact.
    ret.avd.avd_config_ini.extend(
        e for e in re.split(r",(?=[A-Za-z0-9_.]+\s*=)", ",".join(ns.avd_ini or [])) if e
    )
    return ret


def crash_report() -> test_sequencer_pb2.AgentConfig:
    return test_sequencer_pb2.AgentConfig(
        crashreport=crashreport_pb2.CrashReport(),
        imports=[
            test_sequencer_pb2.Import(
                id="goldfish_fetch",
                src="extract_dir",
            ),
        ],
    )


def cts(ns: argparse.Namespace, args: list[str]) -> test_sequencer_pb2.AgentConfig:
    ac = _tradefed(ns)
    ac.tradefed.extract_dir = ns.tradefed_extract_dir
    ac.tradefed.args.extend(args)
    ac.tradefed.args.extend(
        [
            "--skip-preconditions",
            "--skip-all-system-status-check",
            "-l",
            "INFO",
        ]
    )
    ac.imports.extend(
        [
            test_sequencer_pb2.Import(
                id="tradefed",
                src="has_retry_data",
                dst="retry",
            ),
        ]
    )
    return ac


def cts_verifier_fetch(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    return test_sequencer_pb2.AgentConfig(
        id="cts_verifier_fetch",
        extract=extract_pb2.Extract(path=ns.cts_verifier_zip),
    )


def _ets(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    ac = _tradefed(ns)
    ac.imports.append(
        test_sequencer_pb2.Import(
            id="tradefed_fetch",
            src="extract_dir",
        ),
    )
    return ac


# Host UI test modules that take the device hub and display options.
_UI_TEST_MODULES = (
    "DeviceHubUiTest",
    "FoldableDisplayTest",
    "MapsUiTest",
    "SnapshotUiTest",
    "WebGlAquariumUiTest",
)


def ets(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    ac = _ets(ns)
    vulkan_apks = {
        "gears": os.path.join(ns.gears_extract_dir, "gears", "gears-debug.apk"),
        "gltf-viewer": os.path.join(
            ns.gltf_viewer_extract_dir, "gltf-viewer", "gltf-viewer.apk"
        ),
        "hellovk": os.path.join(ns.hellovk_extract_dir, "hellovk", "hellovk.apk"),
        "qr-generator": os.path.join(
            ns.qr_generator_extract_dir, "qr-generator", "qr-generator.apk"
        ),
        "triangle": os.path.join(
            ns.triangle_extract_dir, "triangle", "triangle-debug.apk"
        ),
        "vulkan_samples": os.path.join(
            ns.vulkan_samples_extract_dir,
            "vulkan_samples",
            "vulkan_samples-release.apk",
        ),
        "vulkancapsviewer": os.path.join(
            ns.vulkancapsviewer_extract_dir,
            "vulkancapsviewer",
            "vulkancapsviewer_3.40_arm.apk",
        ),
    }
    ac.tradefed.args.extend(
        [
            ns.ets_plan,
            "--abi",
            ns.abi,
            "--retry-strategy",
            "RETRY_ANY_FAILURE",
            "--max-testcase-run-count",
            "3",
        ]
    )
    for app_name, apk_path in vulkan_apks.items():
        ac.tradefed.args.extend(
            [
                "--module-arg",
                f"VulkanAppTest:set-option:apk_paths:{app_name}={apk_path}",
            ]
        )
    if ns.device_hub_dir:
        for ui_mod in _UI_TEST_MODULES:
            ac.tradefed.args.extend(
                [
                    "--module-arg",
                    f"{ui_mod}:set-option:device_hub_path:{ns.device_hub_dir}",
                ]
            )
    if ns.display_dir:
        for ui_mod in (*_UI_TEST_MODULES, "ResizableDisplayTest", "SnapshotRotationTest"):
            ac.tradefed.args.extend(
                [
                    "--module-arg",
                    f"{ui_mod}:set-option:display_dir:{ns.display_dir}",
                ]
            )
    if ns.angle_traces_dir:
        ac.tradefed.args.extend(
            [
                "--module-arg",
                f"AngleTracesTest:set-option:angle_traces_dir:{ns.angle_traces_dir}",
            ]
        )
    if ns.memtest_vulkan_dir:
        ac.tradefed.args.extend(
            [
                "--module-arg",
                f"MemtestVulkanTest:set-option:memtest_vulkan_dir:{ns.memtest_vulkan_dir}",
            ]
        )
    if ns.tradefed_args:
        ac.tradefed.args.extend(ns.tradefed_args.split(","))
    ac.tradefed.args.append("--test-arg")
    ac.imports.append(
        test_sequencer_pb2.Import(
            id="goldfish",
            src="grpc_port",
            dst="args",
            re_replace="com.android.tradefed.testtype.AndroidJUnitTest:instrumentation-arg:grpc-port:=${1}",
        ),
    )
    return ac


def ets_close(
    ns: argparse.Namespace, id: str = "ets_close", goldfish_id: str = "goldfish"
) -> test_sequencer_pb2.AgentConfig:
    """Shuts the emulator started by goldfish_id down through gRPC, which saves its snapshot."""
    ac = _ets(ns)
    ac.id = id
    # The test closes the emulator so tradefed cannot connect to it via adb or an error will be
    # raised when it closes.
    imps = [i for i in ac.imports if i.src != "serial_number"]
    del ac.imports[:]
    ac.imports.extend(imps)
    ac.tradefed.args.extend(
        [
            "ets",
            "-m",
            "CloseEmulatorTest",
            "--suite-name",
            "ETS-CLOSE",
            "--abi",
            ns.abi,
            "--null-device",
        ]
    )
    ac.imports.extend(
        [
            test_sequencer_pb2.Import(
                id=goldfish_id,
                src="serial_number",
                dst="args",
                re_replace="--module-arg=CloseEmulatorTest:set-option:emu_serial:${1}",
            ),
        ]
    )
    return ac


def ets_external(
    ns: argparse.Namespace, serial_number: str, grpc_port: str
) -> test_sequencer_pb2.AgentConfig:
    _ = ns.skip_snapshot_relaunch
    ac = ets(ns)
    imps = [i for i in ac.imports if i.id != "goldfish"]
    del ac.imports[:]
    ac.imports.extend(imps)
    ac.tradefed.serial_number.append(serial_number)
    ac.tradefed.args.append(
        "com.android.tradefed.testtype.AndroidJUnitTest:instrumentation-arg:grpc-port:="
        + grpc_port
    )
    return ac


def ets_snapshot(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    ac = ets(ns)
    ac.id = "ets_snapshot"
    args = ac.tradefed.args[:]
    del ac.tradefed.args[:]
    args = (
        args[:-1]
        + [
            "--suite-name",
            "ETS_SNAPSHOT",
            "--module-arg=SnapshotTest:set-option:booted_from_snapshot:true",
            # Not about snapshots; covered by the cold boot pass.
            "--exclude-filter",
            "AngleTracesTest",
        ]
        + args[-1:]
    )
    ac.tradefed.args.extend(args)
    for imp in ac.imports:
        if imp.id == "goldfish":
            imp.id = "goldfish_snapshot"
    return ac


# //ets/ui and //ets/snapshot modules that run once per phase of the snapshot relaunch sequence
# (snapshot_phase option).
_SNAPSHOT_UI_TEST_MODULES = (
    "SnapshotUiTest",
    "SnapshotRotationTest",
    "SnapshotVersionTest",
    "NamedSnapshotTest",
    "ResizableDisplayTest",
    "WebGlAquariumUiTest",
    "MapsUiTest",
)


def _insert_ets_args(ac: test_sequencer_pb2.AgentConfig, args: list[str]):
    """Inserts args before the trailing --test-arg of ets(), whose value is imported."""
    tf_args = ac.tradefed.args[:]
    del ac.tradefed.args[:]
    ac.tradefed.args.extend(tf_args[:-1] + args + tf_args[-1:])


def _snapshot_phase_args(phase: str) -> list[str]:
    ret = []
    for mod in _SNAPSHOT_UI_TEST_MODULES:
        ret.extend(["--module-arg", f"{mod}:set-option:snapshot_phase:{phase}"])
    return ret


def ets_cold_boot_phase(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    """The ETS pass on the cold booted emulator of the snapshot relaunch sequence."""
    ac = ets(ns)
    _insert_ets_args(ac, _snapshot_phase_args("cold_boot"))
    return ac


def goldfish_load_id(round: int) -> str:
    return f"goldfish_load_{round}"


def ets_load_id(round: int) -> str:
    return f"ets_load_{round}"


def ets_close_load_id(round: int) -> str:
    return f"ets_close_load_{round}"


def goldfish_load_phase(
    ns: argparse.Namespace, round: int
) -> test_sequencer_pb2.AgentConfig:
    """Relaunches the emulator, which boots from the snapshot it saved when it was shut down."""
    return goldfish_load_snapshot_grpc(ns, id=goldfish_load_id(round))


def ets_load_phase(
    ns: argparse.Namespace, round: int
) -> test_sequencer_pb2.AgentConfig:
    """The ETS pass after the round-th relaunch of the emulator from its snapshot."""
    ac = ets(ns)
    ac.id = ets_load_id(round)
    _insert_ets_args(
        ac,
        [
            "--suite-name",
            f"ETS_LOAD_{round}",
            # Not about snapshots; covered by the cold boot pass.
            "--exclude-filter",
            "AngleTracesTest",
            "--exclude-filter",
            "DeviceHubUiTest",
        ]
        + _snapshot_phase_args(f"load_{round}"),
    )
    for imp in ac.imports:
        if imp.id == "goldfish":
            imp.id = goldfish_load_id(round)
    return ac


def ets_verifier(
    ns: argparse.Namespace, module: str = "CtsVerifierTest"
) -> test_sequencer_pb2.AgentConfig:
    ac = _ets(ns)
    ac.tradefed.args.extend(
        [
            "ets",
            "-m",
            module,
            "--abi",
            ns.abi,
            "--test-arg",
        ]
    )
    ac.imports.append(
        test_sequencer_pb2.Import(
            id="goldfish",
            src="grpc_port",
            dst="args",
            re_replace="com.android.tradefed.testtype.AndroidJUnitTest:instrumentation-arg:grpc-port:=${1}",
        ),
    )
    return ac


def goldfish(
    ns: argparse.Namespace,
    id: str = "goldfish",
    avd_id: str = "avd",
    port: int = 0,
) -> test_sequencer_pb2.AgentConfig:
    args = [
        "-verbose",
        "-show-kernel",
        "-metrics-collection",
    ]
    if port:
        args.extend(["-port", str(port)])
    if getattr(ns, "no_window", False) or not getattr(ns, "window", False):
        args.append("-qt-hide-window")
    if not getattr(ns, "is_prebuilt_emulator", False):
        args.append("-not-in-bazel")
    args.extend(_split_args(getattr(ns, "emulator_args", "")))

    return test_sequencer_pb2.AgentConfig(
        id=id,
        goldfish=goldfish_pb2.GoldFish(
            args=args,
            cleanup=True,
            emulator_path="emulator/emulator",
            max_attempts=3,
        ),
        imports=[
            test_sequencer_pb2.Import(
                id="android_home",
                src="android_home",
            ),
            test_sequencer_pb2.Import(
                id=avd_id,
                src="avd_path",
            ),
            test_sequencer_pb2.Import(
                id="goldfish_fetch",
                src="extract_dir",
            ),
        ],
    )


def goldfish_fetch(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    return test_sequencer_pb2.AgentConfig(
        id="goldfish_fetch",
        extract=extract_pb2.Extract(path=ns.goldfish_zip),
    )


def goldfish_grpc(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    ac = goldfish(ns)
    ac.goldfish.args.extend(
        [
            "-verbose-grpc",
            "-grpc-allowlist",
            ns.emulator_access_json,
        ]
    )
    return ac


def goldfish_load_snapshot_grpc(
    ns: argparse.Namespace, id: str = "goldfish_snapshot"
) -> test_sequencer_pb2.AgentConfig:
    ac = goldfish_grpc(ns)
    ac.id = id
    ac.goldfish.args.extend(_split_args(getattr(ns, "relaunch_emulator_args", "")))
    return ac


def _split_args(value: str) -> list[str]:
    """Splits a comma-separated flag value into arguments, dropping empty ones."""
    return [a for a in (value or "").split(",") if a]


def goldfish_very_verbose(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    ac = goldfish(ns)
    ac.goldfish.args.extend(
        [
            "-vmodule",
            "*=1",
        ]
    )
    return ac


def junit_xml_result(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    return test_sequencer_pb2.AgentConfig(
        junit_xml_result=junit_xml_result_pb2.JUnitXMLResult(),
        imports=[
            test_sequencer_pb2.Import(
                id="tradefed",
                src="results_dir",
            ),
        ],
    )


def junit_xml_result_ets_close(
    ns: argparse.Namespace,
) -> test_sequencer_pb2.AgentConfig:
    return test_sequencer_pb2.AgentConfig(
        id="junit_xml_ets_close",
        junit_xml_result=junit_xml_result_pb2.JUnitXMLResult(),
        imports=[
            test_sequencer_pb2.Import(
                id="ets_close",
                src="results_dir",
            ),
        ],
    )


def junit_xml_result_for(
    ns: argparse.Namespace, agent_id: str
) -> test_sequencer_pb2.AgentConfig:
    """Reports the results of the tradefed agent agent_id."""
    return test_sequencer_pb2.AgentConfig(
        id=f"junit_xml_{agent_id}",
        junit_xml_result=junit_xml_result_pb2.JUnitXMLResult(),
        imports=[
            test_sequencer_pb2.Import(
                id=agent_id,
                src="results_dir",
            ),
        ],
    )


def junit_xml_result_ets_snapshot(
    ns: argparse.Namespace,
) -> test_sequencer_pb2.AgentConfig:
    return test_sequencer_pb2.AgentConfig(
        id="junit_xml_ets_snapshot",
        junit_xml_result=junit_xml_result_pb2.JUnitXMLResult(),
        imports=[
            test_sequencer_pb2.Import(
                id="ets_snapshot",
                src="results_dir",
            ),
        ],
    )


def _tradefed(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    return test_sequencer_pb2.AgentConfig(
        tradefed=tradefed_pb2.Tradefed(
            args=[
                "run",
                "commandAndExit",
            ],
            build_tools_extract_dir=ns.build_tools_extract_dir,
            platform_tools_extract_dir=ns.platform_tools_extract_dir,
            preclean=True,
        ),
        imports=[
            test_sequencer_pb2.Import(
                id="goldfish",
                src="serial_number",
            ),
        ],
    )


def tradefed_fetch(ns: argparse.Namespace) -> test_sequencer_pb2.AgentConfig:
    return test_sequencer_pb2.AgentConfig(
        id="tradefed_fetch",
        extract=extract_pb2.Extract(path=ns.tradefed_zip),
    )
