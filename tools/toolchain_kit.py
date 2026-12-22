#!/usr/bin/env python3
"""Assemble the toolchain kit: the build environment every server shares, without any server.

A build kit carries the source it builds. A server built from a stored source brings its own source
(runtime/source_kit.py makes that kit on the device), so all it needs from outside is the environment
with the compiler and the libraries, and the downloads AzerothCore modules declare: the Lua releases of
their script engines. This tool takes the environment of a kit the app already pins, byte for byte, so
a device that built that server has it installed, and fetches the Lua archives against the hashes the
modules themselves declare. It runs nothing it downloads.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
SCOPE = 'azerrothmulti-toolchain-kit'
# As mod-ale, mod-eluna and Esteria's core declare them (FetchContent name, address, SHA-256, folder).
DOWNLOADS = (
    ('lua51', 'https://www.lua.org/ftp/lua-5.1.5.tar.gz', '2640fc56a795f29d28ef15e13c34a47e223960b0240e8cb0a82d9b0738695333', 'lua-5.1.5'),
    ('lua52', 'https://www.lua.org/ftp/lua-5.2.4.tar.gz', 'b9e2e4aad6789b3b63a056d442f7b39f0ecfca3ae0f1fc0ae4e9614401b69f4b', 'lua-5.2.4'),
    ('lua53', 'https://www.lua.org/ftp/lua-5.3.6.tar.gz', 'fc5fd69bb8736323f026672b1b7235da613d7177e72558893a0bdcd320466d60', 'lua-5.3.6'),
    ('lua54', 'https://www.lua.org/ftp/lua-5.4.4.tar.gz', '164c7849653b80ae67bec4b7473b884bf5cc8d2dca05653475ec2ed27b9ebf61', 'lua-5.4.4'),
)


def require(condition, reason):
    if not condition:
        raise SystemExit('toolchain-kit: ' + reason)


def identity(data: bytes) -> dict:
    return dict(bytes=len(data), sha256=hashlib.sha256(data).hexdigest())


def file_identity(path: Path) -> dict:
    with path.open('rb') as stream:
        return dict(bytes=path.stat().st_size, sha256=hashlib.file_digest(stream, 'sha256').hexdigest())


def kit_identity(files: dict) -> str:
    lines = ''.join(f"{name}\t{pin['bytes']}\t{pin['sha256']}\n" for name, pin in sorted(files.items()))
    return hashlib.sha256(('azerrothmulti-build-kit-v1\n' + lines).encode()).hexdigest()


def assemble(kit: Path, pinned: Path, output: Path, provenance: dict, opener=urlopen) -> dict:
    raw = (kit / 'kit.json').read_bytes()
    require(raw == pinned.read_bytes(), 'the folder is not the kit this app version pins')
    source = json.loads(raw)
    archive = 'environment/' + source['environment']['archive']['file']
    require(file_identity(kit / archive) == source['files'][archive], 'the kit\'s build environment differs from its pin')
    require(not output.exists(), 'the output exists')
    (output / 'environment').mkdir(parents=True); (output / 'downloads').mkdir()
    shutil.copyfile(kit / archive, output / archive)
    files, provided = {archive: source['files'][archive]}, []
    for content, url, digest, top in DOWNLOADS:
        name = url.rsplit('/', 1)[1]
        require(re.fullmatch(r'[a-z0-9.-]+\.tar\.gz', name), 'a download has an odd name')
        with opener(Request(url, headers={'User-Agent': 'AzeRRothMulti-toolchain-kit'}), timeout=120) as response:
            data = response.read(16 << 20)
        require(identity(data)['sha256'] == digest, f'{name} is not the release the modules declare')
        (output / 'downloads' / name).write_bytes(data)
        files['downloads/' + name] = identity(data)
        provided.append(dict(content=content, url=url, sha256=digest, bytes=len(data), file=name, top=top, declaredIn='the modules', line=0))
    document = dict(formatVersion=1, scope=SCOPE, kit='toolchain', kitId=kit_identity(files), label='Toolchain for AzerothCore servers',
                    family='azerothcore', files=files, environment=source['environment'], packages=source['packages'],
                    downloads=dict(declared=[], provided=provided), networkDuringBuilds=False,
                    provenance=provenance | dict(environmentFromKit=source['kitId']))
    (output / 'kit.json').write_bytes((json.dumps(document, indent=2, sort_keys=True) + '\n').encode())
    return document


def verify(kit: Path) -> dict:
    document = json.loads((kit / 'kit.json').read_text())
    present = {str(path.relative_to(kit)) for path in kit.rglob('*') if path.is_file()} - {'kit.json'}
    require(document['scope'] == SCOPE and present == set(document['files']), 'the kit holds other files than it lists')
    for name, pin in document['files'].items():
        require(file_identity(kit / name) == pin, f'{name} differs from its pin')
    require(kit_identity(document['files']) == document['kitId'], 'the kit\'s identity differs')
    return dict(kitId=document['kitId'], files=sorted(present), bytes=sum(pin['bytes'] for pin in document['files'].values()))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--kit', type=Path, required=True, help='an unpacked server kit')
    parser.add_argument('--pinned', type=Path, default=ROOT / 'app/src/main/assets/build-kit/kits/esteria.kit.json')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--workflow-run', type=int, default=0); parser.add_argument('--revision', default='')
    args = parser.parse_args()
    assemble(args.kit, args.pinned, args.output, dict(workflowRun=args.workflow_run, integrationRevision=args.revision))
    print(json.dumps(verify(args.output), indent=2))


if __name__ == '__main__':
    main()
