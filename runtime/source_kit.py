#!/usr/bin/env python3
"""Makes a build kit from a server's stored source, on the device.

The app's pinned kits are made by CI (tools/build_kit.py). This makes the same kind of folder from
the source archives in the vault, for any commit of any AzerothCore server, so a new version needs no
new app: the compile subset of the source and of the modules the recipe adds, the recipe's patches,
the declared downloads the toolchain kit carries, and the build configuration as plain text files the
guest script (azm-build) reads. The build environment itself stays in the toolchain kit, which every
server shares; kit.json names it.

Nothing from the source runs here. Its CMake files and three of its headers are read as text: for the
downloads it declares, the client layout it speaks and the map formats it reads.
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
import tarfile

if __package__:
    from . import server_recipe
    from .source_archive import SourceArchive
else:
    import server_recipe
    from source_archive import SourceArchive

FORMAT = 1
KIT_SCOPE, TOOLCHAIN_SCOPE = 'azerrothmulti-build-kit', 'azerrothmulti-toolchain-kit'
ENVIRONMENT = 'environment/'
# Top-level files and folders a server build reads; the rest of a repository (data exports,
# references, client files, tools) is not part of it. The same subset as tools/build_kit.py.
INCLUDE = ('CMakeLists.txt', 'PreLoad.cmake', 'acore.json', 'AUTHORS', 'LICENSE', 'README.md', 'apps', 'conf', 'deps', 'env/dist',
           'modules', 'src')
EXCLUDED_SUFFIXES = frozenset((
    '.mpq', '.dbc', '.m2', '.skin', '.blp', '.7z', '.zip', '.rar', '.tar', '.gz', '.xz', '.bz2', '.lzma',
    '.csv', '.tsv', '.xlsx', '.sql', '.png', '.jpg', '.jpeg', '.gif', '.webp', '.bmp', '.tga', '.ico', '.psd',
    '.wav', '.mp3', '.ogg', '.mp4', '.webm', '.mov', '.avi', '.wmo', '.adt', '.wdt', '.anim', '.vmo', '.vmtree',
    '.vmtile', '.mmap', '.mmtile', '.blend', '.pdf', '.exe', '.dll', '.db', '.sqlite', '.log', '.ttf', '.otf',
    '.woff', '.woff2', '.svg', '.mdx'))
CODE_SUFFIXES = frozenset(('.c', '.cc', '.cpp', '.cxx', '.h', '.hh', '.hpp', '.hxx', '.inl', '.ipp', '.cmake', '.txt'))
LARGE_DATA_BYTES = 4 << 20
MAX_TEXT, MAX_FILES, MAX_BYTES = 8 << 20, 200_000, 4 << 30

# What the build steps rely on (azm-build), for every server.
OPTIONS = (
    '-DCMAKE_BUILD_TYPE=RelWithDebInfo',
    '-DCMAKE_C_FLAGS_RELWITHDEBINFO=-O2 -DNDEBUG',
    '-DCMAKE_CXX_FLAGS_RELWITHDEBINFO=-O2 -DNDEBUG',
    '-DCMAKE_INSTALL_PREFIX=/work/stage',
    '-DCMAKE_C_COMPILER_LAUNCHER=/work/.azm/bin/azm-slot',
    '-DCMAKE_CXX_COMPILER_LAUNCHER=/work/.azm/bin/azm-slot',
    '-DCMAKE_C_LINKER_LAUNCHER=/work/.azm/bin/azm-slot',
    '-DCMAKE_CXX_LINKER_LAUNCHER=/work/.azm/bin/azm-slot',
    '-DSCRIPTS=static', '-DMODULES=static', '-DAPPS_BUILD=all', '-DTOOLS_BUILD=db-only',
    '-DBUILD_TESTING=OFF',
    '-DGIT_EXECUTABLE=/work/.azm/bin/azm-revision',
    '-DFETCHCONTENT_FULLY_DISCONNECTED=ON',
)
# For a recipe that names no options: AzerothCore's own defaults (precompiled headers on), the Lua its
# script engines ask for, and one GCC 13 error MSVC and Clang do not know (members named after a type).
DEFAULT_OPTIONS = ('-DELUNA=ON', '-DLUA_VERSION=lua52', '-DLUA_STATIC=ON', '-DCMAKE_CXX_FLAGS=-Wno-changes-meaning')
OUTPUTS = (('bin/authserver', 'program', '--version'), ('bin/worldserver', 'program', '--version'), ('bin/dbimport', 'program', '--help'),
           ('etc/authserver.conf.dist', 'file', ''), ('etc/worldserver.conf.dist', 'file', ''))
FIELDS_HEADER = 'src/server/game/Entities/Object/Updates/UpdateFields.h'
MAP_HEADERS = ('src/common/Collision/Maps/MapDefines.h', 'src/common/Collision/VMapDefinitions.h')
OPTIONS_FILE = 'conf/dist/config.cmake'
# The map formats this app's own tools write and its published data has.
MAP_FORMATS = dict(mmap=20, vmap='VMAP_4.8')


class Invalid(ValueError):
    pass


def require(condition, reason):
    if not condition:
        raise Invalid(reason)


def emit(**fields):
    print(json.dumps(fields, sort_keys=True), flush=True)


def encoded(value) -> bytes:
    return (json.dumps(value, indent=2, sort_keys=True) + '\n').encode()


def identity(path: Path) -> dict:
    with Path(path).open('rb') as stream:
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    return dict(bytes=Path(path).stat().st_size, sha256=digest)


# ---------------------------------------------------------------- the compile subset

def included(name: str) -> bool:
    if not any(name == root or name.startswith(root + '/') for root in INCLUDE):
        return False
    path = PurePosixPath(name)
    suffix = path.suffix.lower()
    if '.git' in path.parts or suffix in EXCLUDED_SUFFIXES or suffix.startswith('.dbc'):
        return False
    return not ('sql' in path.parts and 'data' in path.parts)


def kept(name: str, size: int) -> bool:
    """A file a server build may read: included paths, minus data files larger than code ever is."""
    return included(name) and (size <= LARGE_DATA_BYTES or PurePosixPath(name).suffix.lower() in CODE_SUFFIXES)


def link_target(name: str, target: str) -> str:
    """Where a link of the source points, inside the source."""
    require(target and not target.startswith('/') and '\\' not in target, f'the source has a link out of itself: {name}')
    parts = list(PurePosixPath(name).parent.parts)
    for part in PurePosixPath(target).parts:
        if part == '..':
            require(parts, f'the source has a link out of itself: {name}')
            parts.pop()
        elif part != '.':
            parts.append(part)
    return '/'.join(parts)


# ---------------------------------------------------------------- what the source says about itself

FETCH_DECLARE = re.compile(r'FetchContent_Declare\s*\((.*?)\)', re.S | re.I)
EXTERNAL_PROJECT = re.compile(r'ExternalProject_Add\s*\((.*?)\)', re.S | re.I)
FILE_DOWNLOAD = re.compile(r'file\s*\(\s*DOWNLOAD\s+([^\s)]+)', re.I)


def declared_downloads(name: str, text: str) -> list[dict]:
    """The downloads one CMake file declares: name, address, hash and where."""
    rows = []
    for pattern, form in ((FETCH_DECLARE, 'FetchContent'), (EXTERNAL_PROJECT, 'ExternalProject')):
        for found in pattern.finditer(text):
            words = [word.strip('"') for word in re.findall(r'"[^"]*"|[^\s"]+', re.sub(r'#[^\n]*', '', found[1]))]
            if not words:
                continue
            row = dict(form=form, content=words[0][:80], declaredIn=name, line=text.count('\n', 0, found.start()) + 1)
            for key, field in (('URL', 'urls'), ('GIT_REPOSITORY', 'gitRepository'), ('GIT_TAG', 'gitTag'), ('URL_HASH', 'urlHash')):
                if key in words:
                    values = []
                    for word in words[words.index(key) + 1:]:
                        if re.fullmatch(r'[A-Z][A-Z0-9_]+', word):
                            break
                        values.append(word[:400])
                    row[field] = values[:4] if field == 'urls' else ' '.join(values)[:400]
            rows.append(row)
    for found in FILE_DOWNLOAD.finditer(text):
        rows.append(dict(form='file(DOWNLOAD)', content='', urls=[found[1].strip('"')[:400]], declaredIn=name,
                         line=text.count('\n', 0, found.start()) + 1))
    return rows


def client_layout(header: str) -> dict:
    """Quest log and bag sizes of the update fields a server speaks (UpdateFields.h), which its client must share."""
    values = {}
    for line in header.splitlines():
        found = re.match(r'\s*([A-Z][A-Z0-9_]*)\s*=\s*([^,/]+),', line)
        if not found:
            continue
        total = 0
        for part in (part.strip() for part in found[2].split('+')):
            if re.fullmatch(r'0x[0-9a-fA-F]+|[0-9]+', part):
                total += int(part, 0)
            elif part in values:
                total += values[part]
            else:
                total = None
                break
        if total is not None:
            values[found[1]] = total
    try:
        quests = values['PLAYER_VISIBLE_ITEM_1_ENTRYID'] - values['PLAYER_QUEST_LOG_1_1']
        slots = values['CONTAINER_END'] - values['CONTAINER_FIELD_SLOT_1']
    except KeyError as missing:
        raise Invalid('the source\'s client layout cannot be read (UpdateFields.h)') from missing
    require(quests > 0 and quests % 5 == 0 and slots > 0 and slots % 2 == 0, 'the source\'s client layout is not one this app understands (UpdateFields.h)')
    return dict(questLogSlots=quests // 5, containerSlots=slots // 2)


def map_formats(texts: dict) -> dict:
    formats = {}
    if found := re.search(r'#define\s+MMAP_VERSION\s+(\d+)', texts.get(MAP_HEADERS[0], '')):
        formats['mmap'] = int(found[1])
    if found := re.search(r'\bVMAP_MAGIC\[\]\s*=\s*"([^"]{1,16})"', texts.get(MAP_HEADERS[1], '')):
        formats['vmap'] = found[1]
    return formats


def configure_options(recipe, texts: dict) -> list[str]:
    """The build steps' options, then the recipe's, which win over the changeable ones of the same name."""
    chosen = DEFAULT_OPTIONS if recipe.options is None else recipe.options
    names = {option.split('=', 1)[0] for option in chosen}
    options = [option for option in OPTIONS if option.split('=', 1)[0] not in names]
    # Forks from before the tools could be chosen one by one build all of them.
    known = re.search(r'BUILD_TOOLS_AVAILABLE_OPTIONS\s+([^)]*)\)', texts.get(OPTIONS_FILE, ''))
    if not known or 'db-only' not in known[1].split():
        options = ['-DTOOLS_BUILD=all' if option == '-DTOOLS_BUILD=db-only' else option for option in options]
    return options + list(chosen)


# ---------------------------------------------------------------- toolchain

class Toolchain:
    """A kit whose build environment and declared downloads this one uses: the toolchain kit, or any server's kit."""

    def __init__(self, folder: Path):
        self.folder = Path(folder)
        document = json.loads((self.folder / 'kit.json').read_text())
        require(document.get('formatVersion') == FORMAT and document.get('scope') in (KIT_SCOPE, TOOLCHAIN_SCOPE) and
                document.get('networkDuringBuilds') is False and 'toolchain' not in document, 'this is not a kit with a build environment')
        self.document, self.kit_id = document, document['kitId']
        self.provided = {row['content']: row for row in document['downloads']['provided']}
        archive = ENVIRONMENT + document['environment']['archive']['file']
        require(document['files'].get(archive) == {key: document['environment']['archive'][key] for key in ('bytes', 'sha256')},
                'the toolchain\'s build environment is not the one it lists')
        self.environment = archive

    def environment_plan(self) -> dict:
        return {key: value for key, value in self.document['environment'].items() if key != 'packages'}


def kit_identity(files: dict) -> str:
    lines = ''.join(f"{name}\t{pin['bytes']}\t{pin['sha256']}\n" for name, pin in sorted(files.items()))
    return hashlib.sha256(('azerrothmulti-build-kit-v1\n' + lines).encode()).hexdigest()


# ---------------------------------------------------------------- the kit

class SourceWriter:
    """The compile subset of every archive as one tar.gz, streamed; a few files are also kept as text."""

    def __init__(self, target: Path):
        self.raw = target.open('xb')
        self.compressed = gzip.GzipFile(filename='', fileobj=self.raw, mode='wb', compresslevel=1, mtime=0)
        self.tar = tarfile.open(fileobj=self.compressed, mode='w|', format=tarfile.GNU_FORMAT)
        self.names, self.folders, self.links, self.texts = set(), set(), [], {}
        self.downloads, self.files, self.bytes, self.skipped = [], 0, 0, 0

    def add(self, name: str, member) -> None:
        size = member.size
        if not kept(name, size):
            self.skipped += 1
            return
        require(name not in self.names and name not in self.folders, f'two of the stored sources hold {name}')
        parents = [str(parent) for parent in PurePosixPath(name).parents if str(parent) != '.']
        require(not self.names.intersection(parents), f'two of the stored sources disagree about {name}')
        self.names.add(name)
        self.folders.update(parents)
        self.files += 1
        self.bytes += size
        require(self.files <= MAX_FILES and self.bytes <= MAX_BYTES, 'the source is larger than a server\'s ever is')
        info = tarfile.TarInfo(name)
        if member.link is not None:
            self.links.append((name, link_target(name, member.link)))
            info.type, info.linkname, info.mode = tarfile.SYMTYPE, member.link, 0o777
            self.tar.addfile(info)
            return
        info.size, info.mode = size, 0o755 if member.executable else 0o644
        cmake = PurePosixPath(name).name == 'CMakeLists.txt' or name.endswith(('.cmake', '.cmake.in'))
        if cmake or name == FIELDS_HEADER or name in MAP_HEADERS:
            require(size <= MAX_TEXT, f'{name} is too large')
            data = member.read()
            text = data.decode('utf-8', 'replace')
            if cmake:
                self.downloads += declared_downloads(name, text)
            if name in (FIELDS_HEADER, OPTIONS_FILE) or name in MAP_HEADERS:
                self.texts[name] = text
            self.tar.addfile(info, io.BytesIO(data))
            return
        with member.open() as stream:
            self.tar.addfile(info, stream)

    def close(self) -> None:
        self.tar.close()
        self.compressed.close()
        self.raw.flush()
        os.fsync(self.raw.fileno())
        self.raw.close()
        for name, target in self.links:
            require(target in self.names or target in self.folders, f'the source has a link to something a build does not read: {name}')


def patch_rows(recipe) -> list[dict]:
    return [dict(file=name, directory=directory, sha256=hashlib.sha256(text.encode()).hexdigest()) for name, directory, text in recipe.patches]


def make(selection, commit: str, sources: list, toolchain: Toolchain, output: Path, extra_downloads: dict | None = None,
         report=lambda **fields: None) -> dict:
    """The kit folder, from ``sources``: (path below the source, archive, repository address, commit), the server first."""
    recipe = selection.recipe
    require(recipe.revision(commit) == selection.revision, 'the source is another version than the profile builds')
    output = Path(output)
    require(not output.exists(), 'the kit folder exists')
    require(sources and sources[0][0] == '' and sources[0][3] == commit, 'the first source is the server')
    short = selection.revision[:8]
    archive_name = f'server-{short}-source.tar.gz'
    for folder in ('source/patches', 'downloads', 'recipe'):
        (output / folder).mkdir(parents=True, mode=0o700)
    writer, repositories, date = SourceWriter(output / 'source' / archive_name), [], None
    for path, object_path, address, at in sources:
        report(event='phase', phase='source', detail=path or 'server')
        archive = SourceArchive(object_path)
        require(archive.commit is None or archive.commit == at, f'the stored source {path or "of the server"} is another commit')
        require(path or archive.commit is not None, 'the stored source does not record its commit')
        if not path:
            date = archive.date()
        prefix = path + '/' if path else ''
        for member in archive.members():
            writer.add(prefix + member.name, member)
        repositories.append(dict(path=path or '.', url=address, commit=at))
    writer.close()
    require('CMakeLists.txt' in writer.names and 'src/CMakeLists.txt' in writer.names and FIELDS_HEADER in writer.texts,
            'the source is not an AzerothCore server')
    layout = client_layout(writer.texts[FIELDS_HEADER])
    require((layout['questLogSlots'], layout['containerSlots']) == (recipe.quest_log_slots, recipe.container_slots),
            f'this server\'s client has {layout["questLogSlots"]} quest slots and bags of {layout["containerSlots"]} slots; the recipe '
            f'{recipe.label} says {recipe.quest_log_slots} and {recipe.container_slots}')
    formats = map_formats(writer.texts)

    files = {'source/' + archive_name: identity(output / 'source' / archive_name)}
    for name, _directory, text in recipe.patches:
        (output / 'source/patches' / name).write_bytes(text.encode())
        files['source/patches/' + name] = identity(output / 'source/patches' / name)

    # A declared download is provided when the toolchain, or a download the owner allowed, has exactly it.
    options, fetch, provided, missing = configure_options(recipe, writer.texts), [], [], []
    for row in writer.downloads:
        if row['form'] != 'FetchContent' or any(item['content'] == row['content'] for item in provided):
            continue
        wanted = row.get('urlHash', '').partition('SHA256=')[2].lower()
        have = toolchain.provided.get(row['content'])
        if have and have['sha256'] == wanted:
            path, name, top = toolchain.folder / 'downloads' / have['file'], have['file'], have['top']
        elif wanted and wanted in (extra_downloads or {}):
            path = Path(extra_downloads[wanted])
            top = download_top(path)
            name = f'{row["content"]}-{wanted[:12]}.tar.gz'
        else:
            missing.append(row)
            continue
        pin = identity(path)
        require(pin['sha256'] == wanted, f'the download {row["content"]} differs from the one the source declares')
        shutil.copyfile(path, output / 'downloads' / name)
        files['downloads/' + name] = pin
        provided.append(dict(content=row['content'], url=row['urls'][0], sha256=wanted, bytes=pin['bytes'], file=name, top=top,
                             declaredIn=row['declaredIn'], line=row['line']))
        fetch.append('\t'.join((row['content'], name, top)))
        options.append('-DFETCHCONTENT_SOURCE_DIR_' + row['content'].upper() + '=/work/deps/' + top)
    revision = dict(describe=commit[:12] + ('+' if recipe.patches or recipe.modules else ''), date=date, branch='HEAD')
    for name, text in {
            'source.name': archive_name + '\n',
            # A third column: this patch is the recipe's, written for one version of the source; azm-build
            # leaves out one that is already in this version or does not fit it, and says so.
            'patches.list': ''.join(f'{directory}\t{name}\tif-fits\n' for name, directory, _text in recipe.patches),
            'fetch.list': ''.join(row + '\n' for row in fetch),
            'configure.args': ''.join(option + '\n' for option in options),
            'outputs.list': ''.join('\t'.join(row) + '\n' for row in OUTPUTS),
            'revision.env': ''.join(f"{key}='{value}'\n" for key, value in (
                ('REV_DESCRIBE', revision['describe']), ('REV_DATE', revision['date']), ('REV_BRANCH', revision['branch']))),
            }.items():
        (output / 'recipe' / name).write_text(text)
        files['recipe/' + name] = identity(output / 'recipe' / name)
    files[toolchain.environment] = toolchain.document['files'][toolchain.environment]
    document = dict(
        formatVersion=FORMAT, scope=KIT_SCOPE, kit='source', kitId=kit_identity(files), label=f'{recipe.label} {short}', profile=recipe.id,
        family='azerothcore', serverRevision=selection.revision, files=files,
        toolchain=dict(kitId=toolchain.kit_id, kit=toolchain.document['kit'], label=toolchain.document['label']),
        environment=toolchain.environment_plan(),
        source=dict(archive=archive_name, repositories=repositories, entries=writer.files, fileBytes=writer.bytes, skippedFiles=writer.skipped,
                    patches=patch_rows(recipe), revision=revision, layout=layout, mapFormats=formats,
                    recipeSha256=hashlib.sha256(encoded(recipe.document)).hexdigest()),
        downloads=dict(declared=sorted(writer.downloads, key=lambda row: (row['declaredIn'], row['line'])), provided=provided,
                       missing=[row['content'] for row in missing]),
        recipe=dict(configure=options, outputs=[list(row) for row in OUTPUTS]), networkDuringBuilds=False, provenance=dict(madeOn='device'))
    (output / 'kit.json').write_bytes(encoded(document))
    return document


def download_top(path: Path) -> str:
    """The single folder a declared download unpacks to."""
    tops = set()
    with tarfile.open(path, 'r|gz') as archive:
        for item in archive:
            archive.members.clear()
            parts = PurePosixPath(item.name).parts
            require(parts and not item.name.startswith('/') and '..' not in parts and (item.isreg() or item.isdir() or item.issym()),
                    'the download holds something other than files')
            tops.add(parts[0])
    require(len(tops) == 1, 'the download does not unpack to one folder')
    return tops.pop()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--recipe', type=Path, required=True, help='the selection document: the recipe and the version to build')
    parser.add_argument('--commit', required=True)
    parser.add_argument('--source', required=True, help='ADDRESS=ARCHIVE of the server')
    parser.add_argument('--part', action='append', default=[], help='PATH=COMMIT=ADDRESS=ARCHIVE of a submodule or a module')
    parser.add_argument('--toolchain', type=Path, required=True)
    parser.add_argument('--download', action='append', default=[], type=Path, help='a declared download the owner allowed')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    try:
        selection = server_recipe.Selection.load(args.recipe)
        address, _, archive = args.source.rpartition('=')
        sources = [('', Path(archive), address, args.commit)]
        for part in args.part:
            path, commit, address, archive = part.split('=', 3)
            require(server_recipe.PLACE_TO.fullmatch(path) and '..' not in path.split('/') and server_recipe.REVISION.fullmatch(commit), 'invalid source part')
            sources.append((path, Path(archive), address, commit))
        staging = args.output.with_name(args.output.name + '.new')
        shutil.rmtree(staging, ignore_errors=True)
        downloads = {identity(path)['sha256']: path for path in args.download}
        document = make(selection, args.commit, sources, Toolchain(args.toolchain), staging, downloads, emit)
        shutil.rmtree(args.output, ignore_errors=True)
        os.rename(staging, args.output)
        emit(event='done', result=dict(kitId=document['kitId'], label=document['label'], files=document['source']['entries'],
                                       missing=document['downloads']['missing'], layout=document['source']['layout'],
                                       mapFormats=document['source']['mapFormats']))
        return 0
    except (ValueError, OSError, tarfile.TarError, EOFError) as error:
        emit(event='failed', reason=str(error)[:1500])
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
