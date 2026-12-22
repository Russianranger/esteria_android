#!/usr/bin/env python3
"""Download and verify the pinned Esteria profile bundle artifact for APK packaging.

profiles/esteria/bundle.lock.json pins the artifact of one "Esteria profile server bundle" run:
its id, run, byte size and SHA-256, and the SHA-256 of the profile-bundle.json inside it. Every
archive named by that descriptor is then checked against it. The output directory is what
-PesteriaProfileBundleDir and verify_wine_cohort_apk.py --esteria-bundle expect.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
MEMBERS = ('profile-bundle.json', 'server-programs-runtime-arm64.tar.gz', 'server-content.tar.gz',
           'server-extractors-runtime-arm64.tar.gz')


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def identity(path: Path) -> dict:
    digest, count = hashlib.sha256(), 0
    with path.open('rb') as stream:
        while block := stream.read(1 << 20):
            digest.update(block); count += len(block)
    return dict(bytes=count, sha256=digest.hexdigest())


def load_lock(path: Path) -> dict:
    lock = json.loads(path.read_text())
    require(lock.get('formatVersion') == 1 and lock.get('scope') == 'esteria-profile-bundle-artifact' and
            lock.get('repository') == 'Russianranger/esteria_android' and type(lock.get('artifactId')) is int and
            type(lock.get('workflowRun')) is int and len(lock.get('bundleDescriptorSha256', '')) == 64 and
            len(lock.get('artifact', {}).get('sha256', '')) == 64, 'esteria-bundle-lock-format')
    # The app packages the bundle of its own profile lock; the update test also takes the one before it.
    if path.resolve() == (ROOT / 'profiles/esteria/bundle.lock.json').resolve():
        profile = json.loads((ROOT / 'profiles/esteria/sources.lock.json').read_text())
        require(lock.get('serverRevision') == profile['sources']['server']['commit'], 'esteria-bundle-lock-server-differs')
    return lock


def gh_api(path: str, output: Path | None = None) -> bytes:
    command = ['gh', 'api', '-H', 'Accept: application/vnd.github+json', path]
    if output is None:
        return subprocess.run(command, check=True, capture_output=True).stdout
    with output.open('xb') as target:
        subprocess.run(command, check=True, stdout=target)
    return b''


def acquire(lock_path: Path, output: Path) -> dict:
    lock = load_lock(lock_path)
    require(not output.exists(), 'esteria-bundle-output-exists')
    metadata = json.loads(gh_api(f"/repos/{lock['repository']}/actions/artifacts/{lock['artifactId']}"))
    require(metadata.get('expired') is False and metadata.get('size_in_bytes') == lock['artifact']['bytes'] and
            metadata.get('digest') == 'sha256:' + lock['artifact']['sha256'] and
            metadata.get('workflow_run', {}).get('id') == lock['workflowRun'], 'esteria-bundle-remote-artifact-changed')
    output.mkdir(parents=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as temporary:
        archive = Path(temporary) / 'bundle.zip'
        gh_api(f"/repos/{lock['repository']}/actions/artifacts/{lock['artifactId']}/zip", archive)
        require(identity(archive) == lock['artifact'], 'esteria-bundle-download-differs')
        with zipfile.ZipFile(archive) as bundle:
            names = {info.filename: info for info in bundle.infolist() if not info.is_dir()}
            for name in MEMBERS:
                require(name in names and PurePosixPath(name).name == name, f'esteria-bundle-member-missing:{name}')
                with bundle.open(names[name]) as source, (output / name).open('xb') as target:
                    shutil.copyfileobj(source, target, 1 << 20)
    descriptor_path = output / 'profile-bundle.json'
    require(identity(descriptor_path)['sha256'] == lock['bundleDescriptorSha256'], 'esteria-bundle-descriptor-differs')
    descriptor = json.loads(descriptor_path.read_text())
    for key in ('programs', 'content', 'extractors'):
        pin = descriptor['archives'][key]['archive']
        require(identity(output / pin['file']) == {k: pin[k] for k in ('bytes', 'sha256')}, f'esteria-bundle-{key}-differs')
    return dict(scope='esteria-profile-bundle-acquired', artifactId=lock['artifactId'], workflowRun=lock['workflowRun'],
                serverRevision=descriptor['serverRevision'], clientRevision=descriptor['clientRevision'],
                descriptorSha256=lock['bundleDescriptorSha256'])


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--lock', type=Path, default=ROOT / 'profiles/esteria/bundle.lock.json')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(acquire(args.lock, args.output.absolute()), indent=1))
    except (ValueError, OSError, subprocess.CalledProcessError, zipfile.BadZipFile, json.JSONDecodeError, KeyError) as error:
        print(f'Esteria bundle acquisition failed: {error}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
