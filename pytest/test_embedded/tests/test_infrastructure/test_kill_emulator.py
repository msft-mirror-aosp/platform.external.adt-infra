# Copyright 2026 The Android Open Source Project
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Tests that kill_emulator only matches real emulator processes.

Run with::

    python -m pytest tests/test_infrastructure/test_kill_emulator.py -q \
        --fetcher=/bin/true --avd_configs='[]'
"""

import psutil
import pytest

from emu.process.kill_emulator import (
    DEFAULT_PROCESS_NAMES,
    is_emulator_process,
    process_name_matches,
)

pytestmark = pytest.mark.std


class FakeProcess:
    """Minimal psutil.Process stand-in."""

    def __init__(self, name, pid=1234, gone=False):
        self._name = name
        self.pid = pid
        self._gone = gone

    def name(self):
        if self._gone:
            raise psutil.NoSuchProcess(self.pid)
        return self._name


@pytest.mark.parametrize(
    "name, expected",
    [
        ("x-terminal-emulator", False),
        ("gnome-terminal-emulator", False),
        ("emulator-helper", False),
        ("my-emulator", False),
        ("emulator", True),
        ("emulator.exe", True),
        ("emulator64-crash-service", True),
        ("qemu-system-x86_64", True),
        ("qemu-system-aarch64-headless", True),
        ("qemu-system-x86_64.exe", True),
        ("qemu-img", False),
        ("netsim", True),
        ("netsimd", True),
        ("netsimdx", True),
        ("netsimd-foo", False),
        ("adb", False),
        ("", False),
    ],
)
def test_default_names_match_exact_basenames(name, expected):
    assert is_emulator_process(FakeProcess(name)) is expected
    assert process_name_matches(name, DEFAULT_PROCESS_NAMES) is expected


def test_custom_names_are_exact_matches():
    # test_runner.py uses `-p adb` to clean up stray adb servers.
    assert is_emulator_process(FakeProcess("adb"), "adb") is True
    assert is_emulator_process(FakeProcess("adb.exe"), "adb") is True
    assert is_emulator_process(FakeProcess("adbd-wrapper"), "adb") is False
    assert is_emulator_process(FakeProcess("emulator"), "adb") is False
    # Comma separated lists with whitespace, and iterables, both work.
    assert (
        process_name_matches("netsimd", "emulator, qemu-system, netsim, netsimd")
        is True
    )
    assert (
        process_name_matches("qemu-system-x86_64", ["emulator", "qemu-system"]) is True
    )
    assert (
        process_name_matches("x-terminal-emulator", ["emulator", "qemu-system"])
        is False
    )


def test_full_path_names_use_basename():
    assert (
        process_name_matches("/usr/bin/x-terminal-emulator", DEFAULT_PROCESS_NAMES)
        is False
    )
    assert (
        process_name_matches("/opt/sdk/emulator/emulator", DEFAULT_PROCESS_NAMES)
        is True
    )
    assert (
        process_name_matches(r"C:\sdk\emulator\emulator.exe", DEFAULT_PROCESS_NAMES)
        is True
    )


def test_vanished_process_is_not_matched():
    assert is_emulator_process(FakeProcess("emulator", gone=True)) is False
