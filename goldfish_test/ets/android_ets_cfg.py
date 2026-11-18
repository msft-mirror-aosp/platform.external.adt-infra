"""Configuration to run ets."""

import argparse
import os
import sys

from sequence import agent_common
from sequence import config
from sequence.agent import adb
from sequence.agent import goldfish
from test_seq.proto import test_sequencer_pb2


def _read_image_api_level(ns: argparse.Namespace) -> int | None:
    """Reads `AndroidVersion.ApiLevel` from the system image's `source.properties`."""
    image_dir = getattr(ns, "image_extract_dir", "")
    abi = getattr(ns, "abi", "")
    if not image_dir:
        return None
    candidates = [
        os.path.join(image_dir, abi, "source.properties") if abi else "",
        os.path.join(image_dir, "source.properties"),
    ]
    for prop_path in candidates:
        if not prop_path or not os.path.isfile(prop_path):
            continue
        try:
            with open(prop_path, encoding="utf-8", errors="replace") as f:
                for raw_line in f:
                    line = raw_line.strip()
                    if line.startswith("AndroidVersion.ApiLevel="):
                        raw_val = line.split("=", 1)[1].strip()
                        try:
                            return int(raw_val.split(".", 1)[0])
                        except ValueError:
                            pass
        except OSError:
            continue
    return None


def get_config(ns: argparse.Namespace) -> list[test_sequencer_pb2.AgentConfig]:
    # TODO: b/553593925 Skip snapshots on macOS until the bug is fixed.
    # b/553593925, revert if happens again
    # btw, to trigger a test, bump b to 6: b = 5
    skip_relaunch = bool(ns.skip_snapshot_relaunch)
    # Cold boot pass, then this many {shut down (saves the snapshot), relaunch from the snapshot,
    # pass} rounds, instead of the single ETS_SNAPSHOT pass.
    relaunch_rounds = int(ns.snapshot_relaunch_rounds or 0)
    api_level = _read_image_api_level(ns)
    if api_level is None and getattr(ns, "image_extract_dir", ""):
        print(
            "WARNING: could not read AndroidVersion.ApiLevel from source.properties; "
            "skipping API 29+ broadcast and network wait commands",
            file=sys.stderr,
        )

    ret = [
        agent_common.goldfish_fetch(ns),
        agent_common.tradefed_fetch(ns),
        agent_common.android_home(ns),
        agent_common.avd_ets(ns),
        agent_common.crash_report(),
    ]
    if relaunch_rounds:
        ret.extend(
            [
                agent_common.junit_xml_result_ets_close(ns),
                agent_common.junit_xml_result(ns),
            ]
        )
        for r in range(1, relaunch_rounds + 1):
            ret.append(
                agent_common.junit_xml_result_for(ns, agent_common.ets_load_id(r))
            )
            if r < relaunch_rounds:
                ret.append(
                    agent_common.junit_xml_result_for(
                        ns, agent_common.ets_close_load_id(r)
                    )
                )
        ret.append(agent_common.goldfish_grpc(ns))
    elif skip_relaunch:
        ret.extend(
            [
                agent_common.junit_xml_result_ets_close(ns),
                agent_common.junit_xml_result(ns),
                agent_common.goldfish_grpc(ns),
            ]
        )
    else:
        ret.extend(
            [
                agent_common.junit_xml_result_ets_snapshot(ns),
                agent_common.junit_xml_result_ets_close(ns),
                agent_common.junit_xml_result(ns),
                agent_common.goldfish_grpc(ns),
            ]
        )

    ret.extend(adb.stabilize(ns))
    ret.extend(adb.wait_for_broadcasts(ns, api_level, goldfish.ID))
    ret.extend(adb.wait_for_network_connectivity(ns, api_level, goldfish.ID))
    ret.extend(
        [
            (
                agent_common.ets_cold_boot_phase(ns)
                if relaunch_rounds
                else agent_common.ets(ns)
            ),
            agent_common.ets_close(ns),
        ]
    )
    if relaunch_rounds:
        for r in range(1, relaunch_rounds + 1):
            ret.append(agent_common.goldfish_load_phase(ns, r))
            ret.extend(
                adb.wait_for_network_connectivity(
                    ns, api_level, goldfish_id=agent_common.goldfish_load_id(r)
                )
            )
            ret.append(agent_common.ets_load_phase(ns, r))
            if r < relaunch_rounds:
                ret.append(
                    agent_common.ets_close(
                        ns,
                        id=agent_common.ets_close_load_id(r),
                        goldfish_id=agent_common.goldfish_load_id(r),
                    )
                )
    elif not skip_relaunch:
        ret.append(agent_common.goldfish_load_snapshot_grpc(ns))
        ret.extend(
            adb.wait_for_network_connectivity(
                ns, api_level, goldfish_id="goldfish_snapshot"
            )
        )
        ret.append(agent_common.ets_snapshot(ns))
    return ret


if __name__ == "__main__":
    config.main(argparse.ArgumentParser(description=__doc__), get_config)
