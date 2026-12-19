#!/usr/bin/env python3
"""
把 module/ 目录与编译好的伴侣 APK 打成可直接刷入的 Magisk / KernelSU 模块 zip。

用法：
    python3 tools/pack_module.py \
        --apk android/app/build/outputs/apk/debug/app-debug.apk \
        --out dist/ConAH-MTA-v0.1.0.zip

不传 --apk 时会按默认路径自动查找（android/app/build/outputs/apk/debug/app-debug.apk 等）。
"""
from __future__ import annotations

import argparse
import os
import shutil
import stat
import sys
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MODULE_SRC = ROOT / "module"
APK_REL = Path("system/priv-app/ConAHMta/ConAHMta.apk")

DEFAULT_APK_CANDIDATES = [
    ROOT / "android/app/build/outputs/apk/debug/app-debug.apk",
    ROOT / "android/app/build/outputs/apk/release/app-release.apk",
    ROOT / "android/app/build/outputs/apk/release/app-release-unsigned.apk",
    ROOT / "android/build/outputs/apk/debug/app-debug.apk",
]


def find_apk(explicit: str | None) -> Path:
    if explicit:
        p = Path(explicit)
        if not p.is_absolute():
            p = (Path.cwd() / p).resolve()
        if not p.is_file():
            sys.exit(f"[x] 指定的 APK 不存在: {p}")
        return p
    for c in DEFAULT_APK_CANDIDATES:
        if c.is_file():
            return c
    sys.exit(
        "[x] 找不到编译好的 APK，请先构建或用 --apk 指定:\n    "
        + "\n    ".join(str(c) for c in DEFAULT_APK_CANDIDATES)
    )


def read_prop(prop_file: Path) -> dict[str, str]:
    props: dict[str, str] = {}
    for line in prop_file.read_text(encoding="utf-8").splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            k, v = line.split("=", 1)
            props[k.strip()] = v.strip()
    return props


def patch_version(module_dir: Path, label: str) -> None:
    prop = module_dir / "module.prop"
    props = read_prop(prop)
    old_vc = int(props.get("versionCode", "0") or "0")
    lines = []
    for line in prop.read_text(encoding="utf-8").splitlines():
        if line.startswith("version="):
            line = f"version=v{label}" if label and not label.startswith("v") else f"version={label}"
        elif line.startswith("versionCode="):
            line = f"versionCode={old_vc + 1}"
        lines.append(line)
    prop.write_text("\n".join(lines) + "\n", encoding="utf-8")


def iter_files(base: Path):
    for dirpath, dirnames, filenames in os.walk(base):
        dirnames.sort()
        for f in sorted(filenames):
            p = Path(dirpath) / f
            yield p, p.relative_to(base).as_posix()


def is_script(rel: str) -> bool:
    return rel.endswith(".sh") or rel == "scripts/common.sh"


def main() -> int:
    ap = argparse.ArgumentParser(description="打包 ConAH MTA 模块 zip")
    ap.add_argument("--apk", help="伴侣 APK 路径（默认自动查找）")
    ap.add_argument("--out", default=None, help="输出 zip 路径（默认 dist/<模块id>-<version>.zip）")
    ap.add_argument("--version", default=None, help="覆盖 module.prop 的 version（同时 versionCode +1）")
    ap.add_argument("--module-dir", default=str(MODULE_SRC), help="模块源目录，默认 module/")
    ap.add_argument("--no-apk", action="store_true", help="不内置 APK（仅脚本，调试用）")
    args = ap.parse_args()

    module_dir = Path(args.module_dir).resolve()
    if not module_dir.is_dir():
        sys.exit(f"[x] 模块目录不存在: {module_dir}")

    apk = None if args.no_apk else find_apk(args.apk)

    with tempfile.TemporaryDirectory(prefix="conah-pack-") as td:
        staging = Path(td) / "module"
        shutil.copytree(module_dir, staging)

        # 去掉占位文件
        for junk in staging.rglob(".gitkeep"):
            junk.unlink()

        if apk is not None:
            dst = staging / APK_REL
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(apk, dst)

        if args.version:
            patch_version(staging, args.version)

        props = read_prop(staging / "module.prop")
        mod_id = props.get("id", "conah_mta")
        version = props.get("version", "v0.0.0").lstrip("v")
        out = Path(args.out) if args.out else ROOT / "dist" / f"{mod_id}-{version}.zip"
        if not out.is_absolute():
            out = (ROOT / out).resolve()
        out.parent.mkdir(parents=True, exist_ok=True)

        count = 0
        with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
            for path, rel in iter_files(staging):
                mode = 0o755 if is_script(rel) else 0o644
                zi = zipfile.ZipInfo(rel)
                zi.date_time = (2026, 1, 1, 0, 0, 0)
                zi.compress_type = zipfile.ZIP_DEFLATED
                zi.external_attr = (stat.S_IFREG | mode) << 16
                zf.writestr(zi, path.read_bytes())
                count += 1

        size = out.stat().st_size
        print(f"[+] 已生成模块: {out}")
        print(f"    id={mod_id}  version={version}  文件数={count}  大小={size / 1024:.1f} KiB")
        if apk is not None:
            print(f"    内置 APK: {apk} ({apk.stat().st_size / 1024:.1f} KiB)")
        else:
            print("    [i] 未内置 APK (--no-apk)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
