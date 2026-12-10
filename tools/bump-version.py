#!/usr/bin/env python3
"""显式升级 App 或插件的发布版本；普通编译不自动改号。仅依赖 Python 标准库。"""
import argparse
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
ANDROID_VERSION = Path("android/version.properties")
IME_VERSION = Path("ime-plugin/src/java/com/dshkit/core/Session.java")
# Windows 端的版本号分散在四处，必须一起改：Cargo.toml 管编译期版本，
# Cargo.lock 里那个包版本不跟着改，--locked 构建会直接失败。
WINDOWS_VERSIONS = (
    (Path("windows/package.json"), r'"version": "([^"\r\n]*)"'),
    (Path("windows/src-tauri/tauri.conf.json"), r'"version": "([^"\r\n]*)"'),
    (Path("windows/src-tauri/Cargo.toml"), r'^version = "([^"\r\n]*)"$'),
    (Path("windows/src-tauri/Cargo.lock"), r'(?<=name = "todo-windows"\nversion = ")([^"\r\n]*)"'),
)
SEMVER = r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)"
MAX_CODE = 2_100_000_000


def next_version(version, level):
    match = re.fullmatch(SEMVER, version)
    if match is None:
        raise ValueError("版本必须为 major.minor.patch，不允许负数、后缀或前导零")
    major, minor, patch = map(int, match.groups())
    if level == "major":
        return f"{major + 1}.0.0"
    if level == "minor":
        return f"{major}.{minor + 1}.0"
    if level == "patch":
        return f"{major}.{minor}.{patch + 1}"
    raise ValueError("升级级别必须为 major、minor 或 patch")


def unique_match(pattern, text, label):
    matches = list(re.finditer(pattern, text, re.MULTILINE))
    if len(matches) != 1:
        raise ValueError(f"{label} 必须且只能定义一次")
    return matches[0]


def replace_value(text, match, value):
    return text[:match.start(1)] + value + text[match.end(1):]


def prepare_release(root, target, level):
    """先验证并在内存里准备完整修改；任何校验失败都不落盘。

    返回 (edits, summary)，edits 是 [(path, text)]。Android 与 IME 只有一个文件，
    Windows 的版本号分散在 package.json / tauri.conf.json / Cargo.toml 三处，
    必须一起改 —— 只改一处的后果是 exe 资源里的版本与实际发布号不一致。
    """
    if target == "windows":
        edits = []
        expected = None
        new_name = None
        for relative, pattern in WINDOWS_VERSIONS:
            path = root / relative
            text = path.read_text(encoding="utf-8")
            match = unique_match(pattern, text, f"{relative} 的 version")
            old_name = match.group(1)
            if expected is None:
                expected = old_name
                new_name = next_version(old_name, level)
            elif old_name != expected:
                raise ValueError(f"Windows 三处版本号不一致：{expected} 与 {old_name}（{relative}）")
            edits.append((path, replace_value(text, match, new_name)))
        return edits, f"Windows {expected} → {new_name}（package.json / tauri.conf.json / Cargo.toml）"
    if target not in ("android", "ime"):
        raise ValueError("目标必须为 android、ime 或 windows")
    path = root / (ANDROID_VERSION if target == "android" else IME_VERSION)
    text = path.read_text(encoding="utf-8")
    if target == "android":
        name = unique_match(r"^versionName=([^\r\n]*)$", text, "versionName")
        code = unique_match(r"^versionCode=([^\r\n]*)$", text, "versionCode")
        old_name = name.group(1)
        new_name = next_version(old_name, level)
        if re.fullmatch(r"[1-9][0-9]*", code.group(1)) is None:
            raise ValueError("versionCode 必须为正整数")
        old_code = int(code.group(1))
        if not 1 <= old_code < MAX_CODE:
            raise ValueError("versionCode 无法继续递增：允许范围为 1..2100000000")
        # 先替换后面的字段，保证前面的匹配位置不变。
        for match, value in sorted(
            [(name, new_name), (code, str(old_code + 1))],
            key=lambda item: item[0].start(), reverse=True,
        ):
            text = replace_value(text, match, value)
        summary = f"App {old_name} → {new_name}；versionCode {old_code} → {old_code + 1}"
    elif target == "ime":
        match = unique_match(
            r'public static final String PLUGIN_VERSION = "([^"\r\n]*)";',
            text, "PLUGIN_VERSION",
        )
        old_name = match.group(1)
        new_name = next_version(old_name, level)
        text = replace_value(text, match, new_name)
        summary = f"插件 {old_name} → {new_name}（不修改协议号 PROTOCOL）"
    else:
        raise ValueError("目标必须为 android、ime 或 windows")
    return [(path, text)], summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=["android", "ime", "windows"])
    parser.add_argument("level", choices=["major", "minor", "patch"])
    parser.add_argument("--dry-run", action="store_true", help="只预览，不写文件")
    args = parser.parse_args()
    try:
        edits, summary = prepare_release(ROOT, args.target, args.level)
        if not args.dry_run:
            for path, text in edits:
                path.write_text(text, encoding="utf-8")
        print(("[预览] " if args.dry_run else "") + summary)
    except (OSError, ValueError) as exc:
        print(f"版本升级失败：{exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
