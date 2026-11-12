"""Tool to generate tradefed configuration XML files.

Usage:
  config_gen.py <kind>

If a module has an empty list in EXCLUSIONS, it is excluded.
If a module has a non-empty list in EXCLUSIONS, only those tests are excluded.
All other tests are included.
"""

import enum
import os
import sys


class Kind(enum.Enum):
    PRESUBMIT = 1
    EMU_NOW = 2
    EMU_NOW_NO_DEQP = 3


ALL_MODULES = [
    "AccessibilityTest",
    "AdbEmuSnapshotTest",
    "AdbPushPullTest",
    "AdbScreenCapTest",
    "AngleTracesTest",
    "AudioTest",
    "AvdTest",
    "BatteryTest",
    "BootTest",
    "BrightnessTest",
    "CallTest",
    "ClipboardTest",
    "ConnectivityTest",
    "ControlKeysTest",
    "DeqpRunnerTest",
    "DeviceHubUiTest",
    "DisplayNameTest",
    "FoldableDisplayTest",
    "InputTest",
    "LegacyInputTest",
    "MapsUiTest",
    "MemtestVulkanTest",
    "NamedSnapshotTest",
    "NetsimDaemonTest",
    "NetsimSingleDeviceTest",
    "PerfBenchmarkTest",
    "RecordingTest",
    "ResizableDisplayTest",
    "ResizableTest",
    "ScreenshotTest",
    "SensorTest",
    "SmsTest",
    "SnapshotTest",
    "SnapshotRotationTest",
    "SnapshotUiTest",
    "SnapshotVersionTest",
    "TelnetTest",
    "VulkanAppTest",
    "WebGlAquariumUiTest",
]

# Maps Kind to a map of module name to a list of excluded test methods. If the
# list is empty, the entire module is excluded.
EXCLUSIONS = {
    Kind.PRESUBMIT: {
        # Needs an X display to run the Electron UI, which CI bots lack.
        "DeviceHubUiTest": [],
        "MapsUiTest": [],
        "SnapshotUiTest": [],
        "WebGlAquariumUiTest": [],
        # Needs a foldable AVD configuration (see //ets/foldable).
        "FoldableDisplayTest": [],
        # Standalone 60-second Vulkan compute stress test; not in presubmit yet.
        "MemtestVulkanTest": [],
        # Needs a resizable AVD configuration (see //ets/resizable).
        "ResizableDisplayTest": [],
        # Needs a resizable AVD configuration (see //ets/java/com/android/tools/e2etests/resizable).
        "ResizableTest": [],
        # Not yet implemented on emu-next.
        "AccessibilityTest": [],
        "AvdTest": [],
        "BrightnessTest": [],
        "CallTest": [],
        # Failing on emu-next.
        "ControlKeysTest": [
            "com.android.tools.e2etests.events.ControlKeysTest#screenshot"
        ],
        # Auto-stop after time limit is not yet supported on emu-next.
        "RecordingTest": [
            "com.android.tools.e2etests.recording.RecordingTest#screenRecordingDuration",
        ],
        # SnapshotTest#snapshotTraceFileSet checks snapshot.trace, which emu-next does not write.
        "SnapshotTest": [
            "com.android.tools.e2etests.snapshot.SnapshotTest#snapshotTraceFileSet"
        ],
        # Dedicated multi-launch snapshot sequences under //ets/snapshot.
        "AdbEmuSnapshotTest": [],
        "NamedSnapshotTest": [],
        "SnapshotRotationTest": [],
        "SnapshotVersionTest": [],
        # Long-running graphics performance benchmarks (require external app bundles/keys).
        "PerfBenchmarkTest": [],
    },
    Kind.EMU_NOW: {
        # The golden images were captured on emu-next with -gpu lavapipe.
        "AngleTracesTest": [],
        # Standalone 60-second Vulkan compute stress test; not in presubmit yet.
        "MemtestVulkanTest": [],
        # Exercises the v2 AudioService, which only emu-next implements.
        "AudioTest": [],
        # Tests emu-next's goldfish-events device gating on API < 29.
        "LegacyInputTest": [],
        # Needs an X display to run the Electron UI, which CI bots lack.
        "DeviceHubUiTest": [],
        "MapsUiTest": [],
        "SnapshotUiTest": [],
        "WebGlAquariumUiTest": [],
        # Needs a foldable AVD configuration (see //ets/foldable).
        "FoldableDisplayTest": [],
        # Needs a resizable AVD configuration (see //ets/resizable).
        "ResizableDisplayTest": [],
        # Needs a resizable AVD configuration (see //ets/java/com/android/tools/e2etests/resizable).
        "ResizableTest": [],
        # Dedicated multi-launch snapshot sequences under //ets/snapshot.
        "AdbEmuSnapshotTest": [],
        "NamedSnapshotTest": [],
        "SnapshotRotationTest": [],
        "SnapshotVersionTest": [],
        # These tests experience timeouts.
        "CallTest": [
            "com.android.tools.e2etests.call.CallTest#acceptCall",
            "com.android.tools.e2etests.call.CallTest#disconnectCall",
            "com.android.tools.e2etests.call.CallTest#takeCallOffHold",
            "com.android.tools.e2etests.call.CallTest#placeCallOnHold",
        ],
        # Only recording over telnet is supported on emu-now.
        "RecordingTest": [
            "com.android.tools.e2etests.recording.RecordingTest#screenRecordingDuration",
            "com.android.tools.e2etests.recording.RecordingTest#screenRecordSendsEvent",
            "com.android.tools.e2etests.recording.RecordingTest#screenRecordsVideo",
            "com.android.tools.e2etests.recording.RecordingTest#canOnlyRecordOnce",
            "com.android.tools.e2etests.recording.RecordingTest#screenRecordsVideoInWebm",
            "com.android.tools.e2etests.recording.RecordingTest#screenRecordingDuration",
            "com.android.tools.e2etests.recording.RecordingTest#screenRecordsWithDifferentOrientations",
        ],
        "PerfBenchmarkTest": [],
    },
}

EXCLUSIONS[Kind.EMU_NOW_NO_DEQP] = EXCLUSIONS[Kind.EMU_NOW] | {
    "DeqpRunnerTest": (),
    # TODO(b/570641589): Re-enable once Vulkan tests are fixed.
    "VulkanAppTest": [
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunGears",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunGltfViewer",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunQrGenerator",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunTriangle",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunVulkanCapsViewer",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunVulkanSamplesHelloTriangle",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunVulkanSamplesHelloTriangle13",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunVulkanSamplesTextureLoading",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunVulkanSamplesDynamicUniformBuffers",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunVulkanSamplesComputeNbody",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunVulkanSamplesSynchronization2",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunVulkanSamplesSwapchainImages",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#testRunVulkanSamplesSubpasses",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#vulkanLavapipe",
        "com.android.tools.e2etests.vulkan.VulkanAppTest#vulkanLegacyApiGating",
    ],
}

HEADER = """
<configuration description="Presubmit tests">
    <include name="ets" />
"""

ENTRY = '    <option name="%s-filter" value="%s" />'

FOOTER = "</configuration>"


def main():
    if len(sys.argv) != 2:
        sys.stderr.write("Usage: python3 config_gen.py <kind>\n")
        os.exit(1)
    kind = Kind[sys.argv[1]]
    print(HEADER)
    for module in ALL_MODULES:
        exclusions = EXCLUSIONS[kind].get(module, None)
        if exclusions is None:
            print(ENTRY % ("include", module))
        elif len(exclusions) == 0:
            print(ENTRY % ("exclude", module))
        else:
            print(ENTRY % ("include", module))
            for test_method in exclusions:
                print(ENTRY % ("exclude", f"{module} {test_method}"))
    print(FOOTER)


if __name__ == "__main__":
    main()
