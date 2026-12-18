#!/usr/bin/env python3
"""Package the Esteria profile's compiled server into install-only archives.

Inputs are the install tree of the esteria-profile-server workflow, the exact server checkout
pinned by profiles/esteria/sources.lock.json and that workflow's protocol report. Outputs:

- server-programs-runtime-arm64.tar.gz: stripped authserver, worldserver and dbimport, their
  .conf.dist files, module configuration templates, notices and build provenance;
- server-extractors-runtime-arm64.tar.gz: the four stripped map tools;
- server-content.tar.gz: the SQL the Esteria install uses (data/sql base, updates, custom and archive,
  every module's data/sql, the unpacked Manastorm item rows), the Eluna scripts the Esteria
  image installs, and the Esteria server DBC bundle with its manifest;
- server-debug-arm64.tar.gz: the separated debug information (a companion, not for the APK);
- profile-bundle.json: identities of everything above.

This follows EsteriaWoW's own image recipe (apps/docker/Dockerfile, compose.server.yml): dbimport
applies every update once, the servers run with updates disabled. Archives hold regular files only,
with normalized tar and gzip metadata. Nothing here runs SQL or a game server; with --smoke the
stripped programs are run once with --version on the native ARM64 build host.
"""
from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))
import fetch_sources  # noqa: E402

PROFILE = 'esteria-custom'
PROGRAMS = ('authserver', 'worldserver', 'dbimport')
EXTRACTORS = ('map_extractor', 'vmap4_extractor', 'vmap4_assembler', 'mmaps_generator')
AARCH64 = 183
# The directories AzerothCore's updater includes (updates_include): released, pending, custom and archived.
SQL_ROOTS = ('data/sql/base', 'data/sql/updates', 'data/sql/custom', 'data/sql/archive')
LUA_SOURCE = 'modules/mod-worgoblin-high-elf/lua_scripts'
MANASTORM = 'data/server/manastorm'
MANASTORM_ITEMS = 'modules/mod-manastorm-endless/data/sql/db-world/base/0000_manastorm_items.sql'
DBC_BUNDLE = 'data/server'
CONTENT_INVENTORY = 'metadata/content-inventory.json'
NOTICE_NAMES = re.compile(r'^(LICEN[CS]E|COPYING|NOTICE|AUTHORS)(\.[A-Za-z0-9]+)?$', re.I)
MAX_FILE = 256 << 20  # a file the device installs
MAX_DEBUG_FILE = 8 << 30  # split debug information, kept as an artifact and never installed


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def identity(path: Path) -> dict:
    digest, count = hashlib.sha256(), 0
    with path.open('rb') as stream:
        while block := stream.read(1 << 20):
            digest.update(block); count += len(block)
    return dict(bytes=count, sha256=digest.hexdigest())


def safe(name: str) -> str:
    parts = PurePosixPath(name).parts
    require(name and not name.startswith('/') and '..' not in parts and '\\' not in name and
            len(name.encode()) <= 512 and all(32 <= ord(c) < 127 for c in name), f'unsafe archive path {name!r}')
    return name


def elf_machine(path: Path) -> int:
    with path.open('rb') as stream:
        header = stream.read(20)
    require(len(header) == 20 and header[:4] == b'\x7fELF' and header[4] == 2 and header[5] == 1, f'{path.name}: not a 64-bit little-endian ELF')
    return int.from_bytes(header[18:20], 'little')


def split_debug(original: Path, stripped: Path, debug: Path, objcopy: str) -> None:
    subprocess.run([objcopy, '--only-keep-debug', str(original), str(debug)], check=True)
    subprocess.run([objcopy, '--strip-debug', '--add-gnu-debuglink=' + str(debug), str(original), str(stripped)], check=True)
    require(elf_machine(stripped) == AARCH64 and elf_machine(debug) == AARCH64, f'{original.name}: strip changed the machine')


def regular_files(root: Path):
    for path in sorted(root.rglob('*')):
        if path.is_symlink():
            raise ValueError(f'links are not packaged: {path}')
        if path.is_file():
            yield path


def write_archive(output: Path, files: dict[str, Path], executable=lambda name: False, maximum: int | None = None) -> dict:
    """files maps archive names to source paths. Returns the inventory."""
    maximum = MAX_FILE if maximum is None else maximum
    inventory, total = {}, 0
    with output.open('xb') as raw:
        with gzip.GzipFile(filename='', fileobj=raw, mode='wb', mtime=0, compresslevel=6) as compressed:
            with tarfile.open(fileobj=compressed, mode='w|', format=tarfile.GNU_FORMAT) as archive:
                for name in sorted(files):
                    source = files[name]; safe(name)
                    row = identity(source)
                    require(row['bytes'] <= maximum, f'{name}: file too large')
                    row['mode'] = 0o555 if executable(name) else 0o444
                    info = tarfile.TarInfo(name)
                    info.size, info.mode, info.uid, info.gid, info.mtime, info.uname, info.gname = row['bytes'], row['mode'], 0, 0, 0, '', ''
                    with source.open('rb') as stream:
                        archive.addfile(info, stream)
                    require(identity(source) == {k: row[k] for k in ('bytes', 'sha256')}, f'{name}: changed while packaged')
                    if executable(name):
                        row['elfMachine'] = elf_machine(source)
                    inventory[name] = row; total += row['bytes']
        raw.flush(); os.fsync(raw.fileno())
    verify_archive(output, inventory)
    return dict(archive=dict(identity(output), file=output.name), entries=len(inventory), fileBytes=total, files=inventory)


def verify_archive(path: Path, inventory: dict) -> None:
    seen = {}
    with path.open('rb') as raw, gzip.GzipFile(fileobj=raw, mode='rb') as compressed, \
            tarfile.open(fileobj=compressed, mode='r|') as archive:
        for member in archive:
            require(member.isreg() and member.uid == member.gid == member.mtime == 0 and member.name not in seen,
                    f'{member.name}: unexpected archive member')
            digest, count = hashlib.sha256(), 0
            with archive.extractfile(member) as stream:
                while block := stream.read(1 << 20):
                    digest.update(block); count += len(block)
            seen[member.name] = dict(bytes=count, sha256=digest.hexdigest(), mode=member.mode)
    require({n: dict(bytes=r['bytes'], sha256=r['sha256'], mode=r['mode']) for n, r in inventory.items()} == seen,
            f'{path.name}: archive readback differs from its inventory')


def notices(server: Path) -> dict[str, Path]:
    selected = {}
    for name in ('LICENSE', 'AUTHORS'):
        selected['notices/EsteriaWoW/' + name] = server / name
    for module in sorted((server / 'modules').iterdir()):
        if module.is_dir():
            for path in sorted(module.iterdir()):
                if path.is_file() and NOTICE_NAMES.match(path.name):
                    selected[f'notices/modules/{module.name}/{path.name}'] = path
    eluna = server / 'src/server/game/LuaEngine'
    for path in sorted(eluna.iterdir()) if eluna.is_dir() else []:
        if path.is_file() and NOTICE_NAMES.match(path.name):
            selected['notices/Eluna/' + path.name] = path
    for name, path in selected.items():
        require(path.is_file() and path.stat().st_size > 0, f'missing notice {name}')
    return selected


# dbimport loads its configuration before it looks at --version; only --help exits first
# (src/tools/dbimport/Main.cpp). The servers answer --version before any configuration.
SMOKE_ARGUMENTS = {'dbimport': '--help'}


def smoke(program: Path) -> dict:
    argument = SMOKE_ARGUMENTS.get(program.name, '--version')
    result = subprocess.run([str(program), argument], capture_output=True, text=True, timeout=60,
                            cwd=program.parent, env=dict(os.environ, LANG='C'))
    output = (result.stdout + result.stderr).strip()
    require(result.returncode == 0 and output, f'{program.name} {argument} failed: {result.returncode} {output[:400]}')
    return dict(argument=argument, exitCode=result.returncode, output=output[:2000])


def content_files(server: Path, work: Path) -> tuple[dict[str, Path], dict]:
    selected = {}
    for top in SQL_ROOTS:
        base = server / top
        if base.is_dir():
            for path in regular_files(base):
                if path.suffix.lower() == '.sql':
                    selected[path.relative_to(server).as_posix()] = path
    modules = 0
    for module in sorted((server / 'modules').iterdir()):
        sql = module / 'data/sql'
        if module.is_dir() and sql.is_dir():
            modules += 1
            for path in regular_files(sql):
                if path.suffix.lower() == '.sql':
                    selected[path.relative_to(server).as_posix()] = path
    # Manastorm: Esteria's image verifies the shipped rows, then unpacks them as module base SQL.
    manastorm = server / MANASTORM
    sums = {}
    for line in (manastorm / 'SHA256SUMS').read_text().splitlines():
        if line.strip():
            digest, name = line.split(None, 1); sums[name.strip().lstrip('*')] = digest
    for name, digest in sums.items():
        require(identity(manastorm / name)['sha256'] == digest, f'Manastorm {name} checksum differs')
    unpacked = work / 'manastorm-items.sql'
    with gzip.open(manastorm / 'items-20261117.sql.gz', 'rb') as source, unpacked.open('xb') as target:
        shutil.copyfileobj(source, target)
    selected[MANASTORM_ITEMS] = unpacked
    for name in ('Manastorm.dbc', 'SHA256SUMS', 'README.md'):
        selected[f'{MANASTORM}/{name}'] = manastorm / name
    # Eluna scripts exactly as the Esteria image installs them.
    lua = server / LUA_SOURCE
    for path in regular_files(lua):
        selected['lua_scripts/' + path.relative_to(lua).as_posix()] = path
    # Server DBC snapshot and its manifest; the archive hash and each file hash are pinned there.
    manifest = json.loads((server / DBC_BUNDLE / 'manifest.json').read_text())
    require(manifest.get('schema') == 1 and isinstance(manifest.get('files'), dict) and manifest.get('mmap_version') == 20,
            'unexpected Esteria server data manifest')
    dbc = server / DBC_BUNDLE / manifest['dbc_archive']
    require(identity(dbc)['sha256'] == manifest['sha256'], 'Esteria DBC archive checksum differs')
    with tarfile.open(dbc) as bundle:
        members = {m.name: m for m in bundle.getmembers() if m.isfile()}
    require(set(members) == set(manifest['files']), 'Esteria DBC archive members differ from its manifest')
    for name in ('manifest.json', 'README.md', manifest['dbc_archive']):
        selected[f'{DBC_BUNDLE}/{name}'] = server / DBC_BUNDLE / name
    summary = dict(sqlFiles=sum(1 for n in selected if n.endswith('.sql')), modulesWithSql=modules,
                   luaFiles=sum(1 for n in selected if n.startswith('lua_scripts/')),
                   dbcSnapshot=manifest['snapshot'], dbcFiles=len(manifest['files']), mmapVersion=manifest['mmap_version'],
                   pendingWorldUpdates=sum(1 for n in selected if n.startswith('data/sql/updates/pending_db_world/')))
    return selected, summary


def build(install: Path, server: Path, lock_path: Path, protocol: Path, build_run: str, output: Path,
          objcopy: str = 'objcopy', run_smoke: bool = False) -> dict:
    lock = fetch_sources.load_lock(lock_path)
    revision = subprocess.check_output(['git', '-C', str(server), 'rev-parse', 'HEAD'], text=True).strip()
    require(revision == lock['sources']['server']['commit'], 'server checkout differs from the profile lock')
    require(re.fullmatch(r'[0-9]+\.[0-9]+', build_run), 'build run id and attempt required')
    report = json.loads(protocol.read_text())
    require(report.get('status') == 'passed' and report.get('quest_slots') == lock['compatibility']['quest_log_slots'],
            'paired protocol report must pass at the profile quest capacity')
    require(identity(install / 'sources.lock.json') == identity(lock_path), 'install was built from another lock')
    require(not output.exists(), 'output exists')
    output.mkdir(parents=True)
    work = Path(tempfile.mkdtemp(prefix='esteria-bundle-', dir=output.parent))
    try:
        programs, pairs, smokes = {}, {}, {}
        for name in PROGRAMS:
            original = install / 'bin' / name
            require(original.is_file() and elf_machine(original) == AARCH64, f'{name}: native ARM64 program required')
            stripped, debug = work / name, work / (name + '.debug')
            split_debug(original, stripped, debug, objcopy)
            programs['bin/' + name] = stripped
            pairs[name] = dict(original=identity(original), stripped=identity(stripped), debug=identity(debug))
            for conf in (install / 'etc' / (name + '.conf.dist'),):
                require(conf.is_file(), f'{conf.name} missing')
                programs['etc/' + conf.name] = conf
            if run_smoke:
                smokes[name] = smoke(stripped)
        modules = install / 'etc/modules'
        for path in regular_files(modules) if modules.is_dir() else []:
            programs['etc/modules/' + path.relative_to(modules).as_posix()] = path
        programs.update(notices(server))
        provenance = work / 'provenance'; provenance.mkdir()
        for name in ('build-packages.txt', 'build-host.txt'):
            shutil.copyfile(install / name, provenance / name)
        shutil.copyfile(lock_path, provenance / 'sources.lock.json')
        shutil.copyfile(protocol, provenance / 'protocol.json')
        (provenance / 'native-version.json').write_text(json.dumps(dict(
            scope='stripped-programs-version-entry-on-native-arm64-build-host', checked=run_smoke, programs=smokes), indent=2) + '\n')
        for path in sorted(provenance.iterdir()):
            programs['provenance/' + path.name] = path
        bundle = {}
        bundle['programs'] = write_archive(output / 'server-programs-runtime-arm64.tar.gz', programs, lambda n: n.startswith('bin/'))
        extractors = {}
        for name in EXTRACTORS:
            original = install / 'bin' / name
            if original.is_file():
                stripped, debug = work / name, work / (name + '.debug')
                split_debug(original, stripped, debug, objcopy)
                extractors['bin/' + name] = stripped
                pairs[name] = dict(original=identity(original), stripped=identity(stripped), debug=identity(debug))
        require(set(extractors) == {'bin/' + n for n in EXTRACTORS}, 'all four map tools are required')
        # The navigation generator's own configuration. EsteriaWoW tunes tiles of its seamless seas
        # (per-tile maxSimplificationError, a53fb1b5), which the stock map tools' configuration lacks.
        navigation_config = server / 'src/tools/mmaps_generator/mmaps-config.yaml'
        require(navigation_config.is_file(), 'the server source has no mmaps-config.yaml')
        extractors['etc/mmaps-config.yaml'] = navigation_config
        extractors.update({n: p for n, p in notices(server).items() if n.startswith('notices/EsteriaWoW/')})
        bundle['extractors'] = write_archive(output / 'server-extractors-runtime-arm64.tar.gz', extractors, lambda n: n.startswith('bin/'))
        content, summary = content_files(server, work)
        content['notices/EsteriaWoW/LICENSE'] = server / 'LICENSE'
        # The installer pins at most 512 files; the archive hash covers every byte, and this inventory
        # inside it lets the guest recheck the installed content file by file.
        listing = {name: identity(path) for name, path in sorted(content.items())}
        inventory_path = work / 'content-inventory.json'
        inventory_path.write_text(json.dumps(dict(formatVersion=1, scope='esteria-profile-content-inventory',
                                                  serverRevision=revision, files=listing), sort_keys=True) + '\n')
        content[CONTENT_INVENTORY] = inventory_path
        bundle['content'] = write_archive(output / 'server-content.tar.gz', content)
        bundle['content']['summary'] = summary
        bundle['content']['required'] = {name: bundle['content']['files'][name]
                                         for name in (CONTENT_INVENTORY, DBC_BUNDLE + '/manifest.json')}
        debug = {f'debug/{n}.debug': work / (n + '.debug') for n in PROGRAMS + EXTRACTORS}
        bundle['debug'] = write_archive(output / 'server-debug-arm64.tar.gz', debug, maximum=MAX_DEBUG_FILE)
        descriptor = dict(formatVersion=1, scope='esteria-profile-server-bundle', profile=PROFILE,
            serverRevision=revision, clientRevision=lock['sources']['client']['commit'],
            sourceLockSha256=identity(lock_path)['sha256'], compatibility=lock['compatibility'], buildRun=build_run,
            sqlPolicy='esteria-image-dbimport-all-updates', programPairs=pairs,
            archives={key: {k: value[k] for k in ('archive', 'entries', 'fileBytes')} |
                      {'requiredFiles': value.get('required', value['files'])} |
                      ({'summary': value['summary']} if 'summary' in value else {})
                      for key, value in bundle.items() if key != 'debug'},
            debugArchive={k: bundle['debug'][k] for k in ('archive', 'entries', 'fileBytes')},
            nativeVersionChecked=run_smoke, androidRuntimeQualified=False, sqlExecuted=False, gameplayQualified=False)
        (output / 'debug-inventory.json').write_text(json.dumps(bundle['debug']['files'], indent=1, sort_keys=True) + '\n')
        (output / 'profile-bundle.json').write_text(json.dumps(descriptor, indent=2, sort_keys=True) + '\n')
        return descriptor
    finally:
        shutil.rmtree(work, ignore_errors=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--install', type=Path, required=True)
    parser.add_argument('--server', type=Path, required=True)
    parser.add_argument('--lock', type=Path, default=ROOT / 'profiles/esteria/sources.lock.json')
    parser.add_argument('--protocol', type=Path, required=True)
    parser.add_argument('--build-run', required=True)
    parser.add_argument('--objcopy', default='objcopy')
    parser.add_argument('--smoke', action='store_true')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    try:
        descriptor = build(args.install.resolve(), args.server.resolve(), args.lock.resolve(), args.protocol.resolve(),
                           args.build_run, args.output.absolute(), args.objcopy, args.smoke)
    except (ValueError, OSError, subprocess.CalledProcessError, tarfile.TarError, json.JSONDecodeError) as error:
        print(f'Esteria profile bundle failed: {error}', file=sys.stderr)
        return 1
    print(json.dumps({k: descriptor[k] for k in ('serverRevision', 'clientRevision', 'archives')}, indent=1))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
