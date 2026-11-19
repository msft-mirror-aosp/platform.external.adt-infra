"""Module extension providing test and SUT artifacts via @hub."""

load("@bazel_tools//tools/build_defs/repo:local.bzl", "new_local_repository")
load("@goldfish_build//rules:local_archive.bzl", "local_archive")
load("@goldfish_build//rules:overlay_repository.bzl", "overlay_repository")

_LOCAL_DIR_BUILD = """package(default_visibility = ["//visibility:public"])

filegroup(
    name = "all_files",
    srcs = glob(["**/*"]),
)
"""

_ALIAS_DIR_BUILD = """package(default_visibility = ["//visibility:public"])

alias(
    name = "BUILD.bazel",
    actual = "{label}:BUILD.bazel",
)

alias(
    name = "all_files",
    actual = "{label}:all_files",
)
"""

_GOLDFISH_BUILD = """package(default_visibility = ["//visibility:public"])

alias(
    name = "release",
    actual = "{label}",
)
"""

def _get_local_zip(module_ctx, base_path, name):
    dir_path = base_path.get_child(name)
    if not dir_path.exists:
        module_ctx.watch(dir_path)
        return None
    zips = [p for p in dir_path.readdir() if p.basename.endswith(".zip")]
    if len(zips) > 1:
        fail("Multiple zip files found in {} directory!".format(name))
    elif len(zips) == 1:
        return zips[0]
    return None

def _artifacts_impl(module_ctx):
    """Creates @hub repo pointing to local override archives or defaults."""
    goldfish_label = "@goldfish//emulator:release"
    if "linux" in module_ctx.os.name or "windows" in module_ctx.os.name:
        resolved_labels = {
            "cts": "@cts-x86-64//",
            "gts": "@gts//",
            "image": "@android16k-x86_64//",
            "sts": "@sts-x86-64//",
        }
    elif "mac" in module_ctx.os.name:
        resolved_labels = {
            "cts": "@cts-arm64//",
            "gts": "@gts//",
            "image": "@android16k-arm64-v8a//",
            "sts": "@sts-arm64//",
        }
    else:
        fail("Unsupported os name: " + module_ctx.os.name)

    base_path = module_ctx.path(Label("//deps/local:BUILD.bazel")).dirname

    # Iterate over a copy of the keys: Starlark forbids mutating a dict while iterating it.
    for name in list(resolved_labels):
        local_zip = _get_local_zip(module_ctx, base_path, name)
        if local_zip != None:
            repo_name = "local_" + name
            local_archive(
                name = repo_name,
                path = str(local_zip),
                build_file_content = _LOCAL_DIR_BUILD,
            )
            resolved_labels[name] = "@{}//".format(repo_name)

    # The goldfish target is always expected to be a zip file, so it is always aliased.
    if _get_local_zip(module_ctx, base_path, "goldfish") != None:
        goldfish_label = str(Label("//deps/local/goldfish:release"))

    # Build files aliasing BUILD.bazel must be named BUILD to avoid target/file name conflicts.
    overlay_repository(
        name = "hub",
        overlay_contents = {
            "cts/BUILD": _ALIAS_DIR_BUILD.format(label = resolved_labels["cts"]),
            "gts/BUILD": _ALIAS_DIR_BUILD.format(label = resolved_labels["gts"]),
            "image/BUILD": _ALIAS_DIR_BUILD.format(label = resolved_labels["image"]),
            "sts/BUILD": _ALIAS_DIR_BUILD.format(label = resolved_labels["sts"]),
            "goldfish/BUILD": _GOLDFISH_BUILD.format(label = goldfish_label),
        },
        overlay_paths = {
            "tools/emulator": "tools/emulator",
        },
    )
    new_local_repository(
        name = "build_conf",
        path = "tools/emulator/build/bazel",
        build_file_content = "",
    )
    return module_ctx.extension_metadata(reproducible = True)

artifacts = module_extension(
    implementation = _artifacts_impl,
    os_dependent = True,
)
