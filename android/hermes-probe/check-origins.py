#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Verify integrated Hermes instrumentation. Skipped and missing tests fail."""
import argparse
from pathlib import Path
import re


def verify(log, count):
    text = log.read_text()
    codes = re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)$", text, re.M)
    if (count < 1 or codes.count("0") != count or codes.count("1") != count
            or any(int(code) < 0 for code in codes)
            or not re.search(rf"^OK \({count} tests?\)$", text, re.M)
            or "INSTRUMENTATION_CODE: -1" not in text):
        raise SystemExit(f"Incomplete, skipped or failed tests in {log}")
    print(f"{log} verified {count}/{count}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["verify"])
    parser.add_argument("log", type=Path)
    parser.add_argument("count", type=int)
    args = parser.parse_args()
    verify(args.log, args.count)
