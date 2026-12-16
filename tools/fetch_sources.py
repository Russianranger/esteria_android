#!/usr/bin/env python3
"""Fetch exact engine/server revisions without replacing a developer's changes.

Branches in the lock file are documentation only: they never select build inputs.
Patches are SHA-256 checked and applied in order to the pinned source checkout.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
from pathlib import Path, PurePosixPath

ROOT = Path(__file__).resolve().parents[1]
SHA = re.compile(r"[0-9a-f]{40}\Z")
# Repositories a lock may name: the Esteria client, and the servers this project builds. A server
# profile's lock (profiles/<profile>/sources.lock.json) may name only its server.
ALLOWED_URLS = {
    "client": frozenset({"https://github.com/Russianranger/wowdecomp_esteria.git"}),
    "server": frozenset({"https://github.com/Russianranger/EsteriaWoW.git",
                         "https://github.com/Russianranger/fta_server_android.git"}),
}


def run(*args: str, cwd: Path | None = None) -> str:
    return subprocess.check_output(args, cwd=cwd, text=True, stderr=subprocess.PIPE).strip()


def safe_relative(value: str) -> str:
    p = PurePosixPath(value)
    if not value or p.is_absolute() or ".." in p.parts or "\\" in value or value.startswith("-"):
        raise ValueError(f"unsafe relative path: {value!r}")
    return value


def load_lock(path: Path) -> dict:
    doc = json.loads(path.read_text())
    if doc.get("schema") != 1 or set(doc.get("sources", {})) not in ({"client", "server"}, {"server"}):
        raise ValueError("unsupported source lock schema or source set")
    for name, source in doc["sources"].items():
        if not SHA.fullmatch(source["commit"]):
            raise ValueError(f"{name}: a full lowercase commit SHA is required")
        if source["url"] not in ALLOWED_URLS[name]:
            raise ValueError(f"unexpected {name} source URL")
        for subpath, commit in source["submodules"].items():
            safe_relative(subpath)
            if not SHA.fullmatch(commit):
                raise ValueError("submodules must be pinned to full commit SHAs")
        for patch in source["patches"]:
            safe_relative(patch["path"])
            if "submodule" in patch:
                safe_relative(patch["submodule"])
                if patch["submodule"] not in source["submodules"]:
                    raise ValueError("patch submodule must be an exactly pinned source dependency")
            if not re.fullmatch(r"[0-9a-f]{64}", patch["sha256"]):
                raise ValueError("patch requires SHA-256")
    return doc


def patch_inputs(source: dict, root: Path) -> list[tuple[str | None, Path]]:
    result = []
    for spec in source["patches"]:
        path = (root / spec["path"]).resolve()
        if not path.is_relative_to(root.resolve()):
            raise ValueError("patch escaped project root")
        if hashlib.sha256(path.read_bytes()).hexdigest() != spec["sha256"]:
            raise ValueError(f"patch digest mismatch: {path}")
        scope = spec.get("submodule")
        if scope is not None and scope not in source["submodules"]:
            raise ValueError("patch submodule must be an exactly pinned source dependency")
        result.append((scope, path))
    return result


def reject_hidden_changes(path: Path) -> None:
    # Git diff trusts these index flags. A build must not silently consume bytes
    # that git intentionally omitted from its normal working-tree comparisons.
    entries = run("git", "ls-files", "-v", "-z", cwd=path).split("\0")
    if any(entry and (entry[0].islower() or entry[0] == "S") for entry in entries):
        raise ValueError(f"{path}: assume-unchanged/skip-worktree flags hide source changes; use a fresh checkout")


def verify_tree(path: Path, commit: str, patches: list[Path]) -> None:
    if run("git", "rev-parse", "HEAD", cwd=path) != commit:
        raise ValueError(f"{path}: HEAD differs from lock; preserve this checkout and use a new output directory")
    reject_hidden_changes(path)
    # Expected modifications are exactly the indexed, pinned patches. Never reset.
    # Patched submodule content is verified separately, including its own index.
    # Changed submodule commits still appear and are rejected.
    if run("git", "diff", "--name-only", "--ignore-submodules=dirty", cwd=path):
        raise ValueError(f"{path}: uncommitted source changes")
    if run("git", "ls-files", "--others", "--exclude-standard", cwd=path):
        raise ValueError(f"{path}: untracked source files")
    # Compare the index with a temporary index derived from HEAD plus the patches.
    import os
    import tempfile
    with tempfile.TemporaryDirectory() as tmp:
        env = dict(os.environ, GIT_INDEX_FILE=str(Path(tmp) / "index"))
        subprocess.run(["git", "read-tree", "HEAD"], cwd=path, env=env, check=True)
        for patch in patches:
            subprocess.run(["git", "apply", "--cached", str(patch)], cwd=path, env=env, check=True)
        expected = subprocess.check_output(["git", "write-tree"], cwd=path, env=env, text=True).strip()
    actual = run("git", "write-tree", cwd=path)
    if expected != actual:
        raise ValueError(f"{path}: staged content differs from pinned patches")


def verify_checkout(path: Path, source: dict, patches: list[tuple[str | None, Path]]) -> None:
    verify_tree(path, source["commit"], [patch for scope, patch in patches if scope is None])
    for subpath, commit in source["submodules"].items():
        index_entry = run("git", "ls-files", "--stage", "--", subpath, cwd=path)
        if index_entry != f"160000 {commit} 0\t{subpath}":
            raise ValueError(f"{subpath}: index does not match pinned submodule commit")
        verify_tree(path / subpath, commit, [patch for scope, patch in patches if scope == subpath])


def fetch(name: str, source: dict, output: Path, root: Path, offline: bool) -> None:
    path = output / name
    patches = patch_inputs(source, root)
    if path.exists():
        verify_checkout(path, source, patches)
        print(f"{name}: verified existing {source['commit']}")
        return
    if offline:
        raise ValueError(f"{name}: pinned source is unavailable offline")
    output.mkdir(parents=True, exist_ok=True)
    # Failed fetches stay visible for diagnosis; do not delete potentially useful work.
    subprocess.run(["git", "init", str(path)], check=True)
    run("git", "remote", "add", "origin", source["url"], cwd=path)
    run("git", "fetch", "--depth", "1", "origin", source["commit"], cwd=path)
    run("git", "checkout", "--detach", source["commit"], cwd=path)
    if source["submodules"]:
        run("git", "submodule", "update", "--init", "--recursive", "--depth", "1", cwd=path)
    for scope, patch in patches:
        run("git", "apply", "--index", str(patch), cwd=path / scope if scope else path)
    verify_checkout(path, source, patches)
    print(f"{name}: prepared {source['commit']}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("components", choices=["client", "server", "all"], nargs="?", default="all")
    parser.add_argument("--lock", type=Path, default=ROOT / "sources.lock.json")
    parser.add_argument("--output", type=Path, default=ROOT / "sources")
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    doc = load_lock(args.lock)
    names = [n for n in ("client", "server") if n in doc["sources"]] if args.components == "all" else [args.components]
    for name in names:
        if name not in doc["sources"]:
            raise ValueError(f"{args.lock} pins no {name} source")
        fetch(name, doc["sources"][name], args.output.resolve(), args.lock.parent, args.offline)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        raise SystemExit(f"source preparation failed: {exc}") from exc
