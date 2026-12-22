"""Host tests for build kits made on the device from stored sources (runtime/source_kit.py).

A small CMake project shaped like AzerothCore goes the whole way: a ZIP as GitHub makes it (and the same
source as a tar.gz), a module from a repository of its own, a recipe with options and patches, a toolchain
kit, and then the app's real guest scripts with precompiled headers, the worker gate and the cache of
compiled objects, twice, for two versions of the source. Host evidence only: no PRoot and no device.
"""
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile

from runtime import server_recipe, source_archive, source_kit
from tools import build_kit

TOOLS = all(shutil.which(tool) for tool in ('cmake', 'ninja', 'cc', 'c++', 'patch', 'flock', 'readelf', 'dash'))
FIRST, SECOND, MODULE = 'a' * 40, 'b' * 40, 'c' * 40
TIME = 1_798_000_000

FIELDS = '''enum EObjectFields
{
    OBJECT_END                                = 0x0006,
};
enum EItemFields
{
    ITEM_END                                  = OBJECT_END + 0x003A,
};
enum EContainerFields
{
    CONTAINER_FIELD_NUM_SLOTS                 = ITEM_END + 0x0000, // Size: 1, Type: INT, Flags: PUBLIC
    CONTAINER_FIELD_SLOT_1                    = ITEM_END + 0x0002, // Size: 72, Type: LONG, Flags: PUBLIC
    CONTAINER_END                             = ITEM_END + 0x004A,
};
enum EUnitFields
{
    UNIT_END                                  = OBJECT_END + 0x008E,
    PLAYER_QUEST_LOG_1_1                      = UNIT_END + 0x000A, // Size: 1, Type: INT, Flags: PARTY_MEMBER
    PLAYER_VISIBLE_ITEM_1_ENTRYID             = UNIT_END + 0x0087, // Size: 1, Type: INT, Flags: PUBLIC
};
'''
CMAKE = '''cmake_minimum_required(VERSION 3.21)
project(small C CXX)
include(conf/dist/config.cmake)
find_package(Git)
execute_process(COMMAND "${GIT_EXECUTABLE}" describe --long --match 0.1 --dirty=+ --abbrev=12 --always
  OUTPUT_VARIABLE revision OUTPUT_STRIP_TRAILING_WHITESPACE)
file(WRITE ${CMAKE_BINARY_DIR}/revision.h.new "#define REVISION \\"${revision}\\"\\n")
configure_file(${CMAKE_BINARY_DIR}/revision.h.new ${CMAKE_BINARY_DIR}/revision.h COPYONLY)
add_subdirectory(src)
add_subdirectory(modules)
'''
SOURCES = '''add_library(game STATIC game.cpp player.cpp)
target_include_directories(game PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
target_precompile_headers(game PUBLIC $<$<COMPILE_LANGUAGE:CXX>:${CMAKE_CURRENT_SOURCE_DIR}/pch.h>)
foreach(program authserver worldserver dbimport)
  add_executable(${program} ${program}.cpp)
  target_include_directories(${program} PRIVATE ${CMAKE_BINARY_DIR})
  target_link_libraries(${program} game)
  install(TARGETS ${program} DESTINATION bin)
endforeach()
target_link_libraries(worldserver modules)
install(FILES authserver.conf.dist worldserver.conf.dist DESTINATION ${CMAKE_INSTALL_PREFIX}/etc)
'''
MODULES = '''include(FetchContent)
FetchContent_Declare(
  lua52
  URL      https://www.lua.org/ftp/lua-5.2.4.tar.gz
  URL_HASH SHA256=@LUA@
)
FetchContent_Declare(
  lua54
  URL      https://www.lua.org/ftp/lua-5.4.4.tar.gz
  URL_HASH SHA256=0000000000000000000000000000000000000000000000000000000000000001
)
if(LUA_VERSION STREQUAL "lua52")
  FetchContent_MakeAvailable(lua52)
endif()
file(GLOB sources */src/*.cpp)
add_library(modules STATIC ${sources} ${lua52_SOURCE_DIR}/lua.c)
target_link_libraries(modules game)
'''


def program(name, body='0'):
    return f'#include "game.h"\n#include <cstdio>\n#include "revision.h"\nint main(int argc, char**) {{ std::printf("{name} %s %d\\n", REVISION, game() + {body}); return argc > 1 ? 0 : 1; }}\n'


def server_files(player='return 40;'):
    return {
        'acore.json': '{}', 'CMakeLists.txt': CMAKE, 'conf/dist/config.cmake': 'set(BUILD_TOOLS_AVAILABLE_OPTIONS none all db-only maps-only)\n',
        'src/CMakeLists.txt': SOURCES, 'src/pch.h': '#include <string>\n#include <vector>\n#include <map>\n',
        'src/game.h': 'int game();\nint player();\n', 'src/game.cpp': '#include "game.h"\nint game() { std::vector<int> v(1, player()); return v[0]; }\n',
        'src/player.cpp': f'#include "game.h"\nint player() {{ {player} }}\n',
        'src/authserver.cpp': program('auth'), 'src/worldserver.cpp': 'extern "C" int lua_value(void); int hello();\n' + program('world', 'lua_value() + hello()'),
        'src/dbimport.cpp': program('import'), 'src/authserver.conf.dist': 'A = 1\n', 'src/worldserver.conf.dist': 'B = 2\n',
        'src/server/game/Entities/Object/Updates/UpdateFields.h': FIELDS,
        'src/common/Collision/Maps/MapDefines.h': '#define MMAP_VERSION 20\n',
        'src/common/Collision/VMapDefinitions.h': 'const char VMAP_MAGIC[] = "VMAP_4.8";\n',
        'data/sql/base/db_world/x.sql': 'SELECT 1;\n', 'modules/mod-x/data/sql/db-world/y.sql': 'SELECT 2;\n', 'apps/run.sh': '#!/bin/sh\n',
        'client/huge.mpq': 'x', 'src/notes.blp': 'x', 'modules/CMakeLists.txt': MODULES, 'doc/readme.md': 'x'}


HELLO = {'src/hello.cpp': 'int hello() { return 1; }\n', 'README.md': 'a module\n', 'data/sql/db-world/hello.sql': 'SELECT 3;\n'}
PATCHES = [
    dict(name='0001-hello.patch', directory='modules/mod-hello', text='--- a/src/hello.cpp\n+++ b/src/hello.cpp\n@@ -1 +1 @@\n-int hello() { return 1; }\n+int hello() { return 2; }\n'),
    dict(name='0002-player.patch', directory='.', text='--- a/src/player.cpp\n+++ b/src/player.cpp\n@@ -1,2 +1,2 @@\n #include "game.h"\n-int player() { return 40; }\n+int player() { return 50; }\n'),
    dict(name='0003-gone.patch', directory='src/server/old', text='--- a/x.cpp\n+++ b/x.cpp\n@@ -1 +1 @@\n-a\n+b\n')]


def zip_source(path, files, commit, repository='server', executable=()):
    """As GitHub writes it: one top folder, the commit as the comment, the commit's time in every entry."""
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as archive:
        archive.comment = commit.encode()
        folders = {str(parent) for name in files for parent in Path(name).parents if str(parent) != '.'}
        for name in [''] + sorted(folders):
            archive.writestr(zipfile.ZipInfo(f'{repository}-{commit}/{name}/'.replace('//', '/')), b'')
        for name, text in sorted(files.items()):
            info = zipfile.ZipInfo(f'{repository}-{commit}/{name}')
            info.create_system, info.extra = 3, struct.pack('<HHBi', 0x5455, 5, 1, TIME)
            info.external_attr = (0o120777 if name.startswith('link/') else 0o100755 if name in executable else 0o100644) << 16
            archive.writestr(info, text)
    return path


def tar_source(path, files, commit, repository='server'):
    with tarfile.open(path, 'w:gz', format=tarfile.PAX_FORMAT, pax_headers={'comment': commit}) as archive:
        for name, text in sorted(files.items()):
            info = tarfile.TarInfo(f'{repository}-{commit}/{name}')
            info.size, info.mtime = len(text.encode()), TIME
            archive.addfile(info, io.BytesIO(text.encode()))
    return path


def recipe_document(**changes):
    document = json.loads((Path(__file__).resolve().parents[1] / 'config/server-recipes/azerothcore.json').read_text())
    return document | dict(id='small', label='Small server') | changes


class StoredSources(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(); self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def test_the_rules_are_the_pinned_kits_own(self):
        self.assertEqual(source_kit.EXCLUDED_SUFFIXES, build_kit.EXCLUDED_SUFFIXES)
        self.assertEqual(source_kit.CODE_SUFFIXES, build_kit.CODE_SUFFIXES)
        self.assertEqual(source_kit.LARGE_DATA_BYTES, build_kit.LARGE_DATA_BYTES)
        self.assertEqual(set(source_kit.INCLUDE), set(build_kit.ESTERIA['include']))
        for name, size in (('src/a.cpp', 1), ('src/a.cpp', 9 << 20), ('src/a.lua', 9 << 20), ('modules/m/data/sql/x.sql', 1), ('data/sql/base/x.sql', 1),
                           ('env/dist/a', 1), ('env/other', 1), ('modules/m/conf/m.conf.dist', 1), ('src/x.dbc2', 1), ('deps/.git/config', 1)):
            self.assertEqual(source_kit.kept(name, size), build_kit.keep_member(name, size, build_kit.ESTERIA['include']), name)
        mine, theirs = [option.split('=')[0] for option in source_kit.OPTIONS], [option.split('=')[0] for option in build_kit.ESTERIA['configure']]
        self.assertEqual([name for name in theirs if name not in ('-DELUNA', '-DLUA_VERSION', '-DLUA_STATIC', '-DNOPCH')], mine)
        cmake = 'FetchContent_Declare(\n lua52 # the default\n URL "https://e.org/l.tar.gz"\n URL_HASH SHA256=ab\n)\nfile(DOWNLOAD https://e.org/x y)\n'
        self.assertEqual(source_kit.declared_downloads('m/CMakeLists.txt', cmake),
                         build_kit.scan_downloads([('m/CMakeLists.txt', 'file', cmake.encode(), None, 0)]))

    def test_zip_and_tar_say_the_same(self):
        files = server_files() | {'link/to': '../acore.json'}
        for archive in (zip_source(self.root / 'a.zip', files, FIRST, executable=('apps/run.sh',)), tar_source(self.root / 'a.tar.gz', server_files(), FIRST)):
            source = source_archive.SourceArchive(archive)
            self.assertEqual((source.commit, source.top, source.date()), (FIRST, 'server-' + FIRST, '2026-12-23 04:26:40 +0000'))
            members = {member.name: (member.link or member.read().decode()) for member in source.members()}
            self.assertEqual({name: text for name, text in members.items() if not name.startswith('link/')}, server_files())
            if archive.suffix == '.zip':
                self.assertEqual(members['link/to'], '../acore.json')
                self.assertTrue(next(member for member in source.members() if member.name == 'apps/run.sh').executable)

    def test_archives_that_are_refused(self):
        def refused(names, reason):
            path = self.root / 'bad.zip'
            with zipfile.ZipFile(path, 'w') as archive:
                for name in names: archive.writestr(name, 'x')
            with self.assertRaisesRegex(source_archive.Invalid, reason): list(source_archive.SourceArchive(path).members())
        refused(['top/../../etc/passwd'], 'unsafe file name')
        refused(['/etc/passwd'], 'unsafe file name')
        refused(['top\\x'], 'unsafe file name')
        (self.root / 'text').write_text('hello')
        with self.assertRaisesRegex(source_archive.Invalid, 'neither a ZIP'): source_archive.SourceArchive(self.root / 'text')
        with self.assertRaisesRegex(source_kit.Invalid, 'link out of itself'): source_kit.link_target('a/b', '../../x')
        # Packed at the source's own top, without GitHub's folder.
        with zipfile.ZipFile(self.root / 'flat.zip', 'w') as archive: archive.writestr('CMakeLists.txt', 'x'); archive.writestr('src/a.cpp', 'y')
        self.assertEqual([m.name for m in source_archive.SourceArchive(self.root / 'flat.zip').members()], ['CMakeLists.txt', 'src/a.cpp'])

    def test_packed_files_are_unpacked_in_bounded_blocks(self):
        data = os.urandom(1 << 20) + bytes(9 << 20) + b'end'
        packed = gzip.compress(data) + gzip.compress(b'second member') + bytes(512)
        got = list(source_archive.blocks(io.BytesIO(packed), True))
        self.assertEqual(b''.join(got), data + b'second member'); self.assertLessEqual(max(map(len, got)), 1 << 20)
        self.assertEqual(b''.join(source_archive.blocks(io.BytesIO(b'plain'), False)), b'plain')
        with self.assertRaisesRegex(source_archive.Invalid, 'cut short'): list(source_archive.blocks(io.BytesIO(packed[:1 << 19]), True))

    def test_the_recipes_carry_the_pinned_patches(self):
        """The recipe files and the pinned kits' profiles must say the same (tools/server_recipe_patches.py)."""
        from tools import server_recipe_patches
        for name, (profile, options) in server_recipe_patches.RECIPES.items():
            path = server_recipe_patches.ROOT / 'config/server-recipes' / f'{name}.json'
            document = json.loads(path.read_text())
            self.assertEqual(document['build'], server_recipe_patches.build(profile, options), name)
            self.assertEqual(server_recipe_patches.text(document), path.read_text())
            recipe = server_recipe.Recipe(document)
            self.assertEqual(set(recipe.options), {option for option in build_kit.RECIPES[{'esteria': 'esteria', 'fta': 'fta'}[profile]]['configure']
                                                   if option.split('=')[0] in ('-DELUNA', '-DLUA_VERSION', '-DLUA_STATIC', '-DNOPCH', '-DCMAKE_CXX_FLAGS')})

    def test_recipes_say_what_is_built(self):
        modules = [dict(name='mod-hello', repository='Someone/mod-hello', commit=MODULE)]
        recipe = server_recipe.Recipe(recipe_document(source=dict(repository='', commit='', modules=modules),
                                                      build=dict(options=['-DLUA_VERSION=lua52', '-DTOOLS_BUILD=all'], patches=PATCHES)))
        self.assertEqual(recipe.modules, (('mod-hello', 'Someone/mod-hello', MODULE),))
        self.assertEqual(server_recipe.Recipe(recipe_document()).revision(FIRST), FIRST)
        # The version with modules is a hash over the commits; core/.../ServerRecipeTests checks the same value.
        self.assertEqual(recipe.revision(FIRST), hashlib.sha256(
            f'azerrothmulti-server-revision-v1\n{FIRST}\nmod-hello\tsomeone/mod-hello\t{MODULE}\n'.encode()).hexdigest()[:40])
        self.assertNotEqual(recipe.revision(FIRST), recipe.revision(SECOND))
        options = source_kit.configure_options(recipe, {})
        self.assertEqual([option for option in options if 'TOOLS' in option], ['-DTOOLS_BUILD=all'])
        for build, reason in ((dict(options=['-DCMAKE_INSTALL_PREFIX=/x']), 'not allowed'), (dict(options=['-DFETCHCONTENT_SOURCE_DIR_X=/x']), 'not allowed'),
                              (dict(options=['--fresh']), 'not allowed'), (dict(options=['-DA=1', '-DA=2']), 'set twice'), (dict(run='x'), 'build must hold'),
                              (dict(patches=[dict(PATCHES[0], directory='../x')]), 'a patch has'), (dict(patches=[PATCHES[0], PATCHES[0]]), 'named twice')):
            with self.assertRaisesRegex(server_recipe.Invalid, reason): server_recipe.Recipe(recipe_document(build=build))
        for row, reason in ((dict(modules[0], commit='main'), 'exact commit'), (dict(modules[0], name='../x'), 'exact commit')):
            with self.assertRaisesRegex(server_recipe.Invalid, reason):
                server_recipe.Recipe(recipe_document(source=dict(repository='', commit='', modules=[row])))


@unittest.skipUnless(TOOLS, 'CMake, Ninja, a C/C++ compiler, GNU patch, flock and dash are required')
class KitsFromStoredSources(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(); self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        toolchain = self.root / 'toolchain'; (toolchain / 'downloads').mkdir(parents=True)
        lua = toolchain / 'downloads/lua-5.2.4.tar.gz'
        with lua.open('wb') as raw, gzip.GzipFile(filename='', fileobj=raw, mode='wb', mtime=0) as packed, tarfile.open(fileobj=packed, mode='w') as archive:
            text = b'int lua_value(void) { return 7; }\n'; info = tarfile.TarInfo('lua-5.2.4/lua.c'); info.size = len(text); archive.addfile(info, io.BytesIO(text))
        self.lua = hashlib.sha256(lua.read_bytes()).hexdigest()
        environment = dict(bytes=10, sha256='e' * 64)
        (toolchain / 'kit.json').write_text(json.dumps(dict(
            formatVersion=1, scope=source_kit.TOOLCHAIN_SCOPE, kit='toolchain', kitId='f' * 64, label='Toolchain', family='azerothcore',
            files={'environment/build-environment-arm64.tar.gz': environment, 'downloads/lua-5.2.4.tar.gz': source_kit.identity(lua)},
            environment=dict(archive=dict(environment, file='build-environment-arm64.tar.gz'), snapshot='s', packages=[]), networkDuringBuilds=False,
            downloads=dict(declared=[], provided=[dict(content='lua52', url='https://www.lua.org/ftp/lua-5.2.4.tar.gz', sha256=self.lua, bytes=1,
                                                       file='lua-5.2.4.tar.gz', top='lua-5.2.4')]), provenance={})))
        self.toolchain, self.cache = toolchain, self.root / 'ccache'; self.cache.mkdir()
        module = zip_source(self.root / 'module.zip', HELLO, MODULE, 'mod-hello')
        self.parts = ['--part', f'modules/mod-hello={MODULE}=https://github.com/Someone/mod-hello={module}']
        self.document = recipe_document(source=dict(repository='', commit='', modules=[dict(name='mod-hello', repository='Someone/mod-hello', commit=MODULE)]),
                                        build=dict(options=['-DLUA_VERSION=lua52'], patches=PATCHES))
        machine = subprocess.run(['readelf', '-h', shutil.which('cc')], capture_output=True, text=True).stdout
        self.machine = next(line.split(':', 1)[1].strip() for line in machine.splitlines() if 'Machine:' in line)

    def files(self, **changes):
        files = server_files(**changes)
        return files | {'modules/CMakeLists.txt': files['modules/CMakeLists.txt'].replace('@LUA@', self.lua)}

    def make(self, archive, commit, output):
        recipe = server_recipe.Recipe(self.document)
        selection = self.root / 'selection.json'
        selection.write_text(json.dumps(dict(formatVersion=1, scope=server_recipe.SELECTION_SCOPE, serverRevision=recipe.revision(commit), recipe=self.document)))
        result = subprocess.run([sys.executable, str(Path(source_kit.__file__)), '--recipe', str(selection), '--commit', commit, '--source',
                                 f'https://github.com/Someone/server={archive}', *self.parts, '--toolchain', str(self.toolchain), '--output', str(output)],
                                capture_output=True, text=True)
        events = [json.loads(line) for line in result.stdout.splitlines()]
        return result.returncode, events[-1], (json.loads((output / 'kit.json').read_text()) if result.returncode == 0 else None)

    def build(self, kit, work):
        (work / '.azm/bin').mkdir(parents=True)
        for script in build_kit.GUEST.iterdir():
            shutil.copyfile(script, work / '.azm/bin' / script.name); (work / '.azm/bin' / script.name).chmod(0o755)
        arguments = kit / 'recipe/configure.args'
        arguments.write_text(arguments.read_text().replace('/work/', str(work) + '/').replace('=-O2', '=-O0'))
        environment = dict(os.environ, AZM_KIT=str(kit), AZM_WORK=str(work), AZM_JOBS='2', AZM_ELF_MACHINE=self.machine, AZM_CCACHE=str(self.cache))
        log = ''
        for step in ('prepare', 'configure', 'compile', 'install', 'check'):
            result = subprocess.run(['dash', str(work / '.azm/bin/azm-build'), step], env=environment, capture_output=True, text=True, timeout=300)
            self.assertEqual(result.returncode, 0, step + result.stdout[-3000:] + result.stderr[-3000:]); log += result.stdout
        return log

    def test_two_versions_from_archives_to_programs(self):
        kit, work = self.root / 'kit', self.root / 'work'
        code, done, document = self.make(zip_source(self.root / 'one.zip', self.files(), FIRST), FIRST, kit)
        self.assertEqual((code, done['event']), (0, 'done'), done)
        # What the app reads: every file pinned, the environment named and left where it is, the exact commits.
        self.assertEqual(document['kitId'], build_kit.kit_identity(document['files']))
        present = {str(path.relative_to(kit)) for path in kit.rglob('*') if path.is_file()} - {'kit.json'}
        self.assertEqual(set(document['files']) - present, {'environment/build-environment-arm64.tar.gz'})
        for name in present: self.assertEqual(document['files'][name], source_kit.identity(kit / name), name)
        self.assertEqual(document['toolchain']['kitId'], 'f' * 64)
        self.assertEqual([(row['path'], row['commit']) for row in document['source']['repositories']], [('.', FIRST), ('modules/mod-hello', MODULE)])
        self.assertEqual((document['source']['layout'], document['source']['mapFormats']), (dict(questLogSlots=25, containerSlots=36), dict(mmap=20, vmap='VMAP_4.8')))
        self.assertEqual((document['downloads']['missing'], [row['content'] for row in document['downloads']['provided']]), (['lua54'], ['lua52']))
        with tarfile.open(next((kit / 'source').glob('*.tar.gz'))) as archive: names = archive.getnames()
        self.assertIn('modules/mod-hello/src/hello.cpp', names); self.assertNotIn('data/sql/base/db_world/x.sql', names)
        self.assertNotIn('modules/mod-hello/data/sql/db-world/hello.sql', names); self.assertNotIn('client/huge.mpq', names)
        log = self.build(kit, work)
        self.assertIn('left out 0003-gone.patch: there is no src/server/old in this version', log)
        self.assertIn('0003-gone.patch', (work / '.azm/state/patches.left-out').read_text())
        world = subprocess.run([work / 'stage/bin/worldserver', '-v'], capture_output=True, text=True).stdout
        self.assertEqual(world, f'world {FIRST[:12]}+ {50 + 7 + 2}\n')

        # The next version, packed as a tar.gz: the change its author made is the recipe's own patch, one file differs.
        code, done, document = self.make(tar_source(self.root / 'two.tar.gz', self.files(player='return 50;'), SECOND), SECOND, self.root / 'kit2')
        self.assertEqual(code, 0, done)
        work.rename(self.root / 'before')
        log = self.build(self.root / 'kit2', work)
        self.assertIn('left out 0002-player.patch: this version already has it', log)
        world = subprocess.run([work / 'stage/bin/worldserver', '-v'], capture_output=True, text=True).stdout
        self.assertEqual(world, f'world {SECOND[:12]}+ {50 + 7 + 2}\n')
        if shutil.which('ccache'):
            stats = dict(line.split('\t') for line in (work / '.azm/state/ccache').read_text().splitlines() if '\t' in line)
            hits = int(stats['direct_cache_hit']) + int(stats['preprocessed_cache_hit'])
            # Recompiled: only what includes the new revision. The rest, and the precompiled headers, come from the first build.
            self.assertGreaterEqual(hits, 4, stats); self.assertLessEqual(int(stats['cache_miss']), 3, stats)

    def test_sources_that_cannot_be_built(self):
        def fails(files, reason, commit=FIRST, stored=FIRST, document=None):
            keep, self.document = self.document, document or self.document
            code, last, _ = self.make(zip_source(self.root / 'x.zip', files, stored), commit, self.root / 'kit')
            self.document = keep
            self.assertEqual(code, 1); self.assertRegex(last['reason'], reason); self.assertFalse((self.root / 'kit').exists())
        fails({'CMakeLists.txt': 'x', 'src/a.cpp': 'y'}, 'not an AzerothCore server')
        fails(self.files(), 'another commit', commit=SECOND)
        wide = self.files(); header = 'src/server/game/Entities/Object/Updates/UpdateFields.h'
        wide[header] = wide[header].replace('0x004A', '0x01FE')
        fails(wide, '25 quest slots and bags of 254 slots; the recipe Small server says 25 and 36')
        fails(self.files() | {'modules/mod-hello/src/hello.cpp': 'twice'}, 'two of the stored sources hold modules/mod-hello/src/hello.cpp')


if __name__ == '__main__':
    unittest.main()
