#!/usr/bin/env python3
"""Build the Esteria profile's controller AddOns: ConsolePortLK and the Esteria controller setup.

ConsolePortLK is the upstream release asset that profiles/esteria/controller-addons.lock.json pins
by URL, size and SHA-256, with its tag and commit recorded beside it. Its files are packaged byte for
byte, unmodified, with its Artistic License 2.0 text (ConsolePort/LICENSE.md). The setup AddOn is
this repository's profiles/esteria/addons/_EsteriaControllerSetup (GPL-3.0-only); it gives
ConsolePort the calibration of the app's ConsolePort controller layout. NOTICE.txt records both.

The output is one GNU tar.gz, which the app installs as an immutable runtime generation that the
game binds at /esteria-addons, and the descriptor whose SHA-256 the app compiles in:

  controller-addons.json     descriptor (what -PesteriaControllerAddOnsDir expects)
  controller-addons.tar.gz   the AddOn folders and NOTICE.txt

Usage: esteria_controller_addons.py build --output DIR [--input ZIP]
       esteria_controller_addons.py java-manifest --bundle DIR
Without --input the pinned asset is downloaded; either way its size and SHA-256 must match the lock.
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import re
import stat
import sys
import tarfile
import time
import urllib.request
import zipfile
from pathlib import Path, PurePosixPath

ROOT = Path(__file__).resolve().parents[1]
LOCK = ROOT / 'profiles/esteria/controller-addons.lock.json'
ARCHIVE = 'controller-addons.tar.gz'
DESCRIPTOR = 'controller-addons.json'
GUEST_MOUNT = '/esteria-addons'
MAX_ZIP = 64 << 20
MAX_ENTRIES = 4096
MAX_MEMBER = 32 << 20
MAX_TOTAL = 128 << 20
MAX_PATH = 240
METADATA_BYTES = 4 << 20
NAME = re.compile(r'[A-Za-z0-9_]{1,64}')
COMPONENT = re.compile(r'[A-Za-z0-9_. ()@+-]+')
HEX40 = re.compile(r'[0-9a-f]{40}')
HEX64 = re.compile(r'[0-9a-f]{64}')


def require(value: bool, code: str) -> None:
    if not value:
        raise ValueError(code)


def encoded(value) -> bytes:
    return (json.dumps(value, sort_keys=True, indent=2) + '\n').encode()


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def identity(data: bytes) -> dict:
    return dict(bytes=len(data), sha256=sha256(data))


def load_lock(path: Path = LOCK) -> tuple[bytes, dict]:
    raw = path.read_bytes()
    require(len(raw) <= 1 << 16, 'controller-addons-lock-size')
    lock = json.loads(raw)
    require(raw == encoded(lock), 'controller-addons-lock-not-canonical')
    require(set(lock) == {'formatVersion', 'scope', 'profile', 'consolePort', 'setup'} and lock['formatVersion'] == 1 and
            lock['scope'] == 'esteria-controller-addons' and lock['profile'] == 'esteria-custom', 'controller-addons-lock-format')
    pin = lock['consolePort']
    require(set(pin) == {'name', 'version', 'repository', 'tag', 'commit', 'url', 'bytes', 'sha256', 'files', 'fileBytes',
                         'folders', 'license', 'licenseFile', 'note'}, 'controller-addons-lock-consoleport-fields')
    require(pin['name'] == 'ConsolePortLK' and pin['repository'] == 'leoaviana/ConsolePortLK' and pin['license'] == 'Artistic-2.0' and
            HEX40.fullmatch(pin['commit']) is not None and HEX64.fullmatch(pin['sha256']) is not None and
            pin['url'] == 'https://github.com/%s/releases/download/%s/ConsolePortLK-%s.zip' % (pin['repository'], pin['tag'], pin['version']) and
            type(pin['bytes']) is int and 0 < pin['bytes'] <= MAX_ZIP and type(pin['files']) is int and 0 < pin['files'] <= MAX_ENTRIES and
            type(pin['fileBytes']) is int and 0 < pin['fileBytes'] <= MAX_TOTAL, 'controller-addons-lock-consoleport-pin')
    folders = pin['folders']
    require(type(folders) is list and folders == sorted(folders, key=str.lower) and len(set(f.lower() for f in folders)) == len(folders) and
            all(NAME.fullmatch(f) and f.lower().startswith('consoleport') for f in folders) and 'ConsolePort' in folders and
            pin['licenseFile'] == 'ConsolePort/LICENSE.md', 'controller-addons-lock-consoleport-folders')
    setup = lock['setup']
    require(setup == dict(folder='_EsteriaControllerSetup', source='profiles/esteria/addons/_EsteriaControllerSetup', license='GPL-3.0-only'),
            'controller-addons-lock-setup')
    # The setup AddOn must load before ConsolePort: the client lists AddOns in case-insensitive name order.
    require(setup['folder'].lower() < 'consoleport', 'controller-addons-setup-loads-first')
    return raw, lock


def download(url: str, size: int) -> bytes:
    last = None
    for attempt in range(3):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers={'User-Agent': 'esteria-controller-addons'}), timeout=120) as response:
                data = response.read(size + 1)
            require(len(data) <= size, 'controller-addons-download-oversized')
            return data
        except (OSError, ValueError) as error:  # URLError is an OSError
            last = error
            time.sleep(5 * (attempt + 1))
    raise ValueError('controller-addons-download-failed: %s' % last)


def release_asset(lock: dict, source: Path | None) -> bytes:
    pin = lock['consolePort']
    if source is None:
        data = download(pin['url'], pin['bytes'])
    else:
        require(source.is_file() and not source.is_symlink() and source.stat().st_size == pin['bytes'], 'controller-addons-input-size')
        data = source.read_bytes()
    require(len(data) == pin['bytes'] and sha256(data) == pin['sha256'], 'controller-addons-asset-differs-from-pin')
    return data


def safe_path(name: str) -> str:
    require(0 < len(name.encode()) <= MAX_PATH and not name.startswith('/') and '\\' not in name and ':' not in name, 'controller-addons-path:' + name)
    for part in name.split('/'):
        require(part not in ('', '.', '..') and COMPONENT.fullmatch(part) is not None and not part.endswith(('.', ' ')),
                'controller-addons-path-component:' + name)
    return name


def zip_members(data: bytes, lock: dict) -> dict[str, bytes | None]:
    """The release asset's folders and files, checked; None marks a directory."""
    pin = lock['consolePort']
    members: dict[str, bytes | None] = {}
    folded = set()
    total = files = 0
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        infos = archive.infolist()
        require(0 < len(infos) <= MAX_ENTRIES, 'controller-addons-zip-entries')
        for info in infos:
            mode = info.external_attr >> 16
            require(not stat.S_ISLNK(mode) and info.flag_bits & 1 == 0, 'controller-addons-zip-link-or-encrypted:' + info.filename)
            directory = info.is_dir()
            name = safe_path(info.filename[:-1] if directory else info.filename)
            require(name.split('/')[0] in pin['folders'] and (directory or '/' in name), 'controller-addons-zip-top-level:' + name)
            require(name.lower() not in folded, 'controller-addons-zip-duplicate:' + name)
            folded.add(name.lower())
            if directory:
                require(info.file_size == 0, 'controller-addons-zip-directory-size:' + name)
                members[name] = None
                continue
            require(info.file_size <= MAX_MEMBER, 'controller-addons-zip-member-size:' + name)
            content = archive.read(info)
            require(len(content) == info.file_size, 'controller-addons-zip-member-length:' + name)
            total += len(content)
            files += 1
            require(total <= MAX_TOTAL, 'controller-addons-zip-total')
            members[name] = content
    for name in list(members):
        parts = name.split('/')
        for depth in range(1, len(parts)):
            parent = '/'.join(parts[:depth])
            require(members.get(parent, None) is None, 'controller-addons-zip-file-as-parent:' + name)
            members.setdefault(parent, None)
    require(files == pin['files'] and total == pin['fileBytes'], 'controller-addons-zip-inventory-differs-from-lock')
    require({name.split('/')[0] for name in members} == set(pin['folders']), 'controller-addons-zip-folders-differ-from-lock')
    for folder in pin['folders']:
        require(isinstance(members.get(folder + '/' + folder + '.toc'), bytes), 'controller-addons-zip-missing-toc:' + folder)
    require(isinstance(members.get(pin['licenseFile']), bytes), 'controller-addons-zip-missing-license')
    return members


def setup_members(lock: dict, root: Path = ROOT) -> dict[str, bytes | None]:
    setup = lock['setup']
    source = root / setup['source']
    require(source.is_dir() and not source.is_symlink(), 'controller-addons-setup-source')
    members: dict[str, bytes | None] = {setup['folder']: None}
    for path in sorted(source.rglob('*')):
        relative = path.relative_to(source).as_posix()
        require(not path.is_symlink() and (path.is_file() or path.is_dir()), 'controller-addons-setup-member:' + relative)
        name = safe_path(setup['folder'] + '/' + relative)
        members[name] = path.read_bytes() if path.is_file() else None
    toc = setup['folder'] + '/' + setup['folder'] + '.toc'
    require(isinstance(members.get(toc), bytes) and b'## Interface: 30300' in members[toc], 'controller-addons-setup-toc')
    return members


def notice(lock: dict, setup_files: dict) -> bytes:
    pin = lock['consolePort']
    lines = [
        'Esteria controller AddOns',
        '',
        'ConsolePortLK %s' % pin['version'],
        '  Folders: %s' % ', '.join(pin['folders']),
        '  Source: https://github.com/%s (tag %s, commit %s)' % (pin['repository'], pin['tag'], pin['commit']),
        '  Packaged input: %s' % pin['url'],
        '    %d bytes, SHA-256 %s' % (pin['bytes'], pin['sha256']),
        '  %s' % pin['note'],
        '  Copyright (c) 2015 Sebastian Lindfors; copyright (c) 2025 Leandro Araujo Viana.',
        '  Licensed under the Artistic License 2.0; the full text is %s.' % pin['licenseFile'],
        '  Distributed unmodified (the Standard Version), as its license permits.',
        '',
        'Esteria Controller Setup (%s)' % lock['setup']['folder'],
        '  Part of Esteria for Android (https://github.com/Russianranger/esteria_android), %s.' % lock['setup']['license'],
        '  It is a separate AddOn and does not modify ConsolePort. Files:',
    ]
    lines += ['    %s  %d bytes  SHA-256 %s' % (name, pin_value['bytes'], pin_value['sha256']) for name, pin_value in sorted(setup_files.items())]
    return ('\n'.join(lines) + '\n').encode()


def tar_gz(members: dict[str, bytes | None]) -> bytes:
    raw = io.BytesIO()
    with tarfile.open(fileobj=raw, mode='w', format=tarfile.GNU_FORMAT) as archive:
        for name in sorted(members, key=lambda item: item + '/' if members[item] is None else item):
            content = members[name]
            info = tarfile.TarInfo(name)
            info.uid = info.gid = 0
            info.uname = info.gname = ''
            info.mtime = 0
            if content is None:
                info.type, info.mode = tarfile.DIRTYPE, 0o755
                archive.addfile(info)
            else:
                info.type, info.mode, info.size = tarfile.REGTYPE, 0o644, len(content)
                archive.addfile(info, io.BytesIO(content))
    return gzip.compress(raw.getvalue(), compresslevel=9, mtime=0)


def build(output: Path, source: Path | None = None, root: Path = ROOT, lock_path: Path = LOCK) -> dict:
    require(not output.exists() or (output.is_dir() and not any(output.iterdir())), 'controller-addons-output-not-empty')
    raw, lock = load_lock(lock_path)
    members = zip_members(release_asset(lock, source), lock)
    setup = setup_members(lock, root)
    folder = lock['setup']['folder']
    setup_files = {name: identity(content) for name, content in setup.items() if isinstance(content, bytes)}
    members.update(setup)
    require('NOTICE.txt' not in members, 'controller-addons-notice-collision')
    members['NOTICE.txt'] = notice(lock, setup_files)
    for name in members:
        require(len(name.encode()) <= MAX_PATH, 'controller-addons-path-length:' + name)
    archive = tar_gz(members)
    files = {name: content for name, content in members.items() if isinstance(content, bytes)}
    pin = lock['consolePort']
    required = {name: identity(files[name]) for name in
                ['NOTICE.txt', pin['licenseFile'], 'ConsolePort/ConsolePort.toc', *sorted(setup_files)]}
    descriptor = dict(
        formatVersion=1, scope='esteria-controller-addons', profile='esteria-custom',
        label='ConsolePortLK %s' % pin['version'], lockSha256=sha256(raw), consolePort=pin,
        setup=dict(folder=folder, license=lock['setup']['license'], files=setup_files),
        folders=[*pin['folders'], folder], guestMount=GUEST_MOUNT,
        archive=dict(file=ARCHIVE, **identity(archive)),
        entries=len(members), fileBytes=sum(len(content) for content in files.values()),
        limits=dict(entries=MAX_ENTRIES, memberBytes=MAX_MEMBER, fileBytes=MAX_TOTAL, pathBytes=MAX_PATH, metadataBytes=METADATA_BYTES),
        requiredFiles=required, androidRuntimeQualified=False, gameplayQualified=False)
    output.mkdir(parents=True, exist_ok=True)
    (output / ARCHIVE).write_bytes(archive)
    (output / DESCRIPTOR).write_bytes(encoded(descriptor))
    return dict(descriptor=identity(encoded(descriptor)), archive=descriptor['archive'], entries=descriptor['entries'],
                fileBytes=descriptor['fileBytes'], folders=descriptor['folders'], lockSha256=descriptor['lockSha256'])


def java_manifest(directory: Path) -> str:
    """The plan as tests/ServerArchiveInstallReference.java reads it (the app builds the same plan)."""
    raw = (directory / DESCRIPTOR).read_bytes()
    descriptor = json.loads(raw)
    require(raw == encoded(descriptor) and descriptor['scope'] == 'esteria-controller-addons', 'controller-addons-descriptor')
    limits = descriptor['limits']
    archive = descriptor['archive']
    rows = ['\t'.join(map(str, ['P', 'esteria-controller-addons', sha256(raw), archive['file'], archive['bytes'], archive['sha256'],
                                 descriptor['entries'], descriptor['fileBytes'], limits['entries'], limits['memberBytes'],
                                 limits['fileBytes'], limits['pathBytes'], limits['metadataBytes']]))]
    rows += ['\t'.join(map(str, ['F', name, pin['bytes'], pin['sha256'], 0, 0])) for name, pin in sorted(descriptor['requiredFiles'].items())]
    return '\n'.join(rows) + '\n'


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest='command', required=True)
    command = commands.add_parser('build', help='build the controller AddOn bundle')
    command.add_argument('--output', type=Path, required=True)
    command.add_argument('--input', type=Path, help='the pinned release asset, already downloaded')
    command = commands.add_parser('java-manifest', help='print the install plan for tests/ServerArchiveInstallReference.java')
    command.add_argument('--bundle', type=Path, required=True)
    args = parser.parse_args(argv)
    if args.command == 'java-manifest':
        sys.stdout.write(java_manifest(args.bundle))
        return 0
    result = build(args.output, args.input)
    print(json.dumps(result, sort_keys=True, indent=2))
    return 0


if __name__ == '__main__':
    sys.exit(main())
