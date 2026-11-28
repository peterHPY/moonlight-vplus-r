#!/usr/bin/env python3
"""Pick the newest release tag from ``git ls-remote --tags`` output on stdin.

Used by .github/workflows/sync-upstream.yml. Lines may be full refs
(``refs/tags/v12.15.39``) or bare tag names; pre-release suffixes
(``-rc1``, ``-beta``, ``-alpha``, ``-pre``) are only used when no stable tag
exists yet.
"""

from __future__ import annotations

import re
import sys

PRERELEASE = re.compile(r"-(rc|beta|alpha|pre)", re.IGNORECASE)


def sort_key(tag: str) -> list[int]:
    """Numeric ordering on the release part, e.g. v12.15.39 -> [12, 15, 39]."""
    return [int(part) for part in re.findall(r"\d+", tag.split("-")[0])]


def newest(tags: list[str]) -> str:
    stable = [tag for tag in tags if not PRERELEASE.search(tag)]
    pool = stable or tags
    return max(pool, key=sort_key) if pool else ""


def main() -> int:
    tags = [line.strip().split("/")[-1] for line in sys.stdin if line.strip()]
    tag = newest(tags)
    if not tag:
        print("no upstream tag found", file=sys.stderr)
        return 1
    print(tag)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
