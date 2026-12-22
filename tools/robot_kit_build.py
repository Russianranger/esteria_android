#!/usr/bin/env python3
"""Build a server from its published kit with the device's own steps, for the robot player.

The kit is the workflow artifact the owner imports; its kit.json must be the one this app version pins,
so what plays here is what a device build of the same kit runs. Only the installed programs and their
configuration templates are kept, with the server's commit beside them as the app records it.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import time
import zipfile

ROOT = Path(__file__).resolve().parents[1]
STEPS = ('prepare', 'configure', 'compile', 'install', 'check')


def require(condition, reason):
    if not condition:
        raise SystemExit('robot-kit-build: ' + reason)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--kit', type=Path, required=True); parser.add_argument('--artifact', type=int, required=True)
    parser.add_argument('--work', type=Path, required=True); parser.add_argument('--programs', type=Path, required=True)
    parser.add_argument('--logs', type=Path, required=True)
    args = parser.parse_args()
    pinned = args.kit.read_bytes(); kit = json.loads(pinned)
    args.work.mkdir(parents=True); args.logs.mkdir(parents=True, exist_ok=True)
    archive, folder = args.work / 'kit.zip', args.work / 'kit'
    with archive.open('xb') as target:
        subprocess.run(['gh', 'api', f'/repos/Russianranger/esteria_android/actions/artifacts/{args.artifact}/zip'], check=True, stdout=target)
    with zipfile.ZipFile(archive) as source:
        for member in source.infolist():
            path = PurePosixPath(member.filename)
            require(not path.is_absolute() and '..' not in path.parts, 'unsafe kit member')
        source.extractall(folder)
    archive.unlink()
    require((folder / 'kit.json').read_bytes() == pinned, 'the artifact holds another kit than this app version pins')
    for name, pin in kit['files'].items():
        with (folder / name).open('rb') as stream:
            require(hashlib.file_digest(stream, 'sha256').hexdigest() == pin['sha256'], f'{name} differs from the kit')
    subprocess.run(['docker', 'import', '--platform', 'linux/arm64', str(folder / 'environment' / kit['environment']['archive']['file']), 'azm-build-env'],
                   check=True, stdout=subprocess.DEVNULL)
    build = args.work / 'work'; scripts = build / '.azm/bin'; scripts.mkdir(parents=True)
    for script in (ROOT / 'app/src/main/assets/build-kit/guest').iterdir():
        shutil.copy(script, scripts / script.name); os.chmod(scripts / script.name, 0o755)
    for step in STEPS:
        began = time.monotonic()
        with (args.logs / f'{step}.log').open('wb') as log:
            code = subprocess.run(['docker', 'run', '--rm', '--network', 'none', '-v', f'{folder}:/kit:ro', '-v', f'{build}:/work', '-e',
                                   f'AZM_JOBS={os.cpu_count()}', '-e', 'AZM_REQUIRE_SEAL=1', 'azm-build-env', 'sh', '/work/.azm/bin/azm-build', step],
                                  stdout=log, stderr=subprocess.STDOUT).returncode
        print(f'{step}: exit {code}, {time.monotonic() - began:.0f} s', flush=True)
        if code:
            print((args.logs / f'{step}.log').read_text(errors='replace')[-6000:])
            require(False, f'{step} failed')
    subprocess.run(['sudo', 'cp', '-r', str(build / 'stage'), str(args.programs)], check=True)
    subprocess.run(['sudo', 'chown', '-R', f'{os.getuid()}:{os.getgid()}', str(args.programs)], check=True)
    (args.programs / 'provenance').mkdir(exist_ok=True)
    commit = next(row['commit'] for row in kit['source']['repositories'] if row['path'] == '.')
    (args.programs / 'provenance/server.json').write_text(json.dumps(dict(formatVersion=1, serverCommit=commit, kitId=kit['kitId'])) + '\n')
    print(json.dumps(dict(kit=kit['kitId'][:12], commit=commit, programs=sorted(str(path.relative_to(args.programs))
                                                                             for path in args.programs.rglob('*') if path.is_file())[:80])))


if __name__ == '__main__':
    main()
