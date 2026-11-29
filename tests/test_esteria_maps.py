"""Host tests for the Esteria map pack helper, with scripted stand-ins for the native tools.

The stand-ins write the real file formats' headers and model references, so the phase reuse,
model-reference parsing, stock navigation reuse and one-map navigation runs are exercised; the
real extractors and generator run only on ARM64 hosts and devices.
"""
import hashlib
import json
import os
import stat
import struct
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'runtime'))
import esteria_maps as maps  # noqa: E402
import server_data_generation as gen  # noqa: E402
import shader_generation as storage  # noqa: E402

GENERATION = 'a' * 64
NAV_SHA = 'f' * 64


def spawn(name, flags=1):
    raw = name.encode()
    body = struct.pack('<IHI', flags, 0, 7) + struct.pack('<7f', *([0.0] * 7))
    if flags & 4: body += struct.pack('<6f', *([0.0] * 6))
    return body + struct.pack('<I', len(raw)) + raw


def vmtile(*names):
    return maps.VMAP_MAGIC + struct.pack('<I', len(names)) + b''.join(spawn(n) + struct.pack('<I', i) for i, n in enumerate(names))


def vmtree(global_model=None):
    tree = maps.VMAP_MAGIC + bytes([0 if global_model else 1]) + b'NODE' + struct.pack('<6f', *([0.0] * 6))
    tree += struct.pack('<I', 2) + struct.pack('<2I', 0, 0) + struct.pack('<I', 1) + struct.pack('<I', 0) + b'GOBJ'
    return tree + (spawn(global_model, 1 | 4) if global_model else b'')


def map_tile(seed):
    return b'MAPS' + struct.pack('<II', 9, 12340) + seed.encode() * 8


EXTRACTOR = r'''#!/usr/bin/env python3
import os, sys, json, struct
from pathlib import Path
args = sys.argv[1:]
if args == ['--esteria-order-capabilities']:
    print(os.environ.get('FAKE_CAPABILITY', 'esteria-classical-ordered-providers-v1; archive/folder/prefix; no conversion qualification')); sys.exit(0)
spec = json.loads(Path(os.environ['FAKE_SPEC']).read_text())
name = Path(sys.argv[0]).name
log = Path(os.environ['FAKE_SPEC']).parent / 'calls.log'
with log.open('a') as calls: calls.write(name + ' ' + ' '.join(a for a in args if not a.startswith('/')) + '\n')
def put(rel, hexdata):
    path = Path(rel); path.parent.mkdir(parents=True, exist_ok=True); path.write_bytes(bytes.fromhex(hexdata))
if name == 'map_extractor':
    assert '--esteria-order' in args and args[-4:] == ['-o', '.', '-e', '7'], args
    for rel, data in spec['maps'].items(): put(rel, data)
elif name == 'vmap4_extractor':
    put('Buildings/dir_bin', '00')
elif name == 'vmap4_assembler':
    assert args[0].endswith('Buildings')
    os.chdir(args[1])
    for rel, data in spec['vmaps'].items(): put(rel, data)
elif name == 'mmaps_generator':
    value = int(args[0]); assert args[1:5] == ['--config', args[2], '--threads', args[4]] and args[5] == '--silent'
    if os.environ.get('FAKE_FAIL_MAP') == str(value):
        sys.exit(3)
    Path('mmaps').mkdir(exist_ok=True)
    Path('mmaps/%03d.mmap' % value).write_bytes(b'\x01' * 28)
    payload = ('built-%d' % value).encode()
    Path('mmaps/%03d0101.mmtile' % value).write_bytes(struct.pack('<4I', 0x4D4D4150, 7, 20, len(payload)) + b'\x00' * 40 + payload)
'''


class EsteriaMapPackTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(); self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.tools = self.root / 'tools'; self.navigation = self.root / 'navigation'
        for name in ('map_extractor', 'vmap4_extractor', 'vmap4_assembler'):
            self.script(self.tools / 'bin' / name)
        self.script(self.navigation / 'bin' / 'mmaps_generator')
        (self.tools / 'etc').mkdir(); (self.tools / 'etc/mmaps-config.yaml').write_text('dataDir: "./"\n')
        self.game = self.root / 'game'
        data = self.game / 'generations' / GENERATION / 'data'
        for name in ('Data/common.MPQ', 'Data/enUS/locale-enUS.MPQ', 'Data/enUS/speech-enUS.MPQ', 'Data/patch-A.MPQ'):
            (data / name).parent.mkdir(parents=True, exist_ok=True); (data / name).write_bytes(b'MPQ\x1a' + name.encode())
        (self.game / 'current').write_text(GENERATION + '\n')
        (self.game / 'generations' / GENERATION / 'complete').write_text(
            'format=1\nclientBuild=12340\nrequest=%s\nsource=%s\n' % (GENERATION, 'b' * 64))
        (self.game / 'generations' / GENERATION / 'journal.tsv').write_text('journal\n')
        self.store = self.root / 'store'
        self.spec = self.root / 'spec.json'
        os.environ['FAKE_SPEC'] = str(self.spec)
        self.addCleanup(os.environ.pop, 'FAKE_SPEC', None)
        self.terrain = {'maps/0000101.map': map_tile('a'), 'maps/11711010.map': map_tile('c'),
                        'dbc/Map.dbc': b'WDBC' + b'\x00' * 16, 'Cameras/FlyBy.m2': b'MD20camera'}
        self.models = {'vmaps/000.vmtree': vmtree(), 'vmaps/000_01_01.vmtile': vmtile('Tree.m2'),
                       'vmaps/Tree.m2.vmo': maps.VMAP_MAGIC + b'tree',
                       'vmaps/1171.vmtree': vmtree('Castle.wmo'), 'vmaps/Castle.wmo.vmo': maps.VMAP_MAGIC + b'castle'}
        self.write_spec()
        selection_digest = 'e' * 64
        self.selection = {'files': {'etc/mmaps-config.yaml': gen.MMAP_CONFIG}}
        originals = gen.tools_verified, maps.navigation_tool
        gen.tools_verified = lambda tools, selection: selection_digest
        maps.navigation_tool = lambda navigation, sha: (navigation / 'bin/mmaps_generator',
                                                       {'bytes': 1, 'sha256': sha})
        self.addCleanup(lambda: (setattr(gen, 'tools_verified', originals[0]), setattr(maps, 'navigation_tool', originals[1])))
        self.selection_digest = selection_digest

    def script(self, path):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(EXTRACTOR.replace('#!/usr/bin/env python3', '#!' + sys.executable))
        path.chmod(0o755)

    def write_spec(self):
        self.spec.write_text(json.dumps({'maps': {k: v.hex() for k, v in self.terrain.items()},
                                         'vmaps': {k.partition('/')[2]: v.hex() for k, v in self.models.items()}}))

    def stock_world(self, *, tree=None):
        """A stock generation whose map 0 inputs equal this client's, with its own navigation."""
        key = 'd' * 64
        root = self.root / 'stock' / key
        files = dict(self.terrain); files.update(self.models)
        for name in ('maps/11711010.map', 'vmaps/1171.vmtree', 'vmaps/Castle.wmo.vmo'): files.pop(name)  # no custom maps in stock
        files['vmaps/000_01_01.vmtile'] = tree or files['vmaps/000_01_01.vmtile']
        payload = b'stock-0'
        files['mmaps/000.mmap'] = b'\x02' * 28
        files['mmaps/0000101.mmtile'] = struct.pack('<4I', 0x4D4D4150, 7, 20, len(payload)) + b'\x00' * 40 + payload
        rows = {}
        for name, raw in files.items():
            path = root / 'data' / name; path.parent.mkdir(parents=True, exist_ok=True); path.write_bytes(raw)
            rows[name] = {'bytes': len(raw), 'sha256': hashlib.sha256(raw).hexdigest()}
        (root / 'receipt.json').write_text(json.dumps({'scope': gen.SCOPE, 'generation': key, 'files': rows,
                                                       'inputs': {'toolSelectionSha256': self.selection_digest}}))
        return maps.StockWorld(root, self.selection_digest), root

    def generate(self, stock=None):
        return maps.generate(self.store, self.game, GENERATION, self.tools, self.selection, self.navigation, NAV_SHA,
                             'enUS', threads=2, stock=stock)

    def calls(self):
        log = self.root / 'calls.log'
        return log.read_text().splitlines() if log.exists() else []

    def test_model_references_follow_the_vmap_formats(self):
        self.assertEqual(maps.tile_models(vmtile('A.m2', 'B.wmo', 'A.m2')), {'A.m2', 'B.wmo'})
        self.assertEqual(maps.tree_models(vmtree()), set())
        self.assertEqual(maps.tree_models(vmtree('Castle.wmo')), {'Castle.wmo'})
        with self.assertRaises(ValueError): maps.tile_models(vmtile('A.m2')[:-3])
        with self.assertRaises(ValueError): maps.tile_models(b'VMAP_4.7' + b'\x00' * 8)
        with self.assertRaises(ValueError): maps.tile_models(vmtile('../escape'))

    def test_archives_above_the_stock_planner_bound_are_accepted_only_inside_the_override(self):
        import extractor_order as order
        before = order.MAX_FILE
        with maps.any_archive_size():
            self.assertGreaterEqual(order.MAX_FILE, 1 << 50)
        self.assertEqual(order.MAX_FILE, before)

    def test_map_ids_cover_three_and_four_digit_maps(self):
        self.assertEqual(maps.map_id('maps/0003232.map'), 0)
        self.assertEqual(maps.map_id('maps/11713245.map'), 1171)
        self.assertEqual(maps.map_id('vmaps/1171_45_32.vmtile'), 1171)
        self.assertEqual(maps.map_id('vmaps/530.vmtree'), 530)
        self.assertEqual(maps.map_id('mmaps/50000101.mmtile'), 5000)
        self.assertEqual(maps.map_id('mmaps/571.mmap'), 571)
        self.assertIsNone(maps.map_id('vmaps/Tree.m2.vmo'))
        self.assertEqual(maps.maps_in({'maps/0000101.map': 1, 'vmaps/1171.vmtree': 1, 'vmaps/Tree.m2.vmo': 1}), [0, 1171])

    def test_matching_maps_copy_stock_navigation_and_custom_maps_are_built(self):
        stock, stock_root = self.stock_world()
        receipt = self.generate(stock)
        self.assertEqual(receipt['navigation']['copied'], [0])
        self.assertEqual(receipt['navigation']['built'], [1171])
        pack = self.store / 'generations' / receipt['generation'] / 'data'
        self.assertEqual((pack / 'mmaps/0000101.mmtile').read_bytes()[-7:], b'stock-0')
        self.assertTrue((pack / 'mmaps/11710101.mmtile').read_bytes().endswith(b'built-1171'))
        self.assertEqual([c for c in self.calls() if c.startswith('mmaps_generator')], ['mmaps_generator 1171 --config --threads 2 --silent'])
        # Copied, never linked: the stock world's files keep their link count.
        self.assertEqual((stock_root / 'data/mmaps/0000101.mmtile').stat().st_nlink, 1)
        self.assertEqual((self.store / 'current').read_text(), receipt['generation'] + '\n')
        self.assertFalse((self.store / 'staging' / receipt['generation']).exists())
        self.assertEqual(set(receipt['files']), {name for name in receipt['files'] if name.split('/')[0] in maps.TERRAIN})
        self.assertNotIn('dbc/Map.dbc', receipt['files'])

    def test_a_changed_model_rebuilds_that_map(self):
        stock, _ = self.stock_world(tree=vmtile('Bush.m2'))
        receipt = self.generate(stock)
        self.assertEqual(receipt['navigation']['copied'], [])
        self.assertEqual(receipt['navigation']['built'], [0, 1171])

    def test_a_stock_map_without_navigation_is_built(self):
        stock, root = self.stock_world()
        for name in ('mmaps/000.mmap', 'mmaps/0000101.mmtile'): stock.files.pop(name)
        self.assertEqual(self.generate(stock)['navigation']['built'], [0, 1171])

    def test_without_a_stock_world_every_map_is_built(self):
        receipt = self.generate()
        self.assertEqual(receipt['navigation']['built'], [0, 1171])
        self.assertIsNone(receipt['stockWorld'])

    def test_an_incomparable_stock_world_is_not_reused(self):
        stock, _ = self.stock_world()
        stock.comparable = False
        self.assertEqual(self.generate(stock)['navigation']['built'], [0, 1171])

    def test_junk_and_transport_maps_are_left_out_as_a_complete_run_would(self):
        self.terrain['maps/0130101.map'] = map_tile('t'); self.terrain['maps/5820101.map'] = map_tile('s')
        self.write_spec()
        receipt = self.generate()
        self.assertEqual(receipt['navigation']['skipped'], [13, 582])
        self.assertNotIn('mmaps/013.mmap', receipt['files'])

    def test_interrupted_navigation_resumes_at_the_unfinished_map(self):
        os.environ['FAKE_FAIL_MAP'] = '1171'; self.addCleanup(os.environ.pop, 'FAKE_FAIL_MAP', None)
        with self.assertRaises(ValueError):
            self.generate()
        before = self.calls()
        self.assertEqual(sum(c.startswith('map_extractor') for c in before), 1)
        # Two attempts: two workers, then one worker for the same map.
        self.assertEqual([c for c in before if c.startswith('mmaps_generator 1171')],
                         ['mmaps_generator 1171 --config --threads 2 --silent', 'mmaps_generator 1171 --config --threads 1 --silent'])
        os.environ.pop('FAKE_FAIL_MAP')
        receipt = self.generate()
        after = self.calls()[len(before):]
        self.assertFalse(any(c.startswith(('map_extractor', 'vmap4_')) for c in after), after)
        self.assertEqual([c for c in after if c.startswith('mmaps_generator')], ['mmaps_generator 1171 --config --threads 2 --silent'])
        self.assertEqual(receipt['navigation']['built'], [0, 1171])

    def test_an_existing_pack_is_verified_and_reused(self):
        first = self.generate()
        count = len(self.calls())
        again = self.generate()
        self.assertTrue(again['reused'])
        self.assertEqual(again['generation'], first['generation'])
        self.assertEqual(len(self.calls()), count)
        pack = self.store / 'generations' / first['generation'] / 'data'
        (pack / 'maps/0000101.map').write_bytes(map_tile('z'))
        with self.assertRaisesRegex(ValueError, 'changed'):
            self.generate()

    def test_a_different_capability_stops_before_extraction(self):
        os.environ['FAKE_CAPABILITY'] = 'stock'; self.addCleanup(os.environ.pop, 'FAKE_CAPABILITY', None)
        with self.assertRaisesRegex(ValueError, 'capability'):
            self.generate()
        self.assertEqual(self.calls(), [])

    def test_the_navigation_configuration_must_be_the_pinned_source_file(self):
        self.selection = {'files': {'etc/mmaps-config.yaml': {'bytes': 1, 'sha256': '0' * 64}}}
        with self.assertRaisesRegex(ValueError, 'configuration'):
            self.generate()


if __name__ == '__main__':
    unittest.main()
