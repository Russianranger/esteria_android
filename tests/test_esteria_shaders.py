"""Host tests for the Esteria shader helper with synthetic archives and the Esteria translator.

The translator, emitter and MPQ reader are the pinned Esteria client revision's own files, read
from ESTERIA_CUSTOM_CLIENT_SOURCE (a wowdecomp_esteria checkout holding that revision); the
compiler is a structural stand-in that writes a valid SPIR-V header, so GLSL validity and
rendering are not exercised here.
"""
import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
import zlib

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'runtime'))
import esteria_shaders as shaders  # noqa: E402
import shader_generation as storage  # noqa: E402
import stock_content_inspection as stock  # noqa: E402

REVISION = json.loads((ROOT / 'profiles/esteria/sources.lock.json').read_text())['sources']['client']['commit']
SOURCE = os.environ.get('ESTERIA_CUSTOM_CLIENT_SOURCE')
GENERATION = 'b' * 64
TOOLS = ('translate_shaders.py', 'bls/__init__.py', 'bls/archive.py', 'bls/dx9ir.py', 'bls/emitter.py',
         'bls/mpq_extract.py', 'bls/translate.py')
COMPILER = ('#!/usr/bin/env python3\nimport struct,sys\nout=sys.argv[sys.argv.index("-o")+1]\n'
            'stage=sys.argv[sys.argv.index("-S")+1]\n'
            'open(out,"wb").write(struct.pack("<10I",0x07230203,0x10000,0,3,0,(5<<16)|15,0 if stage=="vert" else 4,1,0x6e69616d,0))\n'
            'print("; SPIR-V structural fixture")\n')


def tokens(*words):
    return struct.pack('<%dI' % len(words), *words)


VERTEX = tokens(0xfffe0200, 0x0200001f, 0x80000000, 0x900f0000, 0x02000001, 0xc00f0000, 0x90e40000, 0xffff)
VERTEX_B = tokens(0xfffe0200, 0x0200001f, 0x80000000, 0x900f0000, 0x02000001, 0xc00f0000, 0x90e40000, 0x0000fffe, 0xffff)
PIXEL = tokens(0xffff0200, 0x02000001, 0x800f0800, 0xa0e40000, 0xffff)
PIXEL_B = tokens(0xffff0200, 0x0000fffe, 0x02000001, 0x800f0800, 0xa0e40000, 0xffff)
PIXEL_C = tokens(0xffff0200, 0x0000fffe, 0x0000fffe, 0x02000001, 0x800f0800, 0xa0e40000, 0xffff)
REFUSED = tokens(0xffff0200, 0x02000001, 0x800f0801, 0xa0e40000, 0xffff)       # oC1: a second render target
SHADER_MODEL_1 = tokens(0xffff0101, 0x00000001, 0x800f0000, 0xb0e40000, 0xffff)
MD5 = lambda code: hashlib.md5(code).hexdigest()  # noqa: E731
VS = r'Shaders\Vertex\vs_2_0\Basic.bls'
PS = r'Shaders\Pixel\ps_2_0\Basic.bls'


def container(*codes):
    data = bytearray(struct.pack('<3I', 0x47585348, 0x10003, len(codes)))
    for code in codes:
        data.extend(struct.pack('<IIHHI', 0, 0, 0, 0, len(code))); data.extend(code); data.extend(b'\0' * (-len(data) % 4))
    return bytes(data)


@unittest.skipUnless(SOURCE, 'the Esteria client source checkout is not supplied')
class EsteriaShaderTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(); self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.tools = self.root / 'tools'
        for name in TOOLS:
            target = self.tools / name; target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(subprocess.run(['git', '-C', SOURCE, 'show', REVISION + ':Tools/VulkanShaders/' + name],
                                              check=True, capture_output=True).stdout)
        compiler = self.tools / 'bin/glslangValidator'; compiler.parent.mkdir()
        compiler.write_text(COMPILER); compiler.chmod(0o700)
        files = {name: storage.identity(self.tools / name, 64 << 20) for name in storage.TOOL_FILES}
        (self.tools / 'shader-tools.json').write_bytes(storage.encoded(dict(formatVersion=1, clientRevision=REVISION, files=files)))
        self.reader, _ = stock.load_reader(self.tools, REVISION)
        self.mq = self.reader.mq
        self.client = self.root / 'client'; self.data = self.client / 'Data'
        self.archive('common.MPQ', {VS: container(VERTEX), PS: container(PIXEL)})
        self.archive('enUS/locale-enUS.MPQ', {})

    # -------------------------------------------------------------- a small MPQ writer

    def encrypt(self, data, key):
        out, seed = [], 0xEEEEEEEE
        for value in struct.unpack('<%dI' % (len(data) // 4), data[:len(data) // 4 * 4]):
            seed = (seed + self.mq.CT[0x400 + (key & 0xFF)]) & 0xFFFFFFFF
            out.append(value ^ ((key + seed) & 0xFFFFFFFF))
            key = ((((~key) << 0x15) + 0x11111111) | (key >> 0x0B)) & 0xFFFFFFFF
            seed = (value + seed + (seed << 5) + 3) & 0xFFFFFFFF
        return struct.pack('<%dI' % len(out), *out) + data[len(data) // 4 * 4:]

    def archive(self, name, members, *, listed=None, encrypted=(), deleted=(), listfile=True, version=0, raw=None):
        """members: {path: bytes}; listed names the (listfile) lines (default: every member)."""
        path = self.data / name; path.parent.mkdir(parents=True, exist_ok=True)
        if raw is not None:
            path.write_bytes(raw); return path
        files = [(member, data) for member, data in members.items()]
        files += [(member, b'') for member in deleted]
        if listfile:
            lines = list(members) + list(deleted) if listed is None else listed
            files.append(('(listfile)', '\r\n'.join(lines).encode('ascii')))
        header = 32 if version == 0 else 44
        payload, blocks = bytearray(), []
        for member, data in files:
            position, flags = header + len(payload), self.mq.FLAG_EXISTS | self.mq.FLAG_SINGLE_UNIT
            stored = data
            packed = b'\x02' + zlib.compress(data)
            if data and len(packed) < len(data):
                stored, flags = packed, flags | self.mq.FLAG_COMPRESS
            if member in deleted:
                flags = self.mq.FLAG_EXISTS | 0x02000000
            if member in encrypted:
                flags |= self.mq.FLAG_ENCRYPTED | self.mq.FLAG_FIX_KEY
                key = self.mq.hash_string(member.split('\\')[-1], 3)
                key = ((key + position) ^ len(data)) & 0xFFFFFFFF
                stored = self.encrypt(stored, key)
            blocks.append((position, len(stored), len(data), flags)); payload.extend(stored)
        size = 16
        while size < 2 * len(files): size *= 2
        table = [(0xFFFFFFFF, 0xFFFFFFFF, 0xFFFF, 0xFFFF, 0xFFFFFFFF)] * size
        for number, (member, _) in enumerate(files):
            slot = self.mq.hash_string(member, 0) % size
            while table[slot][-1] != 0xFFFFFFFF: slot = (slot + 1) % size
            table[slot] = (self.mq.hash_string(member, 1), self.mq.hash_string(member, 2), 0, 0, number)
        hashes = b''.join(struct.pack('<IIHHI', *row) for row in table)
        block_bytes = b''.join(struct.pack('<IIII', *row) for row in blocks)
        hash_start = header + len(payload); block_start = hash_start + len(hashes)
        head = struct.pack('<4sIIHHIIII', b'MPQ\x1a', header, block_start + len(block_bytes), version, 3,
                           hash_start, block_start, size, len(blocks))
        if version == 1: head += struct.pack('<QHH', 0, 0, 0)
        path.write_bytes(head + payload + self.encrypt(hashes, self.mq.hash_string('(hash table)', 3)) +
                         self.encrypt(block_bytes, self.mq.hash_string('(block table)', 3)))
        return path

    # -------------------------------------------------------------- running it

    def translate(self, out=None):
        """The translate child as the coordinator runs it, with its report."""
        out = out or self.root / 'out'
        report = self.root / 'left-out.json'
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()) as errors:
            result = shaders.translate_main(['--tools', str(self.tools), '--client-revision', REVISION, '--client', str(self.client),
                                             '--locale', 'enUS', '--glslang', str(self.tools / 'bin/glslangValidator'),
                                             '--out', str(out), '--report', str(report)])
        written = json.loads(report.read_text())
        return result, out, SimpleNamespace(counts=written['counts'], items=written, KINDS=shaders.Report.KINDS), errors.getvalue()

    def records(self, out):
        return {line.split()[1] for line in (out / 'manifest.txt').read_text().splitlines() if line.startswith('record ')}

    def test_many_archives_keep_only_their_listed_shader_entries(self):
        for number in range(40):
            self.archive('patch-%02d.MPQ' % number, {'Textures\\filler%d.blp' % index: b'x' * 64 for index in range(30)})
        self.archive('patch-ZZ.MPQ', {r'Shaders\Pixel\ps_2_0\Added.bls': container(PIXEL_B)})
        result, out, report, errors = self.translate()
        self.assertEqual(result, 0, errors)
        self.assertEqual(self.records(out), {MD5(VERTEX), MD5(PIXEL), MD5(PIXEL_B)})
        self.assertEqual(storage.validate_output(out).keys() >= {'manifest.txt', 'index.txt'}, True)
        opened, listed = shaders.open_providers(self.reader, self.data, 'enUS', shaders.Report())
        try:
            self.assertEqual(len(opened), 43)
            # Only shader entries stay: none for the filler archives, one each where a shader lives.
            self.assertEqual(sum(len(provider.block_table) for _, provider in opened), 3)
            self.assertEqual(listed, sorted([VS, PS, r'Shaders\Pixel\ps_2_0\Added.bls']))
        finally:
            for _, provider in opened: provider.close()

    def test_an_encrypted_listfile_and_container_are_read_and_win(self):
        self.archive('patch-Z.MPQ', {PS: container(PIXEL_B)}, encrypted=('(listfile)', PS))
        result, out, report, errors = self.translate()
        self.assertEqual(result, 0, errors)
        self.assertEqual(self.records(out), {MD5(VERTEX), MD5(PIXEL_B)})
        self.assertEqual(report.counts, {kind: 0 for kind in report.KINDS})

    def test_a_container_a_higher_archive_holds_without_listing_it_still_wins(self):
        self.archive('patch-Y.MPQ', {PS: container(PIXEL_B)}, listed=[])
        self.archive('patch-Z.MPQ', {VS: container(VERTEX_B)}, listfile=False)
        result, out, report, errors = self.translate()
        self.assertEqual(result, 0, errors)
        self.assertEqual(self.records(out), {MD5(VERTEX_B), MD5(PIXEL_B)})
        self.assertEqual(report.counts['listfiles'], 1)
        self.assertIn('no (listfile)', report.items['listfiles'][0]['reason'])

    def test_archives_whose_tables_cannot_be_read_are_left_out_and_reported(self):
        self.archive('patch-Y.MPQ', {PS: container(PIXEL_B)}, version=2)
        self.archive('patch-Z.MPQ', {}, raw=b'not an archive at all')
        result, out, report, errors = self.translate()
        self.assertEqual(result, 0, errors)
        self.assertEqual(self.records(out), {MD5(VERTEX), MD5(PIXEL)})
        self.assertEqual(report.counts['archives'], 2)
        self.assertEqual({item['archive'] for item in report.items['archives']}, {'patch-Y.MPQ', 'patch-Z.MPQ'})

    def test_a_standard_archive_that_cannot_be_read_stops_the_translation(self):
        self.archive('patch.MPQ', {}, raw=b'MPQ\x1a' + b'\xff' * 60)
        result, out, report, errors = self.translate()
        self.assertEqual(result, 2)
        self.assertIn('a standard archive the shader reader cannot open: patch.MPQ', errors)
        self.assertFalse((out / 'manifest.txt').exists())

    def test_missing_bad_and_deleted_containers_fall_back_one_profile_as_the_engine_does(self):
        vs3, ps3 = r'Shaders\Vertex\vs_3_0\Basic.bls', r'Shaders\Pixel\ps_3_0\Basic.bls'
        ps3_other = r'Shaders\Pixel\ps_3_0\Other.bls'
        self.archive('patch-A.MPQ', {ps3: container(PIXEL_C), r'Shaders\Pixel\ps_2_0\Other.bls': container(PIXEL_B),
                                     ps3_other: b'GXSH broken container'}, listed=[ps3, r'Shaders\Pixel\ps_2_0\Other.bls', ps3_other, vs3])
        self.archive('patch-B.MPQ', {}, deleted=(ps3,))
        result, out, report, errors = self.translate()
        self.assertEqual(result, 0, errors)
        # vs_3_0 is listed but held by no archive: vs_2_0. The ps_3_0 delete marker: ps_2_0. The bad
        # ps_3_0 Other container: its ps_2_0 one.
        self.assertEqual(self.records(out), {MD5(VERTEX), MD5(PIXEL), MD5(PIXEL_B)})
        self.assertEqual(report.counts['containers'], 1)
        self.assertEqual(report.items['containers'][0]['path'], ps3_other)

    def test_a_module_the_compiler_rejects_is_left_out_and_the_rest_published(self):
        self.archive('patch-Z.MPQ', {r'Shaders\Pixel\ps_2_0\Other.bls': container(PIXEL_B)})
        compiler = self.tools / 'bin/glslangValidator'
        # The stand-in rejects one module: the one translated from PIXEL_B.
        compiler.write_text(COMPILER.replace('stage=sys.argv', 'import os\nif "%s" in sys.argv[-1]: print("ERROR: rejected"); sys.exit(2)\nstage=sys.argv' % MD5(PIXEL_B), 1))
        files = {name: storage.identity(self.tools / name, 64 << 20) for name in storage.TOOL_FILES}
        (self.tools / 'shader-tools.json').write_bytes(storage.encoded(dict(formatVersion=1, clientRevision=REVISION, files=files)))
        result, out, report, errors = self.translate()
        self.assertEqual(result, 0, errors)
        self.assertEqual(self.records(out), {MD5(VERTEX), MD5(PIXEL)})
        self.assertEqual(report.counts['records'], 1)
        self.assertIn('compiler: ', report.items['records'][0]['reason'])
        self.assertEqual(report.items['records'][0]['md5'], MD5(PIXEL_B))
        self.assertEqual(report.counts['compiles'], 0)
        storage.validate_output(out)

    def test_each_module_is_compiled_once_and_companions_come_from_the_trial(self):
        weather = tokens(0xfffe0200, 0x0200001f, 0x80000000, 0x900f0000, 0x02000001, 0xc00f0000, 0x90e40000,
                         0x02000001, 0xc0010001, 0xa0000000, 0xffff)
        self.archive('patch-Z.MPQ', {r'Shaders\Vertex\vs_2_0\Weather.bls': container(weather)})
        calls = self.root / 'compiles.log'
        compiler = self.tools / 'bin/glslangValidator'
        record = 'open(%r, "a").write(sys.argv[-1].rsplit("/", 1)[-1] + chr(10))\nstage=sys.argv' % str(calls)
        compiler.write_text(COMPILER.replace('stage=sys.argv', record, 1))
        files = {name: storage.identity(self.tools / name, 64 << 20) for name in storage.TOOL_FILES}
        (self.tools / 'shader-tools.json').write_bytes(storage.encoded(dict(formatVersion=1, clientRevision=REVISION, files=files)))
        result, out, report, errors = self.translate()
        self.assertEqual(result, 0, errors)
        compiled = calls.read_text().split()
        self.assertEqual(len(compiled), len(set(compiled)))
        self.assertIn('companion ', (out / 'manifest.txt').read_text())
        self.assertEqual(len(compiled), sum(1 for name in storage.validate_output(out) if name.endswith('.spv')))
        self.assertFalse(any(path.name.startswith('.trial-compiles-') for path in self.root.iterdir()))

    def test_shader_model_one_and_refused_records_are_left_out_with_their_reason(self):
        self.archive('patch-Z.MPQ', {r'Shaders\Pixel\ps_1_1\Legacy.bls': container(SHADER_MODEL_1),
                                     r'Shaders\Pixel\ps_2_0\Targets.bls': container(REFUSED, PIXEL_B)})
        result, out, report, errors = self.translate()
        self.assertEqual(result, 0, errors)
        self.assertEqual(self.records(out), {MD5(VERTEX), MD5(PIXEL), MD5(PIXEL_B)})
        reasons = {item['record']: item['reason'] for item in report.items['records']}
        self.assertIn('shader model 1 stream', reasons['pixel Legacy:0'])
        self.assertIn('refused: oC1', reasons['pixel Targets:0'])
        self.assertEqual(report.counts['records'], 2)
        storage.validate_output(out)

    # -------------------------------------------------------------- the coordinator

    def import_store(self):
        game = self.root / 'game'; generation = game / 'generations' / GENERATION
        (generation / 'data').mkdir(parents=True)
        shutil.move(str(self.data), str(generation / 'data' / 'Data'))
        self.data = generation / 'data' / 'Data'
        (generation / 'complete').write_text('format=1\nclientBuild=12340\nrequest=%s\nsource=%s\n' % (GENERATION, 'c' * 64))
        (generation / 'journal.tsv').write_text('')
        (game / 'current').write_text(GENERATION + '\n')
        return game

    def generate(self, game, **options):
        with contextlib.redirect_stdout(io.StringIO()) as output:
            receipt = shaders.generate(self.root / 'store', game, GENERATION, self.tools, REVISION, 'enUS', **options)
        return receipt, output.getvalue()

    def test_the_coordinator_publishes_a_bound_receipt_and_reuses_it(self):
        self.archive('patch-Z.MPQ', {r'Shaders\Pixel\ps_1_1\Legacy.bls': container(SHADER_MODEL_1)})
        game = self.import_store()
        receipt, output = self.generate(game)
        inputs = receipt['inputs']
        self.assertEqual(inputs['contentProfile'], 'esteria-custom')
        self.assertEqual(set(inputs['preparationHelperFiles']), set(shaders.PREPARATION_HELPERS))
        self.assertEqual(inputs['preparationHelperSha256'], inputs['preparationHelperFiles']['esteria_shaders.py']['sha256'])
        self.assertEqual(inputs['clientRevision'], REVISION)
        store = self.root / 'store'
        self.assertEqual((store / 'current').read_text(), receipt['generation'] + '\n')
        generation = store / 'generations' / receipt['generation']
        left_out = json.loads((generation / 'left-out.json').read_text())
        self.assertEqual(left_out['counts']['records'], 1)
        self.assertIn('ESTERIA_SHADERS ', output)
        self.assertFalse(any((store / 'staging').iterdir()))
        before = (generation / 'receipt.json').stat().st_mtime_ns
        again, output = self.generate(game)
        self.assertEqual(again, receipt)
        self.assertNotIn('ESTERIA_SHADERS ', output)
        self.assertEqual((generation / 'receipt.json').stat().st_mtime_ns, before)

    def test_a_damaged_generation_is_rebuilt_only_with_repair_and_kept_aside(self):
        game = self.import_store()
        receipt, _ = self.generate(game)
        generation = self.root / 'store/generations' / receipt['generation']
        module = next((generation / 'shaders/pixel').glob('*.spv'))
        module.write_bytes(module.read_bytes() + b'\0\0\0\0')
        with self.assertRaisesRegex(storage.ShaderError, 'repair shaders'):
            self.generate(game)
        repaired, output = self.generate(game, repair=True)
        self.assertEqual(repaired['generation'], receipt['generation'])
        self.assertIn('ESTERIA_SHADERS ', output)
        self.assertEqual(len(list((self.root / 'store/damaged').iterdir())), 1)
        storage.validate_output(generation / 'shaders')

    def test_the_helper_closure_is_packaged_with_the_esteria_server_helpers(self):
        java = (ROOT / 'app/src/main/java/io/github/russianranger/esteria/runtime/EsteriaServer.java').read_text()
        packaged = set(re.findall(r'"([a-z_]+\.py)"', java.split('HELPERS', 1)[1].split(';', 1)[0]))
        gradle = (ROOT / 'app/esteria-profile.gradle').read_text()
        listed = set(re.findall(r"'([a-z_]+\.py)'", gradle.split('esteriaHelpers =', 1)[1].split(']', 1)[0]))
        self.assertLessEqual(set(shaders.PREPARATION_HELPERS), packaged)
        self.assertEqual(packaged, listed)
        sys.path.insert(0, str(ROOT))
        from tools import package_combined_android as combined
        self.assertEqual(set(combined.HELPER_SETS['esteria-server']), packaged)
        setup = (ROOT / 'app/src/main/java/io/github/russianranger/esteria/runtime/ShaderSetup.java').read_text()
        closure = set(re.findall(r'"([a-z_]+\.py)"', setup.split('ESTERIA_HELPER_FILES=', 1)[1].split(';', 1)[0]))
        self.assertEqual(closure, set(shaders.PREPARATION_HELPERS))


class EsteriaShaderProbeTests(unittest.TestCase):
    """The precomputed-hash lookup against the reader's own find, without the translator source."""

    def test_probe_matches_the_reader_lookup_for_locales_and_collisions(self):
        class Table(list):
            pass
        rows = [(0xFFFFFFFF, 0xFFFFFFFF, 0xFFFF, 0xFFFF, 0xFFFFFFFF)] * 8
        rows[3] = (11, 12, 0, 0, 0)        # neutral entry of the name
        rows[4] = (11, 12, 0x40c, 0, 1)    # its French entry
        rows[5] = (11, 99, 0, 0, 2)        # a different name in the same chain
        table = Table(rows)
        self.assertEqual(shaders.probe(table, 8, 3, (3, 11, 12), 0x40c, 'x'), 1)
        self.assertEqual(shaders.probe(table, 8, 3, (3, 11, 12), 0x409, 'x'), 0)
        self.assertIsNone(shaders.probe(table, 8, 3, (3, 11, 13), 0, 'x'))
        rows[6] = (21, 22, 0, 0, 7)
        with self.assertRaisesRegex(ValueError, 'invalid MPQ block index'):
            shaders.probe(Table(rows), 8, 3, (6, 21, 22), 0, 'x')


if __name__ == '__main__':
    unittest.main()
