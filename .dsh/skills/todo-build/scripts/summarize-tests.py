#!/usr/bin/env python3
"""汇总 JUnit XML：打印总数、失败数与失败详情。

用法：python3 summarize-tests.py [glob，默认 Android 单测产物]
失败时退出码 1，便于在脚本里当闸门用。
"""
import glob
import sys
import xml.etree.ElementTree as ET


def main() -> int:
    pattern = sys.argv[1] if len(sys.argv) > 1 else "android/**/build/test-results/test*/**/*.xml"
    paths = sorted(glob.glob(pattern, recursive=True))
    if not paths:
        print(f"没有匹配到测试报告：{pattern}", file=sys.stderr)
        return 1
    total = failed = 0
    details = []
    for path in paths:
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError as error:
            print(f"无法解析 {path}：{error}", file=sys.stderr)
            return 1
        if root.tag != "testsuite":
            continue
        total += int(root.get("tests", 0))
        bad = [
            case
            for case in root.iter("testcase")
            if case.find("failure") is not None or case.find("error") is not None
        ]
        failed += len(bad)
        for case in bad:
            node = case.find("failure")
            if node is None:
                node = case.find("error")
            message = (node.get("message") or "").replace("\n", " ")[:300]
            details.append(f"  {path}: {case.get('name')} —— {message}")
    print(f"tests {total}  failed {failed}  files {len(paths)}")
    for line in details:
        print(line)
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
