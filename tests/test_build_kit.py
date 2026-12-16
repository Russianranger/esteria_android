"""Host tests for the AzeRRothMulti build kit tooling and its guest scripts.

The guest scripts run here for real (dash, CMake, Ninja, GNU patch and flock on the host) on a
tiny CMake project shaped like the Esteria recipe: a pristine source archive, a patch, a
FetchContent download provided by the kit, a git revision query answered by azm-revision, every
compile and link behind azm-slot. This is host evidence only; it says nothing about PRoot or a
device.
"""
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest

from tools import build_kit

GUEST = build_kit.GUEST
TOOLS = all(shutil.which(tool) for tool in ('cmake', 'ninja', 'cc', 'c++', 'patch', 'flock', 'readelf', 'dash'))


def tar_gz(path, files, top=''):
    with path.open('wb') as raw, gzip.GzipFile(filename='', fileobj=raw, mode='wb', mtime=0) as compressed:
        with tarfile.open(fileobj=compressed, mode='w', format=tarfile.GNU_FORMAT) as archive:
            for name, data in sorted(files.items()):
                info = tarfile.TarInfo((top + '/' if top else '') + name)
                info.size, info.mode = len(data), 0o644
                archive.addfile(info, io.BytesIO(data))


CMAKE = b'''cmake_minimum_required(VERSION 3.21)
project(tiny C CXX)
include(FetchContent)
FetchContent_Declare(
  lua52
  URL      https://www.lua.org/ftp/lua-5.2.4.tar.gz
  URL_HASH SHA256=@HASH@
)
FetchContent_Declare(
  luajit21
  GIT_REPOSITORY https://github.com/LuaJIT/LuaJIT.git
  GIT_TAG v2.1
)
FetchContent_MakeAvailable(lua52)
find_package(Git)
execute_process(COMMAND "${GIT_EXECUTABLE}" --version OUTPUT_VARIABLE gitversion)
if(NOT gitversion MATCHES "^git version [0-9]+\\.[0-9]+\\.[0-9]+")
  message(FATAL_ERROR "azm-revision must answer --version like git (AzerothCore checks it): ${gitversion}")
endif()
execute_process(COMMAND "${GIT_EXECUTABLE}" describe --long --match 0.1 --dirty=+ --abbrev=12 --always
  OUTPUT_VARIABLE rev OUTPUT_STRIP_TRAILING_WHITESPACE)
execute_process(COMMAND "${GIT_EXECUTABLE}" show -s --format=%ci OUTPUT_VARIABLE when OUTPUT_STRIP_TRAILING_WHITESPACE)
file(WRITE ${CMAKE_BINARY_DIR}/revision.h "#define REVISION \\"${rev} ${when}\\"\\n")
add_library(dep STATIC ${lua52_SOURCE_DIR}/dep.c)
add_executable(tinyserver main.cpp extra.cpp)
target_include_directories(tinyserver PRIVATE ${CMAKE_BINARY_DIR} ${lua52_SOURCE_DIR})
target_link_libraries(tinyserver dep)
install(TARGETS tinyserver DESTINATION bin)
# Like AzerothCore: an absolute destination computed at configure time.
install(FILES tiny.conf.dist DESTINATION ${CMAKE_INSTALL_PREFIX}/etc)
'''
MAIN = b'''#include <cstdio>
#include <cstring>
#include "revision.h"
extern "C" int dep_value(void);
int extra();
int main(int argc, char** argv) {
    if (argc > 1 && std::strcmp(argv[1], "--version") == 0) { std::printf("tiny %s %d\\n", REVISION, dep_value() + extra()); return 0; }
    return 1;
}
'''
EXTRA = b'int extra() { return 1; }\n'
PATCH = b'''diff --git a/extra.cpp b/extra.cpp
--- a/extra.cpp
+++ b/extra.cpp
@@ -1 +1 @@
-int extra() { return 1; }
+int extra() { return 41; }
'''


@unittest.skipUnless(TOOLS, 'CMake, Ninja, a C/C++ compiler, GNU patch, flock and dash are required')
class GuestBuildScripts(unittest.TestCase):
    def test_fta_recipe_is_the_esteria_configuration_without_eluna(self):
        self.assertEqual(sorted(build_kit.RECIPES), ['esteria', 'fta'])
        fta = build_kit.RECIPES['fta']
        self.assertNotIn('-DELUNA=ON', fta['configure'])
        self.assertNotIn('-DNOPCH=1', fta['configure'])  # FTA's scripts take their includes from ScriptPCH.h
        self.assertIn('-DCMAKE_CXX_FLAGS=-Wno-changes-meaning', fta['configure'])
        self.assertEqual([a for a in build_kit.ESTERIA['configure'] if a not in ('-DELUNA=ON', '-DNOPCH=1')],
                         list(fta['configure'][:-1]))
        self.assertIn('-DLUA_VERSION=lua52', fta['configure'])
        self.assertEqual(fta['fetch'], ('lua52',))
        self.assertEqual(build_kit.recipe_lock('fta'), build_kit.ROOT / 'profiles/fta/sources.lock.json')
        self.assertEqual(build_kit.recipe_lock('esteria'), build_kit.SERVER_LOCK)

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        root = Path(self.temporary.name)
        self.kit, self.work = root / 'kit', root / 'work'
        (self.kit / 'source/patches').mkdir(parents=True)
        (self.kit / 'downloads').mkdir()
        (self.kit / 'recipe').mkdir()
        (self.work / '.azm/bin').mkdir(parents=True)
        for script in GUEST.iterdir():
            target = self.work / '.azm/bin' / script.name
            shutil.copyfile(script, target)
            target.chmod(0o755)
        lua = self.kit / 'downloads/lua-5.2.4.tar.gz'
        tar_gz(lua, {'dep.c': b'int dep_value(void) { return 1; }\n'}, top='lua-5.2.4')
        digest = hashlib.sha256(lua.read_bytes()).hexdigest()
        tar_gz(self.kit / 'source/tiny-source.tar.gz', {
            'CMakeLists.txt': CMAKE.replace(b'@HASH@', digest.encode()), 'main.cpp': MAIN, 'extra.cpp': EXTRA,
            'tiny.conf.dist': b'Answer = 42\n'})
        (self.kit / 'source/patches/0001-extra.patch').write_bytes(PATCH)
        bin_dir = self.work / '.azm/bin'
        configure = ['-DCMAKE_BUILD_TYPE=RelWithDebInfo', '-DCMAKE_CXX_FLAGS_RELWITHDEBINFO=-O1 -DNDEBUG',
                     f'-DCMAKE_INSTALL_PREFIX={self.work}/stage',
                     f'-DCMAKE_C_COMPILER_LAUNCHER={bin_dir}/azm-slot', f'-DCMAKE_CXX_COMPILER_LAUNCHER={bin_dir}/azm-slot',
                     f'-DCMAKE_C_LINKER_LAUNCHER={bin_dir}/azm-slot', f'-DCMAKE_CXX_LINKER_LAUNCHER={bin_dir}/azm-slot',
                     f'-DGIT_EXECUTABLE={bin_dir}/azm-revision', '-DFETCHCONTENT_FULLY_DISCONNECTED=ON',
                     f'-DFETCHCONTENT_SOURCE_DIR_LUA52={self.work}/deps/lua-5.2.4']
        recipe = {'source.name': 'tiny-source.tar.gz\n', 'patches.list': '.\t0001-extra.patch\n',
                  'fetch.list': 'lua52\tlua-5.2.4.tar.gz\tlua-5.2.4\n', 'configure.args': ''.join(a + '\n' for a in configure),
                  'outputs.list': 'bin/tinyserver\tprogram\t--version\netc/tiny.conf.dist\tfile\t\n',
                  'revision.env': "REV_DESCRIBE='ccb64f091a3e+'\nREV_DATE='2026-11-20 12:00:00 +0000'\nREV_BRANCH='HEAD'\n"}
        for name, text in recipe.items():
            (self.kit / 'recipe' / name).write_text(text)
        machine = subprocess.run(['readelf', '-h', shutil.which('cc')], capture_output=True, text=True).stdout
        self.machine = next(line.split(':', 1)[1].strip() for line in machine.splitlines() if 'Machine:' in line)

    def step(self, name, jobs=3, check=True):
        environment = dict(os.environ, AZM_KIT=str(self.kit), AZM_WORK=str(self.work), AZM_JOBS=str(jobs),
                           AZM_ELF_MACHINE=self.machine)
        return subprocess.run(['dash', str(self.work / '.azm/bin/azm-build'), name], env=environment,
                              capture_output=True, text=True, check=check, timeout=300)

    def test_steps_build_offline_resume_and_check(self):
        for name in ('prepare', 'configure', 'compile', 'install', 'check'):
            result = self.step(name)
            self.assertIn('azm:', result.stdout, result.stderr)
        self.assertIn('ccb64f091a3e+ 2026-11-20 12:00:00 +0000 42', (self.work / 'build/revision.h').read_text() +
                      subprocess.run([self.work / 'stage/bin/tinyserver', '--version'], capture_output=True, text=True).stdout)
        outputs = (self.work / '.azm/outputs.sha256').read_text()
        self.assertIn('bin/tinyserver', outputs)
        self.assertIn('etc/tiny.conf.dist', outputs)
        # Every step is idempotent: a resumed build skips what is done.
        self.assertIn('already', self.step('prepare').stdout + self.step('configure').stdout)
        self.assertEqual(self.step('compile').returncode, 0)
        # The pristine kit is never changed.
        self.assertEqual(sorted(p.name for p in (self.kit / 'source').iterdir()), ['patches', 'tiny-source.tar.gz'])

    def test_measure_compiles_the_same_sample_at_a_worker_count(self):
        for name in ('prepare', 'configure'):
            self.step(name)
        environment = dict(os.environ, AZM_KIT=str(self.kit), AZM_WORK=str(self.work), AZM_JOBS='2',
                           AZM_MEASURE_OBJECTS='2', AZM_ELF_MACHINE=self.machine)
        runs = []
        for _ in range(2):
            result = subprocess.run(['dash', str(self.work / '.azm/bin/azm-build'), 'measure'], env=environment,
                                    capture_output=True, text=True, check=True, timeout=300)
            line = [l for l in result.stdout.splitlines() if l.startswith('azm-measure ')]
            self.assertEqual(len(line), 1, result.stdout)
            fields = dict(item.split('=') for item in line[0].split()[1:])
            self.assertEqual((fields['jobs'], fields['objects']), ('2', '2'))
            self.assertGreaterEqual(int(fields['millis']), 0)
            runs.append(fields)
        # The sample is fixed and each run compiles it again (removed first).
        self.assertEqual((self.work / '.azm/measure.targets').read_text().count('.o'), 2)
        self.assertIn('Building CXX', result.stdout)

    def test_rejected_patch_and_missing_step_fail(self):
        (self.kit / 'source/patches/0001-extra.patch').write_bytes(PATCH.replace(b'return 1;', b'return 7;'))
        failed = self.step('prepare', check=False)
        self.assertNotEqual(failed.returncode, 0)
        self.assertFalse((self.work / 'src').exists())
        self.assertNotEqual(self.step('configure', check=False).returncode, 0)

    def compiler_that_fails(self, when):
        # A C++ compiler that is SIGKILLed (as Android stops a background process) while compiling
        # extra.cpp: once, or every time.
        mark = self.work.parent / 'killed-once'
        wrapper = self.work.parent / 'failing-c++'
        test = f'[ ! -e {mark} ] && : > {mark} && kill -9 $$' if when == 'once' else 'kill -9 $$'
        wrapper.write_text(f'#!/bin/sh\ncase "$*" in *extra.cpp*) {test} ;; esac\nexec {shutil.which("c++")} "$@"\n')
        wrapper.chmod(0o755)
        args = self.kit / 'recipe/configure.args'
        args.write_text(args.read_text() + f'-DCMAKE_CXX_COMPILER={wrapper}\n')

    def test_a_job_stopped_by_android_runs_again_in_the_next_pass(self):
        self.compiler_that_fails('once')
        for name in ('prepare', 'configure'):
            self.step(name)
        result = self.step('compile')
        self.assertIn('compile pass 2 of 3', result.stdout)
        self.assertTrue((self.work / '.azm/state/compile.done').exists())
        for name in ('install', 'check'):
            self.step(name)

    def test_a_failure_that_repeats_ends_the_compile(self):
        self.compiler_that_fails('always')
        for name in ('prepare', 'configure'):
            self.step(name)
        environment = dict(os.environ, AZM_KIT=str(self.kit), AZM_WORK=str(self.work), AZM_JOBS='2', AZM_COMPILE_PASSES='2')
        result = subprocess.run(['dash', str(self.work / '.azm/bin/azm-build'), 'compile'], env=environment,
                                capture_output=True, text=True, timeout=300)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('the compile failed in 2 passes', result.stderr)
        self.assertEqual(result.stdout.count('FAILED:'), 2)
        self.assertFalse((self.work / '.azm/state/compile.done').exists())

    def test_every_process_of_a_step_is_sealed_from_internet_sockets(self):
        # A compiler wrapper deep in the build tree (ninja -> sh -> azm-slot -> wrapper) tries an
        # Internet socket and a Unix socket; the seal refuses the first only.
        record = self.work.parent / 'socket-attempts'
        wrapper = self.work.parent / 'curious-c++'
        attempt = ('import socket\n'
                   'for family, name in ((socket.AF_INET, "inet"), (socket.AF_UNIX, "unix")):\n'
                   '    try: socket.socket(family).close(); print(name, "opened")\n'
                   '    except PermissionError: print(name, "refused")\n')
        wrapper.write_text(f'#!/bin/sh\n{sys.executable} -I -c \'{attempt}\' >> {record}\nexec {shutil.which("c++")} "$@"\n')
        wrapper.chmod(0o755)
        args = self.kit / 'recipe/configure.args'
        args.write_text(args.read_text() + f'-DCMAKE_CXX_COMPILER={wrapper}\n')
        for name in ('prepare', 'configure', 'compile'):
            self.step(name)
        self.assertEqual((self.work / '.azm/state/seal').read_text().strip(), 'seccomp')
        lines = set(record.read_text().splitlines())
        self.assertEqual(lines, {'inet refused', 'unix opened'})
        # The unsealed control: the same attempt outside a step opens both.
        control = subprocess.run([sys.executable, '-I', '-c', attempt], capture_output=True, text=True, check=True).stdout
        self.assertIn('inet opened', control)

    def test_a_seal_that_cannot_be_made_is_reported(self):
        (self.work / '.azm/bin/azm-seal.c').write_text('this is not C\n')
        environment = dict(os.environ, AZM_KIT=str(self.kit), AZM_WORK=str(self.work), AZM_JOBS='1', AZM_REQUIRE_SEAL='1')
        required = subprocess.run(['dash', str(self.work / '.azm/bin/azm-build'), 'prepare'], env=environment,
                                  capture_output=True, text=True, timeout=300)
        self.assertNotEqual(required.returncode, 0)
        self.assertIn('the socket seal is required here and is unavailable: it did not compile', required.stderr)
        self.assertFalse((self.work / '.azm/state/prepare.done').exists())
        result = self.step('prepare')                      # on the device: a warning, and the step runs
        self.assertIn('warning: no socket seal (unavailable: it did not compile', result.stdout)
        self.assertTrue((self.work / '.azm/state/prepare.done').exists())

    def test_slot_gate_limits_concurrency_and_requeues(self):
        slots = self.work / '.azm/slots'
        slots.mkdir(parents=True)
        (slots / 'allowed').write_text('2\n')
        log = self.work / 'runs.log'
        command = ['dash', '-c', f'echo start >> {log}; sleep 2; echo done >> {log}']
        environment = dict(os.environ, AZM_SLOTS=str(slots))
        launcher = str(self.work / '.azm/bin/azm-slot')
        jobs = [subprocess.Popen(['dash', launcher, *command], env=environment) for _ in range(3)]
        time.sleep(0.8)
        self.assertEqual(log.read_text().count('start'), 2)   # the third waits for a slot
        # Requeue the job in slot 0: mark it, then stop its command (what the app does under memory pressure).
        pid = int((slots / 'job.0').read_text())
        (slots / 'requeue.0').write_text('')
        children = subprocess.run(['pgrep', '-P', str(pid)], capture_output=True, text=True).stdout.split()
        for child in children:
            os.kill(int(child), signal.SIGKILL)
        statuses = [job.wait(timeout=30) for job in jobs]
        self.assertEqual(statuses, [0, 0, 0])
        text = log.read_text()
        self.assertEqual(text.count('start'), 4)      # three jobs plus the requeued one again
        self.assertEqual(text.count('done'), 3)
        self.assertEqual((slots / 'requeued.log').read_text().count('requeued'), 1)
        self.assertFalse(list(slots.glob('job.*')))

    def test_only_one_waiting_job_looks_for_a_slot(self):
        # Under PRoot every process start is traced, so waiting jobs must not poll: one looks
        # (holding the gate) and the rest sleep in flock until it has a slot.
        slots = self.work / '.azm/slots'
        slots.mkdir(parents=True)
        (slots / 'allowed').write_text('1\n')
        log = self.work / 'runs.log'
        command = ['dash', '-c', f'echo start >> {log}; sleep 2.5']
        environment = dict(os.environ, AZM_SLOTS=str(slots))
        launcher = str(self.work / '.azm/bin/azm-slot')
        jobs = [subprocess.Popen(['dash', launcher, *command], env=environment)]
        time.sleep(0.5)
        jobs += [subprocess.Popen(['dash', launcher, *command], env=environment) for _ in range(3)]
        time.sleep(1.2)

        def children(pid):
            names = []
            for child in subprocess.run(['pgrep', '-P', str(pid)], capture_output=True, text=True).stdout.split():
                try:
                    names.append(Path(f'/proc/{child}/comm').read_text().strip())
                except OSError:
                    pass
            return names

        blocked = sum(1 for job in jobs[1:] if children(job.pid) == ['flock'])
        self.assertGreaterEqual(blocked, 2)              # two of the three waiters sleep in flock
        self.assertEqual(log.read_text().count('start'), 1)
        (slots / 'allowed').write_text('4\n')            # more workers: every waiter gets a slot
        statuses = [job.wait(timeout=30) for job in jobs]
        self.assertEqual(statuses, [0, 0, 0, 0])
        self.assertEqual(log.read_text().count('start'), 4)
        self.assertFalse(list(slots.glob('job.*')))

    def test_stop_marker_ends_waiting_jobs(self):
        slots = self.work / '.azm/slots'
        slots.mkdir(parents=True)
        (slots / 'allowed').write_text('1\n')
        (slots / 'stop').write_text('')
        result = subprocess.run(['dash', str(self.work / '.azm/bin/azm-slot'), 'true'],
                                env=dict(os.environ, AZM_SLOTS=str(slots)), capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 75)


class KitTooling(unittest.TestCase):
    def test_subset_rules(self):
        include = build_kit.ESTERIA['include']
        for path in ('src/server/game/Entities/Player.cpp', 'modules/mod-x/src/mod.cpp', 'deps/fmt/CMakeLists.txt',
                     'CMakeLists.txt', 'modules/mod-x/conf/mod.conf.dist', 'env/dist/etc/x.conf'):
            self.assertTrue(build_kit.included(path, include), path)
        for path in ('data/sql/base/db_world/x.sql', 'modules/mod-x/data/sql/db-world/x.sql', 'Harvested/x.cpp',
                     'modules/mod-x/mpq/Patch-F.mpq', 'modules/mod-x/client/Spell.dbc', 'exports/a.cpp',
                     'modules/mod-x/data/x.dbc1-battlemon', 'src/.git/config'):
            self.assertFalse(build_kit.included(path, include), path)
        self.assertTrue(build_kit.keep_member('src/big.cpp', 9 << 20, include))
        self.assertFalse(build_kit.keep_member('modules/mod-x/data/geometry.json', 9 << 20, include))

    def test_scan_finds_declared_downloads(self):
        text = CMAKE.replace(b'@HASH@', b'a' * 64)
        found = build_kit.scan_downloads([('deps/lualib/lua/CMakeLists.txt', 'file', text, None, 0)])
        by_name = {entry['content']: entry for entry in found}
        self.assertEqual(by_name['lua52']['urls'], ['https://www.lua.org/ftp/lua-5.2.4.tar.gz'])
        self.assertEqual(by_name['lua52']['urlHash'], 'SHA256=' + 'a' * 64)
        self.assertEqual(by_name['luajit21']['gitRepository'], 'https://github.com/LuaJIT/LuaJIT.git')
        self.assertEqual(by_name['lua52']['line'], 4)

    def test_recipe_files_and_identity(self):
        source = dict(archive='esteria-server-ccb64f09-source.tar.gz',
                      patches=[dict(file='0001-a.patch', directory='src/server/game/LuaEngine', sha256='0' * 64),
                               dict(file='0004-b.patch', directory='.', sha256='1' * 64)],
                      revision=dict(describe='ccb64f091a3e+', date='2026-11-20 12:00:00 +0000', branch='HEAD'))
        provided = [dict(content='lua52', file='lua-5.2.4.tar.gz', top='lua-5.2.4')]
        files, configure = build_kit.recipe_files(source, provided)
        self.assertIn('-DFETCHCONTENT_SOURCE_DIR_LUA52=/work/deps/lua-5.2.4', configure)
        self.assertEqual(files['recipe/patches.list'], b'src/server/game/LuaEngine\t0001-a.patch\n.\t0004-b.patch\n')
        self.assertIn(b"REV_DATE='2026-11-20 12:00:00 +0000'", files['recipe/revision.env'])
        self.assertTrue(files['recipe/outputs.list'].startswith(b'bin/authserver\tprogram\t--version\n'))
        pins = {'a': dict(bytes=1, sha256='0' * 64)}
        self.assertEqual(build_kit.kit_identity(pins), build_kit.kit_identity(dict(pins)))
        self.assertNotEqual(build_kit.kit_identity(pins), build_kit.kit_identity({'a': dict(bytes=2, sha256='0' * 64)}))

    def test_resolve_follows_directory_and_file_links(self):
        entries = {'bin': ('symlink', 'usr/bin'), 'usr': ('directory', None), 'usr/bin': ('directory', None),
                   'usr/bin/sh': ('symlink', 'dash'), 'usr/bin/dash': ('file', {}),
                   'usr/bin/gcc': ('symlink', 'gcc-13'), 'usr/bin/gcc-13': ('symlink', 'aarch64-linux-gnu-gcc-13'),
                   'usr/bin/aarch64-linux-gnu-gcc-13': ('file', {}), 'usr/bin/up': ('symlink', '../bin/dash')}
        self.assertEqual(build_kit.resolve(entries, 'bin/sh'), 'usr/bin/dash')
        self.assertEqual(build_kit.resolve(entries, 'usr/bin/gcc'), 'usr/bin/aarch64-linux-gnu-gcc-13')
        self.assertEqual(build_kit.resolve(entries, 'usr/bin/up'), 'usr/bin/dash')
        with self.assertRaisesRegex(ValueError, 'required-tool-missing'):
            build_kit.resolve(entries, 'usr/bin/cmake')

    def test_verify_rejects_changed_and_extra_files(self):
        with tempfile.TemporaryDirectory() as folder:
            kit = Path(folder)
            (kit / 'recipe').mkdir()
            (kit / 'recipe/a').write_bytes(b'a')
            files = {'recipe/a': dict(bytes=1, sha256=hashlib.sha256(b'a').hexdigest())}
            document = dict(formatVersion=1, scope='azerrothmulti-build-kit', files=files, kitId=build_kit.kit_identity(files))
            (kit / 'kit.json').write_text(json.dumps(document))
            self.assertEqual(build_kit.verify(kit)['files'], 1)
            (kit / 'recipe/b').write_bytes(b'b')
            with self.assertRaisesRegex(ValueError, 'kit-file-set-differs'):
                build_kit.verify(kit)
            (kit / 'recipe/b').unlink()
            (kit / 'recipe/a').write_bytes(b'x')
            with self.assertRaisesRegex(ValueError, 'kit-file-differs'):
                build_kit.verify(kit)


if __name__ == '__main__':
    unittest.main()
