"""Macro for running different ETS plans."""

load("@rules_android//rules:rules.bzl", "android_binary")
load("@rules_kotlin//kotlin:android.bzl", "kt_android_library")
load("@rules_kotlin//kotlin:jvm.bzl", "kt_jvm_test")
load(
    "//sequence:api_level.bzl",
    "SYSIMG_API_LEVELS",
    "avd_ini_args_for_api",
    "select_by_os_and_api",
    "sysimg_repo_for_api",
)
load("//sequence:sequence.bzl", "run_sequence")

def _ets_sequence(name, config, args = [], data = [], tags = []):
    run_sequence(
        name = name,
        size = "enormous",
        srcs = [config],
        args = args + [
            "--tradefed_zip",
            "$(rlocationpath //ets:android_ets_zip)",
        ] + select({
            "@platforms//os:linux": [
                "--abi",
                "x86_64",
                "--build_tools_extract_dir",
                "$(rlocationpath @build-tools-linux//:BUILD.bazel)",
                "--platform_tools_extract_dir",
                "$(rlocationpath @platform-tools-linux//:BUILD.bazel)",
            ],
            "@platforms//os:macos": [
                "--abi",
                "arm64-v8a",
                "--build_tools_extract_dir",
                "$(rlocationpath @build-tools-mac//:BUILD.bazel)",
                "--platform_tools_extract_dir",
                "$(rlocationpath @platform-tools-mac//:BUILD.bazel)",
            ],
        }),
        data = data + [
            "//ets:android_ets_zip",
        ] + select({
            "@platforms//os:linux": [
                "@build-tools-linux//:BUILD.bazel",
                "@build-tools-linux//:all_files",
                "@platform-tools-linux//:BUILD.bazel",
                "@platform-tools-linux//:all_files",
            ],
            "@platforms//os:macos": [
                "@build-tools-mac//:BUILD.bazel",
                "@build-tools-mac//:all_files",
                "@platform-tools-mac//:BUILD.bazel",
                "@platform-tools-mac//:all_files",
            ],
        }),
        exec_properties = {
            "dockerNetwork": "standard",
        },
        main = config,
        tags = tags + [
            # "exclusive-if-local" fails to parallelize on RBE
            # https://github.com/bazelbuild/bazel/issues/17834
            "resources:qemu_instances:1",
            "manual",
            "requires-network",
        ],
        deps = [
            "//sequence:agent_common",
            "//sequence:config",
            "//sequence/agent:agents",
            "@test_seq//test_seq/proto:test_sequencer_pb2",
        ],
    )

def _boot_normal_config(args, data, api_level = None):
    ret_args = args + [
        "--goldfish_zip",
        "$(rlocationpath @goldfish//emulator:release)",
        "--emulator_access_json",
        "$(rlocationpath @goldfish//emulator/libs/grpc_security:unsecure-emulator-access)",
    ] + select_by_os_and_api(
        linux_fn = lambda api: [
            "--image_extract_dir",
            "$(rlocationpath @%s//:BUILD.bazel)" % sysimg_repo_for_api(api, "x86_64"),
        ] + avd_ini_args_for_api(api),
        macos_fn = lambda api: [
            "--image_extract_dir",
            "$(rlocationpath @%s//:BUILD.bazel)" % sysimg_repo_for_api(api, "arm64-v8a"),
        ] + avd_ini_args_for_api(api),
        api_level = api_level,
        api_levels = SYSIMG_API_LEVELS,
    )
    ret_data = data + [
        "@goldfish//emulator:release",
        "@goldfish//emulator/libs/grpc_security:unsecure-emulator-access",
    ] + select_by_os_and_api(
        linux_fn = lambda api: [
            "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "x86_64"),
            "@%s//:all_files" % sysimg_repo_for_api(api, "x86_64"),
        ],
        macos_fn = lambda api: [
            "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "arm64-v8a"),
            "@%s//:all_files" % sysimg_repo_for_api(api, "arm64-v8a"),
        ],
        api_level = api_level,
        api_levels = SYSIMG_API_LEVELS,
    )
    return ret_args, ret_data

def _boot_local_config(args, data):
    ret_args = args + [
        "--goldfish_zip",
        "$(rlocationpath @local//goldfish:release)",
        "--image_extract_dir",
        "$(rlocationpath @local//image:BUILD.bazel)",
        "--emulator_access_json",
        "$(rlocationpath @goldfish//emulator/libs/grpc_security:unsecure-emulator-access)",
    ]
    ret_data = data + [
        "@goldfish//emulator/libs/grpc_security:unsecure-emulator-access",
        "@local//goldfish:release",
        "@local//image:BUILD.bazel",
        "@local//image:all_files",
    ] + select_by_os_and_api(
        linux_fn = lambda api: [
            "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "x86_64"),
            "@%s//:all_files" % sysimg_repo_for_api(api, "x86_64"),
        ],
        macos_fn = lambda api: [
            "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "arm64-v8a"),
            "@%s//:all_files" % sysimg_repo_for_api(api, "arm64-v8a"),
        ],
        api_levels = SYSIMG_API_LEVELS,
    )
    return ret_args, ret_data

def ets_boot_emulator(name, config, args = [], data = [], tags = [], api_level = None):
    """Create bazel targets run boot an emulator and run ETS.

    Includes a normal and local override version of the target.

    Args:
        name: The base name of the bazel targets.
        config: The config to use for the ETS.
        args: Additional arguments to pass to the bazel targets.
        data: Additional data to pass to the bazel targets.
        tags: Additional tags to pass to the bazel targets.
        api_level: Optional fixed API level (see SYSIMG_API_LEVELS). When None, responds to `--define api_level=<N>`.
    """

    # Normal version which starts an emulator.
    normal_args, normal_data = _boot_normal_config(args, data, api_level = api_level)
    _ets_sequence(
        name = name,
        config = config,
        args = normal_args,
        data = normal_data,
        tags = tags + [
            "manual",
            "requires-network",
        ],
    )

    if api_level == None:
        # Version which starts an emulator using local overrides (goldfish/img).
        local_args, local_data = _boot_local_config(args, data)
        _ets_sequence(
            name = "local_" + name,
            config = config,
            args = local_args,
            data = local_data,
            tags = tags + [
                "manual",
                "requires-network",
            ],
        )

def ets_external_emulator(name, config, args = [], data = [], tags = []):
    """Runs ETS.

    Args:
        name: The base name of the bazel targets.
        config: The config to use for the ETS.
        args: Additional arguments to pass to the bazel targets.
        data: Additional data to pass to the bazel targets.
        tags: Additional tags to pass to the bazel targets.
    """
    _ets_sequence(
        name = name,
        config = config,
        args = args,
        data = data,
        tags = tags + [
            # Bazel normally runs in a sandbox with a different user id. Local mode will run it as
            # the current user, enabling easier access to the emulator.
            "local",
            "manual",
            "requires-network",
        ],
    )

def ets_plan(name, plan, args = [], data = [], tags = [], generate_api_targets = True):
    """Runs a normal ETS plan with normal/local/external variants.

    Args:
        name: The base name of the bazel targets.
        plan: The ETS plan to run.
        args: Additional arguments to pass to the bazel targets.
        data: Additional data to pass to the bazel targets.
        tags: Additional tags to pass to the bazel targets.
        generate_api_targets: If True, also generates `<name>_api_<N>` targets for each N in SYSIMG_API_LEVELS.
    """
    vulkan_apps = [
        "gears",
        "gltf-viewer",
        "hellovk",
        "qr-generator",
        "triangle",
        "vulkan_samples",
        "vulkancapsviewer",
    ]
    vulkan_args = []
    vulkan_data = []
    for app in vulkan_apps:
        flag_name = app.replace("-", "_") + "_extract_dir"
        vulkan_args.extend([
            "--" + flag_name,
            "$(rlocationpath @" + app + "//:BUILD.bazel)",
        ])
        vulkan_data.extend([
            "@" + app + "//:BUILD.bazel",
            "@" + app + "//:all_files",
        ])
    plan_args = [
        "--ets_plan",
        plan,
        "--memtest_vulkan_dir",
        "$(rlocationpath @memtest_vulkan//:BUILD.bazel)",
        "--angle_traces_dir",
        "$(rlocationpath @angle_traces//:BUILD.bazel)",
    ] + vulkan_args + args
    plan_data = data + vulkan_data + [
        "@memtest_vulkan//:BUILD.bazel",
        "@memtest_vulkan//:all_files",
        "@angle_traces//:BUILD.bazel",
        "@angle_traces//:all_files",
    ]
    ets_boot_emulator(
        name = name,
        args = plan_args,
        config = "//ets:android_ets_cfg.py",
        data = plan_data,
        tags = tags,
    )
    ets_external_emulator(
        name = "external_" + name,
        args = plan_args,
        config = "//ets:external_ets_cfg.py",
        data = plan_data,
        tags = tags,
    )
    if generate_api_targets:
        for api in SYSIMG_API_LEVELS:
            ets_boot_emulator(
                name = "%s_api_%d" % (name, api),
                args = plan_args,
                config = "//ets:android_ets_cfg.py",
                data = plan_data,
                tags = tags,
                api_level = api,
            )

def _ets_device_module_config_impl(ctx):
    config = """
<configuration description="{}">
    <target_preparer class="com.android.tradefed.targetprep.suite.SuiteApkInstaller">
        <option name="cleanup-apks" value="true" />
    """.format(ctx.attr.description)

    for apk in ctx.attr.apks:
        config += """<option name="test-file-name" value="{}" />""".format(apk)

    config += """
    </target_preparer>

    <test class="com.android.tradefed.testtype.AndroidJUnitTest" >
        <option name="package" value="{}" />
    </test>
    """.format(ctx.attr.package)
    if ctx.attr.pull_files:
        config += """
    <metrics_collector class="com.android.tradefed.device.metric.FilePullerLogCollector">
        <option name="directory-keys" value="/storage/emulated/0/googletest/test_outputfiles" />
        <option name="collect-on-run-ended-only" value="true" />
    </metrics_collector>
    """
    config += "</configuration>"

    ctx.actions.write(
        output = ctx.outputs.output_file,
        content = config,
    )

_ets_device_module_config = rule(
    implementation = _ets_device_module_config_impl,
    attrs = {
        "apks": attr.string_list(mandatory = True),
        "package": attr.string(mandatory = True),
        "description": attr.string(mandatory = True),
        "pull_files": attr.bool(default = False),
        "output_file": attr.output(mandatory = True),
    },
)

def _ets_device_manifest_impl(ctx):
    manifest = """<?xml version="1.0" encoding="utf-8"?>

<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="{}" >


    <application android:usesCleartextTraffic="true">>
       <uses-library android:name="android.test.runner"/>
       {}
    </application>
    <uses-permission android:name="android.permission.INTERNET" />

    <instrumentation android:name="androidx.test.runner.AndroidJUnitRunner"
         android:targetPackage="{}"
         android:label="{}">
    </instrumentation>
    {}
</manifest>
  """
    ctx.actions.write(
        output = ctx.outputs.output_file,
        content = manifest.format(ctx.attr.package, ctx.attr.app_extra, ctx.attr.package, ctx.attr.label, ctx.attr.extra),
    )

_ets_device_manifest = rule(
    implementation = _ets_device_manifest_impl,
    attrs = {
        "app_extra": attr.string(mandatory = True),
        "extra": attr.string(mandatory = True),
        "label": attr.string(mandatory = True),
        "package": attr.string(mandatory = True),
        "output_file": attr.output(mandatory = True),
    },
)

def ets_device_test(
        name,
        srcs,
        package,
        description = "",
        manifest_file = None,
        manifest_app_extra = "",
        manifest_extra = "",
        extra_apks = None,
        pull_files = False,
        assets = None,
        assets_dir = None,
        **kwargs):
    """Creates an ETS Device Test.

    This will do the following:
    - Create a tradefed config file <name>.config
    - Create an android manifest.
    - Create an android_binary target for the test.

    Args:
        name: The name of the bazel targets.
        srcs: The source files for the test.
        package: The package name of the test.
        description: The description of the test.
        manifest_file: If specified, use this manifest file instead of generating one.
        manifest_app_extra: Extra context to put in the application tag of the manifest.
        manifest_extra: Extra context to put in the manifest tag of the manifest.
        extra_apks: Optional list of extra apks to install for the test.
        pull_files: If true, pull all test output files from the device.
        assets: Optional list of asset files to package into the android_binary.
        assets_dir: Optional directory prefix stripped from assets in the android_binary.
        **kwargs: Additional arguments to pass to the kt_android_library target.
    """
    kt_android_library(
        name = name + "_lib",
        testonly = 1,
        srcs = srcs,
        **kwargs
    )
    apks = [name + ".apk"]
    if extra_apks:
        apks.extend(extra_apks)
    _ets_device_module_config(
        name = name + "_config",
        package = package,
        description = description,
        apks = apks,
        pull_files = pull_files,
        output_file = name + ".config",
    )
    if manifest_file == None:
        _ets_device_manifest(
            name = name + "_manifest",
            package = package,
            label = description,
            app_extra = manifest_app_extra,
            extra = manifest_extra,
            output_file = name + "Manifest.xml",
        )
        manifest_file = ":" + name + "_manifest"
    android_binary(
        name = name,
        testonly = 1,
        assets = assets,
        assets_dir = assets_dir,
        custom_package = package,
        manifest = manifest_file,
        manifest_values = {
            "minSdkVersion": "24",
            "targetSdkVersion": "36",
        },
        deps = [":" + name + "_lib"],
    )

def _ets_host_module_config_impl(ctx):
    config = """
<configuration description="{}">
""".format(ctx.attr.description)
    if ctx.attr.apks:
        config += """  <target_preparer class="com.android.tradefed.targetprep.suite.SuiteApkInstaller">
    <option name="cleanup-apks" value="true" />
"""
        for apk in ctx.attr.apks:
            config += """    <option name="test-file-name" value="{}" />\n""".format(apk)
        config += """  </target_preparer>
"""
    config += """  <test class="com.android.tradefed.testtype.HostTest">
    <option name="class" value="{}" />
  </test>
</configuration>
  """.format(ctx.attr.class_name)
    ctx.actions.write(
        output = ctx.outputs.output_file,
        content = config,
    )

_ets_host_module_config = rule(
    implementation = _ets_host_module_config_impl,
    attrs = {
        "apks": attr.string_list(default = []),
        "class_name": attr.string(mandatory = True),
        "description": attr.string(mandatory = True),
        "output_file": attr.output(mandatory = True),
    },
)

def ets_host_test(name, srcs, class_name, description = "", extra_apks = None, **kwargs):
    """Creates an ETS Host Test.

    This will do the following:
    - Create a tradefed config file <name>.config
    - Create a kt_jvm_test target for the test using **kwargs.

    Args:
        name: The name of the bazel targets.
        srcs: The source files for the test.
        class_name: The class name of the test.
        description: The description of the test.
        extra_apks: Optional list of apks to install on the device for the test.
        **kwargs: Additional arguments to pass to the kt_jvm_test target.
    """

    # The Tradefed module is named after the test class, not after srcs[0]: srcs may list helper
    # sources (e.g. RenderingUiTestBase.kt) before the test class.
    output_file = class_name.rsplit(".", 1)[-1] + ".config"
    _ets_host_module_config(
        name = name + "_config",
        apks = extra_apks or [],
        class_name = class_name,
        description = description,
        output_file = output_file,
    )
    kt_jvm_test(
        name = name,
        srcs = srcs,
        visibility = [
            "//ets/foldable:__pkg__",
            "//ets/java/com/android/tools/e2etests:__pkg__",
            "//ets/resizable:__pkg__",
            "//ets/snapshot:__pkg__",
            "//ets/ui:__pkg__",
        ],
        **kwargs
    )

def ets_pkg(name, srcs):
    """Creates a filegroup for ETS tests.

    Args:
        name: The name of the bazel targets.
        srcs: The source files for the test.
    """
    native.filegroup(
        name = name,
        srcs = srcs,
        visibility = ["//ets:__pkg__"],
        testonly = True,
    )
