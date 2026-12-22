#!/usr/bin/env python3
"""The Direct3D 9 layer Windows clients draw through, from its pinned release, for the APK and for CI.

Output (what -PwindowsClientLayersDir expects): x32/d3d9.dll, x64/d3d9.dll, DXVK-LICENSE.txt and
layers.json, the descriptor with every file's size and SHA-256. The x86 translators are not here: the
packaged Wine carries them.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import tarfile
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parents[1]
FOLDER = ROOT / 'runtime/windows-client'
SCOPE = 'azerrothmulti-windows-client-layers'


def require(condition, reason):
    if not condition:
        raise SystemExit('windows-client-layers: ' + reason)


def identity(path: Path) -> dict:
    raw = path.read_bytes()
    return dict(bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())


def load() -> dict:
    lock = json.loads((FOLDER / 'sources.lock.json').read_text())
    require(lock.get('formatVersion') == 1 and lock.get('scope') == SCOPE and set(lock['direct3d']['files']) == {'x32/d3d9.dll', 'x64/d3d9.dll'}, 'unknown lock')
    require(identity(FOLDER / lock['direct3d']['license']['file'])['sha256'] == lock['direct3d']['license']['sha256'], 'the licence text changed')
    return lock


def build(output: Path) -> dict:
    lock = load(); layer = lock['direct3d']
    require(not output.exists(), 'the output exists')
    with tempfile.TemporaryDirectory() as temporary:
        archive = Path(temporary) / 'layer.tar.gz'
        with urllib.request.urlopen(layer['archive']['url'], timeout=120) as response, archive.open('wb') as target:
            while block := response.read(1 << 20): target.write(block)
        require(identity(archive)['sha256'] == layer['archive']['sha256'], 'the release archive differs from its pin')
        with tarfile.open(archive) as release:
            for name, pin in layer['files'].items():
                target = output / name; target.parent.mkdir(parents=True, exist_ok=True)
                with release.extractfile(f"dxvk-{layer['version']}/{name}") as source: target.write_bytes(source.read())
                require(identity(target) == pin, f'{name} differs from its pin')
    (output / layer['license']['file']).write_bytes((FOLDER / layer['license']['file']).read_bytes())
    descriptor = dict(formatVersion=1, scope=SCOPE, name=layer['name'], version=layer['version'], source=layer['source'],
                      files={name: identity(output / name) for name in (*layer['files'], layer['license']['file'])})
    (output / 'layers.json').write_text(json.dumps(descriptor, indent=1, sort_keys=True) + '\n')
    return verify(output)


def verify(output: Path) -> dict:
    lock = load(); descriptor = json.loads((output / 'layers.json').read_text())
    require(descriptor['scope'] == SCOPE and {name: descriptor['files'][name] for name in lock['direct3d']['files']} == lock['direct3d']['files'], 'the descriptor differs')
    require({path.relative_to(output).as_posix() for path in output.rglob('*') if path.is_file()} == set(descriptor['files']) | {'layers.json'}, 'unexpected files')
    for name, pin in descriptor['files'].items():
        require(identity(output / name) == pin, f'{name} differs from the descriptor')
    return descriptor


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('operation', choices=('build', 'verify')); parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps((build if args.operation == 'build' else verify)(args.output), sort_keys=True))


if __name__ == '__main__':
    main()
