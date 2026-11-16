"""ADB commands."""

import argparse

from sequence.agent import android_home
from sequence.agent import goldfish

from test_seq.proto import adb_pb2
from test_seq.proto import test_sequencer_pb2

_adb_counter = 0


def base(
    ns: argparse.Namespace,
    args: list[str],
    timeout_seconds=60,
    run_dir="",
    goldfish_id=goldfish.ID,
) -> test_sequencer_pb2.AgentConfig:
    del ns  # Unused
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
                id=android_home.ID,
                src="android_home",
            ),
            test_sequencer_pb2.Import(
                id=goldfish_id,
                src="serial_number",
            ),
        ],
    )


def stabilize(
    ns: argparse.Namespace,
    goldfish_id=goldfish.ID,
) -> list[test_sequencer_pb2.AgentConfig]:
    """Returns a list of ADB commands to stabilize the emulator environment."""
    return [
        # Force Setup Wizard to consider itself complete
        base(
            ns,
            ["shell", "settings", "put", "global", "device_provisioned", "1"],
            goldfish_id=goldfish_id,
        ),
        base(
            ns,
            ["shell", "settings", "put", "secure", "user_setup_complete", "1"],
            goldfish_id=goldfish_id,
        ),
        # Kill the first-boot Phenotype/GMS sync loop by freezing background updaters
        base(
            ns,
            ["shell", "pm", "disable-user", "--user", "0", "com.android.vending"],
            goldfish_id=goldfish_id,
        ),
        base(
            ns,
            [
                "shell",
                "pm",
                "disable-user",
                "--user",
                "0",
                "com.google.android.configupdater",
            ],
            goldfish_id=goldfish_id,
        ),
        # Disable Google Play Services (GMS) to stop heavy background syncs and telemetry
        base(
            ns,
            [
                "shell",
                "pm",
                "disable-user",
                "--user",
                "0",
                "com.google.android.gms",
            ],
            goldfish_id=goldfish_id,
        ),
        # Disable Google Services Framework (GSF) to prevent related background wakeups
        base(
            ns,
            [
                "shell",
                "pm",
                "disable-user",
                "--user",
                "0",
                "com.google.android.gsf",
            ],
            goldfish_id=goldfish_id,
        ),
        # Force-stop the specific services known to jam the broadcast queue, these
        # seem to go down frequently
        base(
            ns,
            ["shell", "am", "force-stop", "com.android.settings"],
            goldfish_id=goldfish_id,
        ),
        base(
            ns,
            ["shell", "am", "force-stop", "com.google.android.bluetooth"],
            goldfish_id=goldfish_id,
        ),
        base(
            ns,
            ["shell", "am", "force-stop", "com.android.phone"],
            goldfish_id=goldfish_id,
        ),
        base(
            ns,
            ["shell", "am", "force-stop", "com.google.android.gms"],
            goldfish_id=goldfish_id,
        ),
        # Hide all "App has stopped" and "App isn't responding" dialogs
        base(
            ns,
            ["shell", "settings", "put", "global", "hide_error_dialogs", "1"],
            goldfish_id=goldfish_id,
        ),
        # Disable window, transition, and animator scaling
        base(
            ns,
            ["shell", "settings", "put", "global", "window_animation_scale", "0.0"],
            goldfish_id=goldfish_id,
        ),
        base(
            ns,
            [
                "shell",
                "settings",
                "put",
                "global",
                "transition_animation_scale",
                "0.0",
            ],
            goldfish_id=goldfish_id,
        ),
        base(
            ns,
            [
                "shell",
                "settings",
                "put",
                "global",
                "animator_duration_scale",
                "0.0",
            ],
            goldfish_id=goldfish_id,
        ),
        base(ns, ["shell", "am", "kill-all"], goldfish_id=goldfish_id),
    ]


def wait_for_broadcasts(
    ns: argparse.Namespace, api_level: int | None, goldfish_id: str = goldfish.ID
) -> list[test_sequencer_pb2.AgentConfig]:
    """Waits for teardown broadcasts to flush on API levels that support those `am` commands."""
    if api_level is None:
        return []
    ret = []
    if api_level >= 34:
        ret.append(
            base(
                ns,
                ["shell", "am", "wait-for-broadcast-barrier"],
                goldfish_id=goldfish_id,
            )
        )
    if api_level >= 29:
        ret.append(
            base(
                ns,
                ["shell", "am", "wait-for-broadcast-idle"],
                goldfish_id=goldfish_id,
                timeout_seconds=180,
            )
        )
    return ret


def wait_for_network_connectivity(
    ns: argparse.Namespace, api_level: int | None, goldfish_id: str = goldfish.ID
) -> list[test_sequencer_pb2.AgentConfig]:
    """Ensures guest WiFi is connected and host gateway 10.0.2.2 is reachable (b/571293062)."""
    if api_level is None or api_level < 29:
        return []
    return [
        base(
            ns,
            [
                "shell",
                "svc wifi enable; "
                "svc data enable; "
                "for i in $(seq 1 10); do "
                "if ping -c 1 -W 1 10.0.2.2 >/dev/null 2>&1; then exit 0; fi; "
                "cmd wifi connect-network AndroidWifi open >/dev/null 2>&1; "
                "sleep 2; "
                "done; "
                "ping -c 1 -W 2 10.0.2.2",
            ],
            timeout_seconds=30,
            goldfish_id=goldfish_id,
        )
    ]
