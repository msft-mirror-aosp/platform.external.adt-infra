"""CTS Verifier test rules and macro definitions."""

load("@rules_pkg//pkg:mappings.bzl", "pkg_files")
load(
    "//sequence:api_level.bzl",
    "cts_verifier_repo_for_api",
    "select_by_os_and_api",
    "sysimg_repo_for_api",
)
load("//sequence:sequence.bzl", "run_sequence")

_KOTLIN_MODULES = [
    "ClockTest",
]

def cts_verifier_tests(name, api_level = None):
    """Creates a set of rules that runs CTS verifier.

    Args:
        name: The base name of the test suite.
        api_level: Optional fixed API level (29..37). When None, responds to `--define api_level=<29..37>`.
    """
    if not native.existing_rule("use_emu_main_dev_linux_x64"):
        native.config_setting(
            name = "use_emu_main_dev_linux_x64",
            values = {"define": "use_emu_main_dev_linux_x64=true"},
        )

    scripts = native.glob(["verifier/run_*.sh"], allow_empty = True)
    if not scripts:
        # Depending on where the macro is called from, the path might need to be adjusted
        scripts = native.glob(["run_*.sh"], allow_empty = True)
        if scripts:
            # If found without 'verifier/' prefix, prepend it for consistent handling
            scripts = ["verifier/" + s for s in scripts]

    if not scripts:
        fail("Could not find any run_*.sh scripts for CTS Verifier")

    test_specs = []
    for script in scripts:
        script_name = script.split("/")[-1]
        subname = script_name.replace("run_", "").replace(".sh", "")
        test_specs.append(
            struct(
                subname = subname,
                script = script_name,
            ),
        )

    tests = []
    for test_spec in test_specs:
        test = name + "." + test_spec.subname
        tests.append(test)
        run_sequence(
            name = test,
            srcs = ["verifier_config.py"],
            main = "verifier_config.py",
            args = [
                "--suite",
                "cts-verifier",
                "--script",
                test_spec.script,
            ] + select({
                ":use_emu_main_dev_linux_x64": [
                    "--goldfish_zip",
                    "$(rlocationpath @emu-main-dev-linux-x64//file)",
                    "--is_prebuilt_emulator",
                ],
                "//conditions:default": [
                    "--goldfish_zip",
                    "$(rlocationpath @goldfish//emulator:release)",
                ],
            }) + select_by_os_and_api(
                linux_fn = lambda api: [
                    "--apk_dir",
                    "$(rlocationpath @%s//:BUILD.bazel)" % cts_verifier_repo_for_api(api, "x86_64"),
                    "--build_tools_extract_dir",
                    "$(rlocationpath @build-tools-linux//:BUILD.bazel)",
                    "--image_extract_dir",
                    "$(rlocationpath @%s//:BUILD.bazel)" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                    "--platform_tools_extract_dir",
                    "$(rlocationpath @platform-tools-linux//:BUILD.bazel)",
                ],
                macos_fn = lambda api: [
                    "--apk_dir",
                    "$(rlocationpath @%s//:BUILD.bazel)" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                    "--build_tools_extract_dir",
                    "$(rlocationpath @build-tools-mac//:BUILD.bazel)",
                    "--image_extract_dir",
                    "$(rlocationpath @%s//:BUILD.bazel)" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                    "--platform_tools_extract_dir",
                    "$(rlocationpath @platform-tools-mac//:BUILD.bazel)",
                ],
                api_level = api_level,
            ),
            data = select({
                ":use_emu_main_dev_linux_x64": [
                    "@emu-main-dev-linux-x64//file",
                ],
                "//conditions:default": [
                    "@goldfish//emulator:release",
                ],
            }) + native.glob(["verifier/*.py", "verifier/*.sh", "verifier/automation_dev/*.py"], allow_empty = True) + select_by_os_and_api(
                linux_fn = lambda api: [
                    "@%s//:BUILD.bazel" % cts_verifier_repo_for_api(api, "x86_64"),
                    "@%s//:all_files" % cts_verifier_repo_for_api(api, "x86_64"),
                    "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                    "@%s//:all_files" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                    "@build-tools-linux//:BUILD.bazel",
                    "@build-tools-linux//:all_files",
                    "@platform-tools-linux//:BUILD.bazel",
                    "@platform-tools-linux//:all_files",
                ],
                macos_fn = lambda api: [
                    "@%s//:BUILD.bazel" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                    "@%s//:all_files" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                    "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                    "@%s//:all_files" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                    "@build-tools-mac//:BUILD.bazel",
                    "@build-tools-mac//:all_files",
                    "@platform-tools-mac//:BUILD.bazel",
                    "@platform-tools-mac//:all_files",
                ],
                api_level = api_level,
            ),
            exec_properties = {
                "dockerNetwork": "standard",
            },
            size = "enormous",
            tags = [
                "manual",
                "requires-network",
            ],
            deps = [
                "//sequence:agent_common",
                "//sequence:config",
                "//sequence/agent:agents",
                "@test_seq//test_seq/proto:test_sequencer_pb2",
                "@rules_python//python/runfiles",
            ],
        )

    native.test_suite(
        name = name,
        tests = tests,
        tags = ["manual"],
    )

def cts_verifier_mesh_tests(name, scripts = None, api_level = None):
    """Creates a set of rules that runs CTS verifier multi-device mesh tests.

    Args:
        name: The base name of the test suite.
        scripts: Optional explicit list of run_*.sh scripts. If omitted, globs verifier/run_bluetooth_*.sh.
        api_level: Optional fixed API level (29..37). When None, responds to `--define api_level=<29..37>`.
    """
    if not native.existing_rule("use_emu_main_dev_linux_x64"):
        native.config_setting(
            name = "use_emu_main_dev_linux_x64",
            values = {"define": "use_emu_main_dev_linux_x64=true"},
        )

    if scripts == None:
        scripts = native.glob(["verifier/run_bluetooth_*.sh", "verifier/run_*mesh*.sh"], allow_empty = True)
        if not scripts:
            scripts = native.glob(["run_bluetooth_*.sh", "run_*mesh*.sh"], allow_empty = True)
            if scripts:
                scripts = ["verifier/" + s for s in scripts]

    if not scripts:
        fail("Could not find any multi-device run_*.sh scripts for CTS Verifier mesh tests")

    test_specs = []
    for script in scripts:
        script_name = script.split("/")[-1]
        subname = script_name.replace("run_", "").replace(".sh", "")
        test_specs.append(
            struct(
                subname = subname,
                script = script_name,
            ),
        )

    tests = []
    for test_spec in test_specs:
        test = name + "." + test_spec.subname
        tests.append(test)
        run_sequence(
            name = test,
            srcs = ["verifier_config.py"],
            main = "verifier_config.py",
            args = [
                "--suite",
                "cts-verifier",
                "--multi_device",
                "--script",
                test_spec.script,
            ] + select({
                ":use_emu_main_dev_linux_x64": [
                    "--goldfish_zip",
                    "$(rlocationpath @emu-main-dev-linux-x64//file)",
                    "--is_prebuilt_emulator",
                ],
                "//conditions:default": [
                    "--goldfish_zip",
                    "$(rlocationpath @goldfish//emulator:release)",
                ],
            }) + select_by_os_and_api(
                linux_fn = lambda api: [
                    "--apk_dir",
                    "$(rlocationpath @%s//:BUILD.bazel)" % cts_verifier_repo_for_api(api, "x86_64"),
                    "--build_tools_extract_dir",
                    "$(rlocationpath @build-tools-linux//:BUILD.bazel)",
                    "--image_extract_dir",
                    "$(rlocationpath @%s//:BUILD.bazel)" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                    "--platform_tools_extract_dir",
                    "$(rlocationpath @platform-tools-linux//:BUILD.bazel)",
                ],
                macos_fn = lambda api: [
                    "--apk_dir",
                    "$(rlocationpath @%s//:BUILD.bazel)" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                    "--build_tools_extract_dir",
                    "$(rlocationpath @build-tools-mac//:BUILD.bazel)",
                    "--image_extract_dir",
                    "$(rlocationpath @%s//:BUILD.bazel)" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                    "--platform_tools_extract_dir",
                    "$(rlocationpath @platform-tools-mac//:BUILD.bazel)",
                ],
                api_level = api_level,
            ),
            data = select({
                ":use_emu_main_dev_linux_x64": [
                    "@emu-main-dev-linux-x64//file",
                ],
                "//conditions:default": [
                    "@goldfish//emulator:release",
                ],
            }) + native.glob(["verifier/*.py", "verifier/*.sh", "verifier/automation_dev/*.py"], allow_empty = True) + select_by_os_and_api(
                linux_fn = lambda api: [
                    "@%s//:BUILD.bazel" % cts_verifier_repo_for_api(api, "x86_64"),
                    "@%s//:all_files" % cts_verifier_repo_for_api(api, "x86_64"),
                    "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                    "@%s//:all_files" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                    "@build-tools-linux//:BUILD.bazel",
                    "@build-tools-linux//:all_files",
                    "@platform-tools-linux//:BUILD.bazel",
                    "@platform-tools-linux//:all_files",
                ],
                macos_fn = lambda api: [
                    "@%s//:BUILD.bazel" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                    "@%s//:all_files" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                    "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                    "@%s//:all_files" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                    "@build-tools-mac//:BUILD.bazel",
                    "@build-tools-mac//:all_files",
                    "@platform-tools-mac//:BUILD.bazel",
                    "@platform-tools-mac//:all_files",
                ],
                api_level = api_level,
            ),
            exec_properties = {
                "dockerNetwork": "standard",
            },
            size = "enormous",
            tags = [
                "manual",
                "requires-network",
                "multi-device",
            ],
            deps = [
                "//sequence:agent_common",
                "//sequence:config",
                "@test_seq//test_seq/proto:test_sequencer_pb2",
                "@rules_python//python/runfiles",
            ],
        )

    native.test_suite(
        name = name,
        tests = tests,
        tags = ["manual", "multi-device"],
    )

def _ets_verifier_config_impl(ctx):
    config = """
<configuration description="A basic Tradefed test configuration">

  <test class="com.android.tools.testlib.tradefed.ScriptTestRunner">
    <option name="script_args" value="{}" />
  </test>
</configuration>
  """

    ctx.actions.write(
        output = ctx.outputs.output_file,
        content = config.format(ctx.attr.script_path),
    )

_ets_verifier_config = rule(
    implementation = _ets_verifier_config_impl,
    attrs = {
        "script_path": attr.string(mandatory = True),
        "output_file": attr.output(mandatory = True),
    },
)

def ets_verifier(name, api_level = None):
    """Creates a set of rules to generate ETS verifier configs.

    This will create one .config file for each run_*.sh script in the verifier/
    directory, a test rule to run each config, and a test suite to run all
    tests.

    Args:
        name: The name of the overall test suite rule.
        api_level: Optional fixed API level (29..37). When None, responds to `--define api_level=<29..37>`.
    """
    if not native.existing_rule("use_emu_main_dev_linux_x64"):
        native.config_setting(
            name = "use_emu_main_dev_linux_x64",
            values = {"define": "use_emu_main_dev_linux_x64=true"},
        )

    config_rules = []
    test_rules = []
    generate_configs = not native.existing_rule("verifier_ets_configs")
    for script in native.glob(["verifier/run_*.sh"]):
        script_name = script.split("/")[-1]
        base_name = script_name.replace("run_", "").replace(".sh", "")

        if generate_configs:
            _ets_verifier_config(
                name = base_name + "_gen_config",
                script_path = "testcases/" + script_name,
                output_file = base_name + ".config",
            )
            config_rules.append(base_name + ".config")

        test_rules.append(
            ets_verifier_test(
                name = name,
                module = base_name,
                api_level = api_level,
            ),
        )

    for module in _KOTLIN_MODULES:
        test_rules.append(
            ets_verifier_test(
                name = name,
                module = module,
                api_level = api_level,
            ),
        )

    if generate_configs:
        pkg_files(
            name = "verifier_ets_configs",
            srcs = config_rules,
        )
    native.test_suite(
        name = name,
        tests = test_rules,
        tags = ["manual"],
    )

def ets_verifier_test(name, module, api_level = None):
    """Creates a single ETS verifier test target.

    Args:
        name: The base name of the test suite.
        module: The verifier test module name.
        api_level: Optional fixed API level (29..37). When None, responds to `--define api_level=<29..37>`.
    """
    test_name = name + "." + module
    run_sequence(
        name = test_name,
        srcs = ["ets_verifier_config.py"],
        main = "ets_verifier_config.py",
        args = [
            "--module",
            module,
            "--tradefed_zip",
            "$(rlocationpath :android_ets_verifier_zip)",
            "--emulator_access_json",
            "$(rlocationpath @goldfish//emulator/libs/grpc_security:unsecure-emulator-access)",
        ] + select({
            ":use_emu_main_dev_linux_x64": [
                "--goldfish_zip",
                "$(rlocationpath @emu-main-dev-linux-x64//file)",
                "--is_prebuilt_emulator",
            ],
            "//conditions:default": [
                "--goldfish_zip",
                "$(rlocationpath @goldfish//emulator:release)",
            ],
        }) + select_by_os_and_api(
            linux_fn = lambda api: [
                "--abi",
                "x86_64",
                "--cts_verifier_extract_dir",
                "$(rlocationpath @%s//:BUILD.bazel)" % cts_verifier_repo_for_api(api, "x86_64"),
                "--build_tools_extract_dir",
                "$(rlocationpath @build-tools-linux//:BUILD.bazel)",
                "--image_extract_dir",
                "$(rlocationpath @%s//:BUILD.bazel)" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                "--platform_tools_extract_dir",
                "$(rlocationpath @platform-tools-linux//:BUILD.bazel)",
            ],
            macos_fn = lambda api: [
                "--abi",
                "arm64-v8a",
                "--cts_verifier_extract_dir",
                "$(rlocationpath @%s//:BUILD.bazel)" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                "--build_tools_extract_dir",
                "$(rlocationpath @build-tools-mac//:BUILD.bazel)",
                "--image_extract_dir",
                "$(rlocationpath @%s//:BUILD.bazel)" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                "--platform_tools_extract_dir",
                "$(rlocationpath @platform-tools-mac//:BUILD.bazel)",
            ],
            api_level = api_level,
        ),
        data = [
            ":android_ets_verifier_zip",
            "@goldfish//emulator/libs/grpc_security:unsecure-emulator-access",
        ] + select({
            ":use_emu_main_dev_linux_x64": [
                "@emu-main-dev-linux-x64//file",
            ],
            "//conditions:default": [
                "@goldfish//emulator:release",
            ],
        }) + select_by_os_and_api(
            linux_fn = lambda api: [
                "@%s//:BUILD.bazel" % cts_verifier_repo_for_api(api, "x86_64"),
                "@%s//:all_files" % cts_verifier_repo_for_api(api, "x86_64"),
                "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                "@%s//:all_files" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                "@build-tools-linux//:BUILD.bazel",
                "@build-tools-linux//:all_files",
                "@platform-tools-linux//:BUILD.bazel",
                "@platform-tools-linux//:all_files",
            ],
            macos_fn = lambda api: [
                "@%s//:BUILD.bazel" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                "@%s//:all_files" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                "@%s//:all_files" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                "@build-tools-mac//:BUILD.bazel",
                "@build-tools-mac//:all_files",
                "@platform-tools-mac//:BUILD.bazel",
                "@platform-tools-mac//:all_files",
            ],
            api_level = api_level,
        ),
        exec_properties = {
            "dockerNetwork": "standard",
        },
        size = "enormous",
        tags = [
            "manual",
            "requires-network",
        ],
        deps = [
            "//sequence:agent_common",
            "//sequence:config",
            "//sequence/agent:agents",
            "@test_seq//test_seq/proto:test_sequencer_pb2",
            "@rules_python//python/runfiles",
        ],
    )
    return test_name

def cts_verifier_automation_dev_tests(name = "cts-verifier-automation-dev", api_level = None):
    """Creates a set of rules that runs CTS verifier in automation development mode.

    Args:
        name: The target name for the automation dev target.
        api_level: Optional fixed API level (29..37). When None, responds to `--define api_level=<29..37>`.
    """
    if not native.existing_rule("use_emu_main_dev_linux_x64"):
        native.config_setting(
            name = "use_emu_main_dev_linux_x64",
            values = {"define": "use_emu_main_dev_linux_x64=true"},
        )

    # Top-level standalone target for test collection and interactive development without requiring any run_*.sh script
    run_sequence(
        name = name,
        srcs = ["verifier_config.py"],
        main = "verifier_config.py",
        args = [
            "--suite",
            "cts-verifier",
            "--dev_mode",
            "--window",
        ] + select({
            ":use_emu_main_dev_linux_x64": [
                "--goldfish_zip",
                "$(rlocationpath @emu-main-dev-linux-x64//file)",
                "--is_prebuilt_emulator",
            ],
            "//conditions:default": [
                "--goldfish_zip",
                "$(rlocationpath @goldfish//emulator:release)",
            ],
        }) + select_by_os_and_api(
            linux_fn = lambda api: [
                "--apk_dir",
                "$(rlocationpath @%s//:BUILD.bazel)" % cts_verifier_repo_for_api(api, "x86_64"),
                "--build_tools_extract_dir",
                "$(rlocationpath @build-tools-linux//:BUILD.bazel)",
                "--image_extract_dir",
                "$(rlocationpath @%s//:BUILD.bazel)" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                "--platform_tools_extract_dir",
                "$(rlocationpath @platform-tools-linux//:BUILD.bazel)",
            ],
            macos_fn = lambda api: [
                "--apk_dir",
                "$(rlocationpath @%s//:BUILD.bazel)" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                "--build_tools_extract_dir",
                "$(rlocationpath @build-tools-mac//:BUILD.bazel)",
                "--image_extract_dir",
                "$(rlocationpath @%s//:BUILD.bazel)" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                "--platform_tools_extract_dir",
                "$(rlocationpath @platform-tools-mac//:BUILD.bazel)",
            ],
            api_level = api_level,
        ),
        data = select({
            ":use_emu_main_dev_linux_x64": [
                "@emu-main-dev-linux-x64//file",
            ],
            "//conditions:default": [
                "@goldfish//emulator:release",
            ],
        }) + native.glob(["verifier/*.py", "verifier/*.sh", "verifier/automation_dev/*.py"], allow_empty = True) + select_by_os_and_api(
            linux_fn = lambda api: [
                "@%s//:BUILD.bazel" % cts_verifier_repo_for_api(api, "x86_64"),
                "@%s//:all_files" % cts_verifier_repo_for_api(api, "x86_64"),
                "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                "@%s//:all_files" % sysimg_repo_for_api(api, "x86_64", prefer_user = True),
                "@build-tools-linux//:BUILD.bazel",
                "@build-tools-linux//:all_files",
                "@platform-tools-linux//:BUILD.bazel",
                "@platform-tools-linux//:all_files",
            ],
            macos_fn = lambda api: [
                "@%s//:BUILD.bazel" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                "@%s//:all_files" % cts_verifier_repo_for_api(api, "arm64-v8a"),
                "@%s//:BUILD.bazel" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                "@%s//:all_files" % sysimg_repo_for_api(api, "arm64-v8a", prefer_user = True),
                "@build-tools-mac//:BUILD.bazel",
                "@build-tools-mac//:all_files",
                "@platform-tools-mac//:BUILD.bazel",
                "@platform-tools-mac//:all_files",
            ],
            api_level = api_level,
        ),
        exec_properties = {
            "dockerNetwork": "standard",
        },
        size = "enormous",
        tags = [
            "manual",
            "requires-network",
        ],
        deps = [
            "//sequence:agent_common",
            "//sequence:config",
            "@test_seq//test_seq/proto:test_sequencer_pb2",
            "@rules_python//python/runfiles",
        ],
    )
