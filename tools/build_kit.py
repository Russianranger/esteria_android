#!/usr/bin/env python3
"""Assemble and check AzeRRothMulti build kits.

A build kit is everything an on-device server build reads, and nothing it may fetch later:

- environment/  the build environment root: the server runtime's pinned Ubuntu 24.04 base
                image and snapshot plus the compiler and development packages
                (runtime/build-environment/Dockerfile), exported and normalized like the server runtime;
- source/       the pristine source of the exact pinned commits (the subset the build
                compiles) and the pinned patches, applied on the device;
- downloads/    files the source's CMake declares as downloads (FetchContent), fetched once
                here and checked against the hash the source itself declares;
- recipe/       the build configuration as plain text files the guest script reads;
- kit.json      every file with its size and SHA-256, the environment's install plan and
                the source pins. The app ships kit.json and checks an imported kit against it.

Phase 1 has one kit: Esteria's pinned server (profiles/esteria/sources.lock.json). This tool
runs no downloaded code; the CI workflow builds and runs the image separately.
"""
import argparse
import gzip
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import struct
import subprocess
import tarfile
import tempfile
from urllib.request import Request, urlopen

try:
    from . import prepare_runtime as archives
    from . import package_server_runtime as server_runtime
    from . import provider_server_runtime as server_provider
    from . import fetch_sources
    from . import server_profile_sources
except ImportError:
    import prepare_runtime as archives
    import package_server_runtime as server_runtime
    import provider_server_runtime as server_provider
    import fetch_sources
    import server_profile_sources

require = archives.require
ROOT = Path(__file__).resolve().parents[1]
GUEST = ROOT / 'app/src/main/assets/build-kit/guest'
KIT_ASSETS = ROOT / 'app/src/main/assets/build-kit/kits'
SERVER_LOCK = ROOT / 'profiles/esteria/sources.lock.json'
FORMAT = 1
ENVIRONMENT_ARCHIVE = 'build-environment-arm64.tar.gz'
MARKER = 'etc/azerrothmulti/build-environment.json'
# Boost headers alone are about 15,000 files; the image stays well inside these bounds.
ENVIRONMENT_LIMITS = dict(entries=100000, memberBytes=512 * 1024**2, fileBytes=6 * 1024**3, pathBytes=4096)
MAX_KIT_JSON = 512 * 1024
SHA256 = re.compile(r'[0-9a-f]{64}')
AARCH64 = 183

# Programs every build needs, by the path the build calls them; each resolves through the
# image's links to one regular ARM64 file whose size and hash the kit pins.
REQUIRED_TOOLS = ('usr/bin/cmake', 'usr/bin/ninja', 'usr/bin/patch', 'usr/bin/flock', 'usr/bin/sh',
                  'usr/bin/tar', 'usr/bin/gzip', 'usr/bin/gcc', 'usr/bin/g++', 'usr/bin/ld', 'usr/bin/as',
                  'usr/bin/readelf', 'usr/bin/sha256sum', 'usr/bin/sed', 'usr/bin/sleep',
                  # The no-network backstop every build step preloads (runtime/build-environment/azm-nonet.c).
                  'usr/lib/azm/azm-nonet.so')

# The Esteria recipe: CI's configuration (esteria-profile-server.yml) with -O2 code and no debug
# information, every compile and link behind the worker gate, and no network or git.
ESTERIA = dict(
    kit='esteria',
    label='Esteria server (EsteriaWoW)',
    profile='esteria-custom',
    family='azerothcore',
    # Top-level files and folders the build reads; everything else in the repository (data
    # exports, references, client assets) is not part of a server build.
    include=('CMakeLists.txt', 'PreLoad.cmake', 'acore.json', 'AUTHORS', 'LICENSE', 'README.md',
             'apps', 'conf', 'deps', 'env/dist', 'modules', 'src'),
    configure=(
        '-DCMAKE_BUILD_TYPE=RelWithDebInfo',
        '-DCMAKE_C_FLAGS_RELWITHDEBINFO=-O2 -DNDEBUG',
        '-DCMAKE_CXX_FLAGS_RELWITHDEBINFO=-O2 -DNDEBUG',
        '-DCMAKE_INSTALL_PREFIX=/work/stage',
        '-DCMAKE_C_COMPILER_LAUNCHER=/work/.azm/bin/azm-slot',
        '-DCMAKE_CXX_COMPILER_LAUNCHER=/work/.azm/bin/azm-slot',
        '-DCMAKE_C_LINKER_LAUNCHER=/work/.azm/bin/azm-slot',
        '-DCMAKE_CXX_LINKER_LAUNCHER=/work/.azm/bin/azm-slot',
        '-DSCRIPTS=static', '-DMODULES=static', '-DAPPS_BUILD=all', '-DTOOLS_BUILD=all',
        '-DELUNA=ON', '-DLUA_VERSION=lua52', '-DLUA_STATIC=ON', '-DNOPCH=1',
        '-DBUILD_TESTING=OFF',
        '-DGIT_EXECUTABLE=/work/.azm/bin/azm-revision',
        '-DFETCHCONTENT_FULLY_DISCONNECTED=ON',
    ),
    # CMake content names this configuration populates (LUA_VERSION=lua52); the kit provides
    # each one, so FetchContent never downloads. The other declarations stay listed in kit.json.
    fetch=('lua52',),
    outputs=(
        ('bin/authserver', 'program', '--version'),
        ('bin/worldserver', 'program', '--version'),
        ('bin/dbimport', 'program', '--help'),
        ('bin/map_extractor', 'program', ''),
        ('bin/vmap4_extractor', 'program', ''),
        ('bin/vmap4_assembler', 'program', ''),
        ('bin/mmaps_generator', 'program', ''),
        ('etc/authserver.conf.dist', 'file', ''),
        ('etc/worldserver.conf.dist', 'file', ''),
    ),
)

# The From the Ashes recipe (AZERROTHMULTI.md, "Phase 4 candidate: From the Ashes"): the Esteria
# configuration without Eluna's switch; FTA's Lua engine is the mod-ale module, whose own options
# (LUA_VERSION, LUA_STATIC) choose the same Lua 5.2 download. NPCBots are part of its core.
# FTA is written and built on Windows with precompiled headers: its custom scripts rely on
# ScriptPCH.h for their includes (Chat.h, SpellScript.h, GridNotifiers.h, PlayerScript.h, ...),
# so this recipe keeps AzerothCore's precompiled headers on (CI comparison run 49834759245).
# GCC 13 also makes -Wchanges-meaning an error, which MSVC never reports; FTA's modules
# (StatBooster, mod-pocket-pals) name members after their own types.
FTA_CONFIGURE = tuple(arg for arg in ESTERIA['configure'] if arg not in ('-DELUNA=ON', '-DNOPCH=1')) + (
    '-DCMAKE_CXX_FLAGS=-Wno-changes-meaning',)
FTA = dict(
    kit='fta',
    label='From the Ashes server (fta_server_android)',
    profile='fta',
    family='azerothcore',
    include=('CMakeLists.txt', 'PreLoad.cmake', 'acore.json', 'AUTHORS', 'LICENSE',
             'apps', 'conf', 'deps', 'env/dist', 'modules', 'src'),
    configure=FTA_CONFIGURE,
    fetch=('lua52',),
    outputs=ESTERIA['outputs'],
)

RECIPES = {'esteria': ESTERIA, 'fta': FTA}


def recipe_lock(name):
    """The source lock a recipe builds: profiles/<profile>/sources.lock.json."""
    return ROOT / 'profiles' / name / 'sources.lock.json'


# Files a server build never reads: client assets, data exports, archives and SQL (the database
# content ships with the profile). Anything larger than this, other than code, is data too.
EXCLUDED_SUFFIXES = frozenset((
    '.mpq', '.dbc', '.m2', '.skin', '.blp', '.7z', '.zip', '.rar', '.tar', '.gz', '.xz', '.bz2', '.lzma',
    '.csv', '.tsv', '.xlsx', '.sql', '.png', '.jpg', '.jpeg', '.gif', '.webp', '.bmp', '.tga', '.ico', '.psd',
    '.wav', '.mp3', '.ogg', '.mp4', '.webm', '.mov', '.avi', '.wmo', '.adt', '.wdt', '.anim', '.vmo', '.vmtree',
    '.vmtile', '.mmap', '.mmtile', '.blend', '.pdf', '.exe', '.dll', '.db', '.sqlite', '.log', '.ttf', '.otf',
    '.woff', '.woff2', '.svg', '.mdx'))
CODE_SUFFIXES = frozenset(('.c', '.cc', '.cpp', '.cxx', '.h', '.hh', '.hpp', '.hxx', '.inl', '.ipp', '.cmake', '.txt'))
LARGE_DATA_BYTES = 4 * 1024 * 1024


def encoded(value):
    return (json.dumps(value, indent=2, sort_keys=True) + '\n').encode()


def identity(path):
    path = Path(path)
    with archives.plain_file(path) as stream:
        size = os.fstat(stream.fileno()).st_size
        return dict(bytes=size, sha256=archives.hash_stream(stream, size))


def write_new(path, data):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('xb') as stream:
        stream.write(data)


# ---------------------------------------------------------------------------------------------
# Source
# ---------------------------------------------------------------------------------------------

def included(path, include):
    """True when a repository path belongs to the compile subset."""
    pure = PurePosixPath(path)
    if not any(path == root or path.startswith(root + '/') for root in include):
        return False
    parts = pure.parts
    if '.git' in parts:
        return False
    suffix = pure.suffix.lower()
    if suffix in EXCLUDED_SUFFIXES or suffix.startswith('.dbc'):
        return False
    # Module and server SQL is database content, which the profile ships separately.
    if 'sql' in parts and 'data' in parts:
        return False
    return True


def keep_member(name, size, include):
    """The compile subset: included paths, minus data files larger than code ever is."""
    if not included(name, include):
        return False
    return size <= LARGE_DATA_BYTES or PurePosixPath(name).suffix.lower() in CODE_SUFFIXES


def git_archive_members(checkout, include, prefix=''):
    """Pristine committed bytes of HEAD (patches in the work tree are ignored), streamed so a
    large repository is never held in memory; only the compile subset is kept.

    Returns (kept members, skipped file count, skipped bytes)."""
    process = subprocess.Popen(['git', '-C', str(checkout), 'archive', '--format=tar',
                                *(['--prefix=' + prefix] if prefix else []), 'HEAD'], stdout=subprocess.PIPE)
    members, skipped, skipped_bytes = [], 0, 0
    try:
        with tarfile.open(fileobj=process.stdout, mode='r|') as archive:
            for item in archive:
                if item.type in (tarfile.XGLTYPE, tarfile.XHDTYPE) or item.isdir():
                    archive.members.clear()
                    continue
                name = archives.member_path(item.name)
                if item.issym():
                    target = archives.link_target(name, item.linkname, False, 4096)
                    if keep_member(name, 0, include):
                        members.append((name, 'link', item.linkname, target, 0))
                    else:
                        skipped += 1
                elif item.isfile():
                    if keep_member(name, item.size, include):
                        payload = archive.extractfile(item).read()
                        require(len(payload) == item.size, 'truncated-source-member:' + name)
                        members.append((name, 'file', payload, None, item.mode & 0o111))
                    else:
                        skipped += 1
                        skipped_bytes += item.size
                else:
                    raise ValueError('unsupported-source-member:' + name)
                archive.members.clear()
    finally:
        process.stdout.close()
        require(process.wait() == 0, 'git-archive-failed')
    return members, skipped, skipped_bytes


def write_source_archive(members, output):
    """Deterministic GNU tar.gz: sorted names, zero times and owners, 0644/0755 modes."""
    names = set()
    directories = set()
    for name, *_ in members:
        require(name not in names, 'duplicate-source-member:' + name)
        names.add(name)
        directories.update(str(parent) for parent in PurePosixPath(name).parents if str(parent) != '.')
    require(not (names & directories), 'source-file-over-directory')
    count = total = 0
    with Path(output).open('xb') as raw, gzip.GzipFile(filename='', fileobj=raw, mode='wb', mtime=0) as compressed:
        with tarfile.open(fileobj=compressed, mode='w|', format=tarfile.GNU_FORMAT) as archive:
            for name in sorted(directories):
                info = tarfile.TarInfo(name)
                info.type, info.mode = tarfile.DIRTYPE, 0o755
                archive.addfile(info)
                count += 1
            for name, kind, payload, _target, executable in sorted(members):
                info = tarfile.TarInfo(name)
                if kind == 'link':
                    info.type, info.linkname, info.mode = tarfile.SYMTYPE, payload, 0o777
                    archive.addfile(info)
                else:
                    info.size, info.mode = len(payload), 0o755 if executable else 0o644
                    archive.addfile(info, io.BytesIO(payload))
                    total += len(payload)
                count += 1
    return count, total


def check_links(members):
    kept = {member[0] for member in members}
    for name, kind, _payload, target, _executable in members:
        if kind == 'link':
            require(target in kept or any(other.startswith(target + '/') for other in kept),
                    'source-link-outside-subset:' + name)


FETCH_DECLARE = re.compile(r'FetchContent_Declare\s*\((.*?)\)', re.S | re.I)
EXTERNAL_PROJECT = re.compile(r'ExternalProject_Add\s*\((.*?)\)', re.S | re.I)
FILE_DOWNLOAD = re.compile(r'file\s*\(\s*DOWNLOAD\s+([^\s)]+)', re.I)


def cmake_words(body):
    return re.findall(r'"[^"]*"|[^\s"]+', re.sub(r'#[^\n]*', '', body))


def scan_downloads(members):
    """Every download the source's CMake declares: name, URLs, hash and where it is declared."""
    declared = []
    for name, kind, payload, *_ in members:
        if kind != 'file' or not (name.endswith('CMakeLists.txt') or name.endswith('.cmake')
                                  or name.endswith('.cmake.in')):
            continue
        text = payload.decode('utf-8', 'replace')
        for pattern, form in ((FETCH_DECLARE, 'FetchContent'), (EXTERNAL_PROJECT, 'ExternalProject')):
            for match in pattern.finditer(text):
                words = [w.strip('"') for w in cmake_words(match.group(1))]
                if not words:
                    continue
                entry = dict(form=form, content=words[0], declaredIn=name,
                             line=text.count('\n', 0, match.start()) + 1)
                for key, field in (('URL', 'urls'), ('GIT_REPOSITORY', 'gitRepository'), ('GIT_TAG', 'gitTag'),
                                   ('URL_HASH', 'urlHash')):
                    if key in words:
                        index = words.index(key)
                        values = []
                        for word in words[index + 1:]:
                            if re.fullmatch(r'[A-Z][A-Z0-9_]+', word):
                                break
                            values.append(word)
                        entry[field] = values if field == 'urls' else ' '.join(values)
                declared.append(entry)
        for match in FILE_DOWNLOAD.finditer(text):
            declared.append(dict(form='file(DOWNLOAD)', content='', urls=[match.group(1).strip('"')], declaredIn=name,
                                 line=text.count('\n', 0, match.start()) + 1))
    return sorted(declared, key=lambda e: (e['declaredIn'], e['line']))


def git_text(checkout, *args):
    return subprocess.run(['git', '-C', str(checkout), *args], check=True, capture_output=True, text=True).stdout.strip()


def source(checkout, lock_path, output, recipe=ESTERIA):
    """Pristine subset of the pinned commits, the pinned patches and the revision answers."""
    checkout = Path(checkout).resolve()
    lock = server_profile_sources.load_lock(Path(lock_path))
    server = lock['sources']['server']
    require(git_text(checkout, 'rev-parse', 'HEAD') == server['commit'], 'checkout-is-not-the-pinned-commit')
    patches = fetch_sources.patch_inputs(server, Path(lock_path).parent)
    fetch_sources.verify_checkout(checkout, server, patches)
    output = Path(output)
    require(not output.exists(), 'source-output-exists')
    (output / 'patches').mkdir(parents=True)
    members, skipped, skipped_bytes = git_archive_members(checkout, recipe['include'])
    repositories = [dict(path='.', url=server['url'], commit=server['commit'])]
    for path, commit in sorted(server['submodules'].items()):
        require(git_text(checkout / path, 'rev-parse', 'HEAD') == commit, 'submodule-is-not-the-pinned-commit')
        more, more_skipped, more_bytes = git_archive_members(checkout / path, recipe['include'], prefix=path + '/')
        members.extend(more)
        skipped += more_skipped
        skipped_bytes += more_bytes
        gitmodules = git_text(checkout, 'config', '-f', '.gitmodules', '--get-regexp', r'submodule\..*\.url')
        url = next((line.split(' ', 1)[1] for line in gitmodules.splitlines()
                    if line.split(' ', 1)[0] == 'submodule.' + path + '.url'), '')
        repositories.append(dict(path=path, url=url, commit=commit))
    declared = scan_downloads(members)
    check_links(members)
    short = server['commit'][:8]
    archive_name = f"{recipe['kit']}-server-{short}-source.tar.gz"
    count, total = write_source_archive(members, output / archive_name)
    patch_rows = []
    for scope, path in patches:
        target = output / 'patches' / path.name
        shutil.copyfile(path, target)
        patch_rows.append(dict(file=path.name, directory=scope or '.', sha256=identity(target)['sha256']))
    revision = dict(
        describe=git_text(checkout, 'describe', '--long', '--match', '0.1', '--dirty=+', '--abbrev=12', '--always'),
        date=git_text(checkout, 'show', '-s', '--format=%ci'),
        branch=git_text(checkout, 'rev-parse', '--abbrev-ref', 'HEAD'))
    for value in revision.values():
        require(re.fullmatch(r'[A-Za-z0-9 :+._/-]{1,64}', value), 'unexpected-revision-answer')
    document = dict(formatVersion=FORMAT, scope='azerrothmulti-pristine-source-subset', archive=archive_name,
                    archiveIdentity=identity(output / archive_name), repositories=repositories,
                    include=list(recipe['include']), excludedSuffixes=sorted(EXCLUDED_SUFFIXES),
                    excludedSql='data/**/sql/**', largeDataBytes=LARGE_DATA_BYTES,
                    entries=count, fileBytes=total, skippedFiles=skipped, skippedBytes=skipped_bytes,
                    patches=patch_rows, revision=revision, declaredDownloads=declared)
    write_new(output / 'source.json', encoded(document))
    return document


# ---------------------------------------------------------------------------------------------
# Declared downloads
# ---------------------------------------------------------------------------------------------

def tar_top(path):
    tops = set()
    with tarfile.open(path, mode='r:gz') as archive:
        for item in archive:
            name = archives.member_path(item.name)
            tops.add(name.split('/', 1)[0])
            require(not item.issym() or archives.link_target(name, item.linkname, False, 4096), 'download-link')
    require(len(tops) == 1, 'download-must-unpack-to-one-folder')
    return tops.pop()


def downloads(source_json, output, recipe=ESTERIA, opener=urlopen):
    """Fetch each content this recipe populates once, checked against the source's own hash."""
    document = json.loads(Path(source_json).read_text())
    output = Path(output)
    require(not output.exists(), 'downloads-output-exists')
    output.mkdir(parents=True)
    provided = []
    for content in recipe['fetch']:
        matches = [d for d in document['declaredDownloads'] if d['form'] == 'FetchContent' and d['content'] == content]
        require(len(matches) == 1, 'fetch-content-not-declared-once:' + content)
        declared = matches[0]
        require(len(declared.get('urls', [])) == 1 and declared.get('urlHash', '').startswith('SHA256='),
                'fetch-content-needs-one-url-and-sha256:' + content)
        url, expected = declared['urls'][0], declared['urlHash'][len('SHA256='):].lower()
        require(url.startswith('https://') and SHA256.fullmatch(expected), 'fetch-content-url-or-hash:' + content)
        name = PurePosixPath(url).name
        require(re.fullmatch(r'[A-Za-z0-9._-]+\.tar\.gz', name), 'fetch-content-archive-name:' + content)
        with opener(Request(url, headers={'User-Agent': 'AzeRRothMulti-build-kit'}), timeout=120) as response:
            data = response.read(64 * 1024 * 1024 + 1)
        require(len(data) <= 64 * 1024 * 1024, 'fetch-content-too-large:' + content)
        require(hashlib.sha256(data).hexdigest() == expected, 'fetch-content-hash-differs:' + content)
        write_new(output / name, data)
        provided.append(dict(content=content, url=url, sha256=expected, bytes=len(data), file=name,
                             top=tar_top(output / name), declaredIn=declared['declaredIn'], line=declared['line']))
    write_new(output / 'downloads.json', encoded(dict(formatVersion=FORMAT, provided=provided)))
    return provided


# ---------------------------------------------------------------------------------------------
# Environment
# ---------------------------------------------------------------------------------------------

def index_archive(path, limits, capture=()):
    """Kinds, link targets and regular-file identities of a normalized archive; the bytes of
    the small files named in ``capture`` are kept under their name in ``captured``."""
    entries, captured = {}, {}
    with archives.plain_file(path) as stream, archives.bounded_tar(stream, limits) as archive:
        for item in archive:
            if item.name in ('.', './'):
                archive.members.clear()
                continue
            name = archives.member_path(item.name, limits['pathBytes'])
            if item.isdir():
                entries[name] = ('directory', None)
            elif item.issym():
                entries[name] = ('symlink', item.linkname)
            elif item.islnk():
                entries[name] = ('hardlink', archives.member_path(item.linkname, limits['pathBytes']))
            else:
                digest, head, content = archives.read_member(archive, item, capture=name in capture)
                entries[name] = ('file', dict(bytes=item.size, sha256=digest, head=head[:64]))
                if name in capture:
                    captured[name] = content
            archive.members.clear()
    return entries, captured


def resolve(entries, path, hops=40):
    """Resolve a guest path through directory and file symlinks inside the archive."""
    parts = PurePosixPath(path).parts
    current = []
    index = 0
    while index < len(parts):
        current.append(parts[index])
        name = '/'.join(current)
        kind, value = entries.get(name, (None, None))
        require(kind is not None, 'required-tool-missing:' + path)
        if kind == 'symlink':
            hops -= 1
            require(hops > 0, 'required-tool-link-loop:' + path)
            base = PurePosixPath(*current[:-1]) if len(current) > 1 else PurePosixPath('')
            target = value.lstrip('/') if value.startswith('/') else str(base / value)
            normalized = []
            for part in PurePosixPath(target).parts:
                if part == '..':
                    require(normalized, 'required-tool-link-escapes:' + path)
                    normalized.pop()
                elif part not in ('.', ''):
                    normalized.append(part)
            parts = tuple(normalized) + tuple(parts[index + 1:])
            current, index = [], 0
            continue
        if kind == 'hardlink':
            parts = tuple(PurePosixPath(value).parts) + tuple(parts[index + 1:])
            current, index = [], 0
            continue
        index += 1
    return '/'.join(current)


def elf_machine(head):
    if len(head) >= 20 and head[:6] == b'\x7fELF\x02\x01':
        return struct.unpack_from('<H', head, 18)[0]
    return None


def environment(export, packages_tsv, output):
    output = Path(output)
    require(not output.exists(), 'environment-output-exists')
    output.mkdir(parents=True)
    archive = output / ENVIRONMENT_ARCHIVE
    with archives.plain_file(export) as incoming, archive.open('xb') as outgoing:
        counts = server_runtime.repack(incoming, outgoing, ENVIRONMENT_LIMITS)
        outgoing.flush()
        os.fsync(outgoing.fileno())
    entries, captured = index_archive(archive, ENVIRONMENT_LIMITS, capture=(MARKER,))
    require(entries.get(MARKER, (None,))[0] == 'file' and MARKER in captured, 'build-environment-marker-missing')
    required = {}
    for tool in REQUIRED_TOOLS:
        target = resolve(entries, tool)
        kind, value = entries[target]
        require(kind == 'file' and elf_machine(value['head']) == AARCH64, 'required-tool-not-arm64:' + tool)
        required[target] = dict(bytes=value['bytes'], sha256=value['sha256'], elfMachine=AARCH64, elfClass=2)
    compilers = [name for name, (kind, value) in entries.items() if kind == 'file'
                 and re.fullmatch(r'usr/libexec/gcc/aarch64-linux-gnu/[0-9]+/cc1(plus)?', name)]
    require(len(compilers) == 2, 'compiler-proper-not-found')
    for name in compilers:
        value = entries[name][1]
        require(elf_machine(value['head']) == AARCH64, 'compiler-not-arm64')
        required[name] = dict(bytes=value['bytes'], sha256=value['sha256'], elfMachine=AARCH64, elfClass=2)
    marker = json.loads(captured[MARKER])
    require(marker.get('scope') == 'azerrothmulti-build-environment' and marker.get('networkDuringBuilds') is False,
            'build-environment-marker-scope')
    contract = dict(markerPath=MARKER, marker=marker, metadataFiles=['usr/lib/os-release'], components=required,
                    archiveEntries=counts['entries'], archiveFileBytes=counts['fileBytes'], limits=ENVIRONMENT_LIMITS)
    with archives.plain_file(archive) as stream:
        audit = archives.inspect_archive(stream, contract)
    os_release = audit['metadata']['usr/lib/os-release']
    require('ID=ubuntu' in os_release and 'VERSION_ID="24.04"' in os_release, 'build-environment-distribution')
    copies, copy_bytes, member = server_provider.hardlink_budget(archive, ENVIRONMENT_LIMITS)
    physical = counts['fileBytes'] + copy_bytes
    pin = identity(archive)
    limits = dict(entries=counts['entries'], memberBytes=member, fileBytes=max(member, physical), pathBytes=4096,
                  metadataBytes=16 * 1024**2)
    packages = []
    for line in Path(packages_tsv).read_text().splitlines():
        fields = line.split('\t')
        require(len(fields) == 3 and all(re.fullmatch(r'[A-Za-z0-9.+:~_-]+', f) for f in fields), 'invalid-package-row')
        packages.append(fields)
    names = {row[0]: row[1] for row in packages}
    require(names.get('libmysqlclient21') == '8.0.46-0ubuntu0.24.04.4', 'mysql-client-library-differs-from-runtime')
    document = dict(formatVersion=FORMAT, scope='azerrothmulti-build-environment-install-plan', packageKey='build-env-arm64',
                    archive=dict(pin, file=ENVIRONMENT_ARCHIVE), archiveEntries=counts['entries'],
                    archiveFileBytes=counts['fileBytes'], requiredFiles=required, limits=limits,
                    maximumHardLinkCopies=copies, maximumHardLinkCopyBytes=copy_bytes, maximumPhysicalFileBytes=physical,
                    freshSetupFreeBytes=pin['bytes'] + physical + limits['metadataBytes'] + 64 * 1024**2,
                    marker=marker, osRelease=os_release, packages=packages,
                    baseImage=marker['baseImage'], snapshot=marker['snapshot'],
                    inputEntries=counts['inputEntries'], omittedEntries=counts['omittedEntries'])
    write_new(output / 'environment.json', encoded(document))
    return document


# ---------------------------------------------------------------------------------------------
# Recipe and kit
# ---------------------------------------------------------------------------------------------

def recipe_files(source_document, provided, recipe=ESTERIA):
    configure = list(recipe['configure'])
    fetch_rows = []
    for item in provided:
        configure.append('-DFETCHCONTENT_SOURCE_DIR_' + item['content'].upper() + '=/work/deps/' + item['top'])
        fetch_rows.append('\t'.join((item['content'], item['file'], item['top'])))
    for arg in configure:
        require('\n' not in arg and arg.startswith('-D'), 'invalid-configure-argument')
    revision = source_document['revision']
    files = {
        'recipe/source.name': source_document['archive'] + '\n',
        'recipe/patches.list': ''.join(f"{row['directory']}\t{row['file']}\n" for row in source_document['patches']),
        'recipe/fetch.list': ''.join(row + '\n' for row in fetch_rows),
        'recipe/configure.args': ''.join(arg + '\n' for arg in configure),
        'recipe/outputs.list': ''.join('\t'.join(row) + '\n' for row in recipe['outputs']),
        'recipe/revision.env': ''.join(f"{key}='{value}'\n" for key, value in (
            ('REV_DESCRIBE', revision['describe']), ('REV_DATE', revision['date']), ('REV_BRANCH', revision['branch']))),
    }
    return {name: text.encode() for name, text in files.items()}, configure


def kit_identity(files):
    lines = ''.join(f"{name}\t{pin['bytes']}\t{pin['sha256']}\n" for name, pin in sorted(files.items()))
    return hashlib.sha256(('azerrothmulti-build-kit-v1\n' + lines).encode()).hexdigest()


def assemble(environment_dir, source_dir, downloads_dir, output, recipe=ESTERIA, provenance=None):
    output = Path(output)
    require(not output.exists(), 'kit-output-exists')
    environment_dir, source_dir, downloads_dir = Path(environment_dir), Path(source_dir), Path(downloads_dir)
    environment_document = json.loads((environment_dir / 'environment.json').read_text())
    source_document = json.loads((source_dir / 'source.json').read_text())
    provided = json.loads((downloads_dir / 'downloads.json').read_text())['provided']
    stage = Path(tempfile.mkdtemp(prefix='.kit-', dir=output.parent))
    try:
        copies = {'environment/' + ENVIRONMENT_ARCHIVE: environment_dir / ENVIRONMENT_ARCHIVE,
                  'source/' + source_document['archive']: source_dir / source_document['archive']}
        for row in source_document['patches']:
            copies['source/patches/' + row['file']] = source_dir / 'patches' / row['file']
        for item in provided:
            copies['downloads/' + item['file']] = downloads_dir / item['file']
        files = {}
        for name, path in copies.items():
            target = stage / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, target)
            files[name] = identity(target)
        recipe_bytes, configure = recipe_files(source_document, provided, recipe)
        for name, data in recipe_bytes.items():
            write_new(stage / name, data)
            files[name] = dict(bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
        require(files['environment/' + ENVIRONMENT_ARCHIVE] == {k: environment_document['archive'][k] for k in ('bytes', 'sha256')},
                'environment-archive-differs-from-plan')
        require(files['source/' + source_document['archive']] == source_document['archiveIdentity'], 'source-archive-differs')
        for row in source_document['patches']:
            require(files['source/patches/' + row['file']]['sha256'] == row['sha256'], 'patch-differs')
        kit_id = kit_identity(files)
        server = next(r for r in source_document['repositories'] if r['path'] == '.')
        document = dict(
            formatVersion=FORMAT, scope='azerrothmulti-build-kit', kit=recipe['kit'], kitId=kit_id,
            label=recipe['label'] + ' ' + server['commit'][:8], profile=recipe['profile'], family=recipe['family'],
            files=files,
            environment={k: v for k, v in environment_document.items() if k != 'packages'},
            packages=environment_document['packages'],
            source={k: v for k, v in source_document.items() if k not in ('declaredDownloads', 'archiveIdentity')},
            downloads=dict(declared=source_document['declaredDownloads'], provided=provided),
            recipe=dict(configure=configure, outputs=[list(row) for row in recipe['outputs']],
                        guestScripts={p.name: identity(p) for p in sorted(GUEST.iterdir())}),
            networkDuringBuilds=False, provenance=provenance or {})
        data = encoded(document)
        require(len(data) <= MAX_KIT_JSON, 'kit-json-too-large')
        write_new(stage / 'kit.json', data)
        os.rename(stage, output)
        return document
    finally:
        if stage.exists():
            shutil.rmtree(stage)


def verify(kit_dir, expected_kit_json=None):
    """Every file kit.json lists, with its size and hash, and nothing else."""
    kit_dir = Path(kit_dir)
    raw = (kit_dir / 'kit.json').read_bytes()
    require(len(raw) <= MAX_KIT_JSON, 'kit-json-too-large')
    if expected_kit_json is not None:
        require(raw == Path(expected_kit_json).read_bytes(), 'kit-json-differs-from-the-pinned-kit')
    document = json.loads(raw)
    require(document.get('formatVersion') == FORMAT and document.get('scope') == 'azerrothmulti-build-kit', 'not-a-build-kit')
    present = {str(p.relative_to(kit_dir)) for p in kit_dir.rglob('*') if p.is_file()} - {'kit.json'}
    require(present == set(document['files']), 'kit-file-set-differs')
    for name, pin in document['files'].items():
        require(identity(kit_dir / name) == pin, 'kit-file-differs:' + name)
    require(kit_identity(document['files']) == document['kitId'], 'kit-identity-differs')
    return dict(kitId=document['kitId'], files=len(document['files']),
                bytes=sum(pin['bytes'] for pin in document['files'].values()))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest='command', required=True)
    c = commands.add_parser('environment', help='normalize the exported build image')
    c.add_argument('--docker-export', type=Path, required=True)
    c.add_argument('--packages', type=Path, required=True, help='dpkg-query -W rows: package TAB version TAB arch')
    c.add_argument('--output', type=Path, required=True)
    c = commands.add_parser('source', help='pristine subset of the pinned checkout')
    c.add_argument('--checkout', type=Path, required=True)
    c.add_argument('--lock', type=Path, help="default: the recipe's profiles/<recipe>/sources.lock.json")
    c.add_argument('--output', type=Path, required=True)
    c.add_argument('--recipe', choices=sorted(RECIPES), default='esteria')
    c = commands.add_parser('downloads', help='fetch the declared downloads this recipe populates')
    c.add_argument('--source-json', type=Path, required=True)
    c.add_argument('--output', type=Path, required=True)
    c.add_argument('--recipe', choices=sorted(RECIPES), default='esteria')
    c = commands.add_parser('assemble', help='lay out the kit and write kit.json')
    for name in ('environment', 'source', 'downloads', 'output'):
        c.add_argument('--' + name, type=Path, required=True)
    c.add_argument('--provenance', type=Path)
    c.add_argument('--recipe', choices=sorted(RECIPES), default='esteria')
    c = commands.add_parser('verify', help='check a kit folder against its kit.json')
    c.add_argument('--kit', type=Path, required=True)
    c.add_argument('--expected', type=Path)
    args = parser.parse_args()
    if args.command == 'environment':
        result = environment(args.docker_export, args.packages, args.output)
        result = {k: result[k] for k in ('archive', 'archiveEntries', 'archiveFileBytes', 'requiredFiles',
                                         'maximumPhysicalFileBytes', 'freshSetupFreeBytes')}
    elif args.command == 'source':
        result = source(args.checkout, args.lock or recipe_lock(args.recipe), args.output, RECIPES[args.recipe])
        result = {k: v for k, v in result.items() if k != 'declaredDownloads'}
    elif args.command == 'downloads':
        result = downloads(args.source_json, args.output, RECIPES[args.recipe])
    elif args.command == 'assemble':
        provenance = json.loads(args.provenance.read_text()) if args.provenance else None
        result = assemble(args.environment, args.source, args.downloads, args.output, RECIPES[args.recipe], provenance=provenance)
        result = dict(kitId=result['kitId'], files=result['files'])
    else:
        result = verify(args.kit, args.expected)
    print(json.dumps(result, indent=2, sort_keys=True))


if __name__ == '__main__':
    main()
