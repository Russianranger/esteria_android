#!/usr/bin/env python3
"""Fetch the exact server source a server profile's build kit is made from.

profiles/<profile>/sources.lock.json pins a server repository at an exact commit with SHA-256
checked patches, under the same rules as tools/fetch_sources.py (whose fetch, patch and checkout
checks this reuses). It differs only in which locks it accepts: a profile's lock may pin just its
server, and the server may be any repository this project builds. tools/fetch_sources.py itself
stays unchanged, because the stock client's published corresponding source carries a copy of it.

Branches in a lock are documentation only: they never select build inputs.
"""
from __future__ import annotations

import argparse
import json
import re
import subprocess
from pathlib import Path

try:
    from . import fetch_sources
except ImportError:  # run as a script from tools/
    import fetch_sources

ROOT = Path(__file__).resolve().parents[1]
# Repositories a profile lock may name: the Esteria client, and the servers this project builds.
ALLOWED_URLS = {
    "client": frozenset({"https://github.com/Russianranger/wowdecomp_esteria.git"}),
    "server": frozenset({"https://github.com/Russianranger/EsteriaWoW.git",
                         "https://github.com/Russianranger/fta_server_android.git"}),
}


def load_lock(path: Path) -> dict:
    doc = json.loads(Path(path).read_text())
    if doc.get("schema") != 1 or set(doc.get("sources", {})) not in ({"client", "server"}, {"server"}):
        raise ValueError("unsupported source lock schema or source set")
    for name, source in doc["sources"].items():
        if not fetch_sources.SHA.fullmatch(source["commit"]):
            raise ValueError(f"{name}: a full lowercase commit SHA is required")
        if source["url"] not in ALLOWED_URLS[name]:
            raise ValueError(f"unexpected {name} source URL")
        for subpath, commit in source["submodules"].items():
            fetch_sources.safe_relative(subpath)
            if not fetch_sources.SHA.fullmatch(commit):
                raise ValueError("submodules must be pinned to full commit SHAs")
        for patch in source["patches"]:
            fetch_sources.safe_relative(patch["path"])
            if "submodule" in patch:
                fetch_sources.safe_relative(patch["submodule"])
                if patch["submodule"] not in source["submodules"]:
                    raise ValueError("patch submodule must be an exactly pinned source dependency")
            if not re.fullmatch(r"[0-9a-f]{64}", patch["sha256"]):
                raise ValueError("patch requires SHA-256")
    return doc


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--lock", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    doc = load_lock(args.lock)
    fetch_sources.fetch("server", doc["sources"]["server"], args.output.resolve(), args.lock.parent, args.offline)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        raise SystemExit(f"source preparation failed: {exc}") from exc
