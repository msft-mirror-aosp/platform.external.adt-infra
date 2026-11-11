#!/usr/bin/env python3
"""Checks out memtest_vulkan, applies Android patch, builds binaries, and packages memtest_vulkan.zip."""

import argparse
from datetime import date
import hashlib
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import zipfile

SCRIPT_DIR = Path(__file__).resolve().parent
DEFAULT_PATCH = SCRIPT_DIR / "android.patch"
MEMTEST_VULKAN_REPO_URL = "https://github.com/GpuZelenograd/memtest_vulkan.git"
PINNED_COMMIT = "fd9ff59cde85cf11e25263e3f32d7adae0ba5e3b"
GCS_BUCKET_PREFIX = "gs://emu-next-bazel/apps/memtest_vulkan"

TARGETS: dict[str, tuple[str, str]] = {
    "arm64-v8a": ("aarch64-linux-android", "aarch64-linux-android29-clang"),
    "x86_64": ("x86_64-linux-android", "x86_64-linux-android29-clang"),
}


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
            "pass --work-dir <dir> (or set $MEMTEST_VULKAN_WORK_DIR)."
        )


def _parse_version_tuple(version_str: str) -> tuple[int, ...]:
    parts = []
    for part in version_str.split("."):
        digits = "".join(ch for ch in part if ch.isdigit())
        parts.append(int(digits) if digits else 0)
    return tuple(parts)


def find_ndk_dir(explicit_ndk: str | None) -> Path:
    candidates: list[Path] = []
    if explicit_ndk:
        ndk_path = Path(os.path.expanduser(explicit_ndk)).resolve()
        if not ndk_path.is_dir():
            raise FileNotFoundError(f"NDK directory not found: {ndk_path}")
        return ndk_path

    for env_var in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"):
        val = os.environ.get(env_var)
        if val:
            p = Path(os.path.expanduser(val)).resolve()
            if p.is_dir():
                return p

    sdk_roots: list[Path] = []
    for env_var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_var)
        if val:
            sdk_roots.append(Path(os.path.expanduser(val)).resolve())
    sdk_roots.append((Path.home() / "Android" / "Sdk").resolve())
    sdk_roots.append((Path.home() / "Library" / "Android" / "sdk").resolve())

    for sdk in sdk_roots:
        ndk_parent = sdk / "ndk"
        if ndk_parent.is_dir():
            for child in ndk_parent.iterdir():
                if child.is_dir():
                    candidates.append(child)
        ndk_bundle = sdk / "ndk-bundle"
        if ndk_bundle.is_dir():
            candidates.append(ndk_bundle)

    if not candidates:
        raise RuntimeError(
            "Android NDK not found. Pass --ndk-dir <dir> or set $ANDROID_NDK_HOME / $ANDROID_HOME."
        )
    candidates.sort(key=lambda p: _parse_version_tuple(p.name))
    return candidates[-1]


def find_ndk_toolchain_bin(ndk_dir: Path) -> Path:
    prebuilt_root = ndk_dir / "toolchains" / "llvm" / "prebuilt"
    if not prebuilt_root.is_dir():
        raise FileNotFoundError(f"Missing LLVM prebuilt toolchain under {ndk_dir}")

    system = platform.system().lower()
    preferred_prefixes = {
        "linux": ("linux-x86_64",),
        "darwin": ("darwin-x86_64", "darwin-aarch64"),
    }.get(system, ())

    for name in preferred_prefixes:
        bin_dir = prebuilt_root / name / "bin"
        if bin_dir.is_dir():
            return bin_dir

    for child in sorted(prebuilt_root.iterdir()):
        bin_dir = child / "bin"
        if bin_dir.is_dir():
            return bin_dir

    raise FileNotFoundError(f"No host LLVM bin directory found under {prebuilt_root}")


def run_cmd(cmd: list[str], cwd: str | Path, env: dict[str, str]) -> None:
    print(f"[prepare] Running in {cwd}: {' '.join(cmd)}", flush=True)
    subprocess.run(cmd, cwd=str(cwd), env=env, check=True)


def build_env(
    ndk_dir: Path, abis: list[str], require_build_tools: bool
) -> dict[str, str]:
    env = os.environ.copy()
    cargo_bin = Path.home() / ".cargo" / "bin"
    if cargo_bin.is_dir():
        path_parts = env.get("PATH", "").split(os.pathsep)
        if str(cargo_bin) not in path_parts:
            env["PATH"] = str(cargo_bin) + os.pathsep + env.get("PATH", "")

    required = ["git"]
    if require_build_tools:
        required.append("cargo")
    missing = [
        tool for tool in required if shutil.which(tool, path=env.get("PATH")) is None
    ]
    if missing:
        raise RuntimeError(
            f"Required tool(s) not found on PATH: {', '.join(missing)}. "
            "Install Rust (rustup/cargo) and git."
        )

    if require_build_tools:
        toolchain_bin = find_ndk_toolchain_bin(ndk_dir)
        for abi in abis:
            rust_target, clang_name = TARGETS[abi]
            linker = toolchain_bin / clang_name
            if not linker.is_file():
                raise FileNotFoundError(
                    f"Missing NDK clang linker for {abi}: {linker} "
                    "(requires NDK with API 29+ LLVM toolchain)."
                )
            env_key_base = f"CARGO_TARGET_{rust_target.upper().replace('-', '_')}"
            env[f"{env_key_base}_LINKER"] = str(linker)
            # Align ELF LOAD segments to 16 KiB so binaries run on both 4K and 16K kernels.
            existing_flags = env.get(f"{env_key_base}_RUSTFLAGS", "").strip()
            page_flag = "-Clink-arg=-Wl,-z,max-page-size=16384"
            env[f"{env_key_base}_RUSTFLAGS"] = (
                f"{existing_flags} {page_flag}".strip()
                if page_flag not in existing_flags
                else existing_flags
            )
    return env


def ensure_rust_targets(abis: list[str], env: dict[str, str]) -> None:
    rustup = shutil.which("rustup", path=env.get("PATH"))
    if rustup is None:
        return
    installed_out = subprocess.run(
        [rustup, "target", "list", "--installed"],
        env=env,
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    installed = {line.strip() for line in installed_out.splitlines() if line.strip()}
    missing = [TARGETS[abi][0] for abi in abis if TARGETS[abi][0] not in installed]
    if missing:
        run_cmd([rustup, "target", "add", *missing], cwd=Path.cwd(), env=env)


def checkout_and_patch(
    src_dir: Path,
    repo_url: str,
    commit: str,
    patch_file: Path,
    env: dict[str, str],
) -> None:
    if not patch_file.is_file():
        raise FileNotFoundError(f"Missing patch file: {patch_file}")

    src_dir.parent.mkdir(parents=True, exist_ok=True)
    if not (src_dir / ".git").is_dir():
        run_cmd(
            ["git", "clone", repo_url, str(src_dir)],
            cwd=src_dir.parent,
            env=env,
        )

    head = subprocess.run(
        ["git", "rev-parse", "--verify", f"{commit}^{{commit}}"],
        cwd=str(src_dir),
        env=env,
        capture_output=True,
        text=True,
    )
    if head.returncode != 0:
        run_cmd(["git", "fetch", "origin", commit], cwd=src_dir, env=env)

    run_cmd(["git", "reset", "--hard"], cwd=src_dir, env=env)
    run_cmd(["git", "clean", "-fd"], cwd=src_dir, env=env)
    run_cmd(["git", "checkout", "--detach", commit], cwd=src_dir, env=env)
    run_cmd(["git", "apply", str(patch_file)], cwd=src_dir, env=env)


def build_binaries(src_dir: Path, abis: list[str], env: dict[str, str]) -> None:
    ensure_rust_targets(abis, env)
    for abi in abis:
        rust_target, _ = TARGETS[abi]
        run_cmd(
            ["cargo", "build", "--release", "--target", rust_target],
            cwd=src_dir,
            env=env,
        )


def sha256_of_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def populate_and_package(
    src_dir: Path,
    prebuilts_dir: Path,
    output_zip: Path,
    abis: list[str],
) -> None:
    sources: list[tuple[Path, str]] = []
    for abi in abis:
        rust_target, _ = TARGETS[abi]
        bin_path = src_dir / "target" / rust_target / "release" / "memtest_vulkan"
        sources.append((bin_path, f"{abi}/memtest_vulkan"))

    missing = [str(src) for src, _ in sources if not src.is_file()]
    if missing:
        raise FileNotFoundError(
            "Missing compiled memtest_vulkan binaries:\n  " + "\n  ".join(missing)
        )

    if prebuilts_dir.is_dir():
        shutil.rmtree(prebuilts_dir)
    prebuilts_dir.mkdir(parents=True, exist_ok=True)

    entries: list[tuple[Path, str]] = []
    for src, rel_dst in sorted(sources, key=lambda item: item[1]):
        dst = prebuilts_dir / rel_dst
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
        dst.chmod(0o755)
        print(f"[prepare] Copied {src} -> {dst}", flush=True)
        entries.append((dst, rel_dst))

    output_zip.parent.mkdir(parents=True, exist_ok=True)
    tmp_zip = output_zip.with_suffix(output_zip.suffix + ".tmp")
    if tmp_zip.exists():
        tmp_zip.unlink()

    with zipfile.ZipFile(
        tmp_zip, mode="w", compression=zipfile.ZIP_DEFLATED, compresslevel=6
    ) as zf:
        for src, arcname in entries:
            info = zipfile.ZipInfo(arcname, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o755 << 16
            with src.open("rb") as src_f, zf.open(info, "w") as dst_f:
                while chunk := src_f.read(1 << 20):
                    dst_f.write(chunk)

    tmp_zip.replace(output_zip)


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Clone memtest_vulkan, apply Android patch, build binaries, "
        "and package memtest_vulkan.zip for the @memtest_vulkan GCS archive."
    )
    parser.add_argument(
        "--work-dir",
        default=os.environ.get("MEMTEST_VULKAN_WORK_DIR", os.getcwd()),
        help="Base working directory outside the repository "
        "(default: $MEMTEST_VULKAN_WORK_DIR or current directory).",
    )
    parser.add_argument(
        "--src-dir",
        help="Directory for the memtest_vulkan checkout (default: <work-dir>/memtest_vulkan).",
    )
    parser.add_argument(
        "--prebuilts-dir",
        help="Output directory for unpacked prebuilts (default: <work-dir>/prebuilts).",
    )
    parser.add_argument(
        "-o",
        "--output",
        help="Output zip path (default: <work-dir>/memtest_vulkan.zip).",
    )
    parser.add_argument(
        "--ndk-dir",
        help="Path to Android NDK (default: auto-detected from $ANDROID_NDK_HOME or Android SDK).",
    )
    parser.add_argument(
        "--repo-url",
        default=MEMTEST_VULKAN_REPO_URL,
        help=f"Git repository URL (default: {MEMTEST_VULKAN_REPO_URL}).",
    )
    parser.add_argument(
        "--commit",
        default=PINNED_COMMIT,
        help=f"Git commit/ref to check out before applying patch (default: {PINNED_COMMIT}).",
    )
    parser.add_argument(
        "--patch",
        default=str(DEFAULT_PATCH),
        help=f"Path to Android patch file (default: {DEFAULT_PATCH}).",
    )
    parser.add_argument(
        "--abis",
        nargs="+",
        choices=sorted(TARGETS.keys()),
        default=sorted(TARGETS.keys()),
        help="Android ABIs to build and package (default: arm64-v8a x86_64).",
    )
    parser.add_argument(
        "--skip-build",
        action="store_true",
        help="Skip git checkout/patch and cargo build; only copy and package existing outputs.",
    )
    args = parser.parse_args()

    work_dir = Path(os.path.expanduser(args.work_dir)).resolve()
    src_dir = (
        Path(os.path.expanduser(args.src_dir)).resolve()
        if args.src_dir
        else work_dir / "memtest_vulkan"
    )
    prebuilts_dir = (
        Path(os.path.expanduser(args.prebuilts_dir)).resolve()
        if args.prebuilts_dir
        else work_dir / "prebuilts"
    )
    output_zip = (
        Path(os.path.expanduser(args.output)).resolve()
        if args.output
        else work_dir / "memtest_vulkan.zip"
    )
    patch_file = Path(os.path.expanduser(args.patch)).resolve()
    abis = list(dict.fromkeys(args.abis))

    try:
        if not args.skip_build:
            ensure_outside_repo(str(src_dir), "src_dir")
        ensure_outside_repo(str(prebuilts_dir), "prebuilts_dir")
        ensure_outside_repo(str(output_zip), "output zip")

        ndk_dir = find_ndk_dir(args.ndk_dir) if not args.skip_build else Path(".")
        env = build_env(ndk_dir, abis, require_build_tools=not args.skip_build)
        if not args.skip_build:
            print(f"[prepare] Using Android NDK: {ndk_dir}", flush=True)
            checkout_and_patch(src_dir, args.repo_url, args.commit, patch_file, env)
            build_binaries(src_dir, abis, env)
        populate_and_package(src_dir, prebuilts_dir, output_zip, abis)
    except Exception as exc:
        print(f"[prepare] Error: {exc}", file=sys.stderr)
        return 1

    sha256 = sha256_of_file(output_zip)
    size_mib = output_zip.stat().st_size / (1024 * 1024)
    today = date.today().isoformat()
    gcs_url = f"{GCS_BUCKET_PREFIX}/{today}/memtest_vulkan.zip"

    print(f"[prepare] Created {output_zip} ({size_mib:.2f} MiB)", flush=True)
    print(f"[prepare] sha256: {sha256}", flush=True)
    print("\nTo upload and update @memtest_vulkan in emu-main-next:", flush=True)
    print(f"  gcloud storage cp {output_zip} {gcs_url}", flush=True)
    print(
        "\nUpdate build/bazel/registry/modules/goldfish_test/<version>/MODULE.bazel:\n"
        "  gcs_archive(\n"
        '      name = "memtest_vulkan",\n'
        "      build_file_content = _generic_build,\n"
        f'      sha256 = "{sha256}",\n'
        f'      url = "{gcs_url}",\n'
        "  )",
        flush=True,
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
