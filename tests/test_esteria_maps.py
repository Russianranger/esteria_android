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
import zlib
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


def mpq_encrypt(words, key):
    seed2, out = 0xEEEEEEEE, []
    for plain in words:
        seed2 = (seed2 + maps.CRYPT[0x400 + (key & 0xFF)]) & maps.MASK32
        out.append(plain ^ ((key + seed2) & maps.MASK32))
        key = ((((~key) << 0x15) + 0x11111111) & maps.MASK32) | (key >> 0x0B)
        seed2 = (plain + seed2 + (seed2 << 5) + 3) & maps.MASK32
    return struct.pack('<%dI' % len(out), *out)


def mpq(files=None, *, listfile=True, listfile_flags=None, version=0, names=None, sectored=False):
    """A small MPQ written the way archive editors write one: members, then the hash and block tables."""
    files = dict(files or {'DBFilesClient\\Map.dbc': b'WDBC' + b'\x00' * 16})
    if listfile:
        listed = names if names is not None else list(files)
        files['(listfile)'] = b''.join(name.encode('latin-1') + b'\r\n' for name in listed)
    header = 32 if version == 0 else 44
    body, blocks = bytearray(), []
    for name, raw in files.items():
        flags = maps.MPQ_EXISTS | maps.MPQ_SINGLE_UNIT
        packed = b'\x02' + zlib.compress(raw)
        if sectored and name == '(listfile)':
            # 4096-byte sectors behind their offset table, each zlib compressed when that is smaller.
            flags = maps.MPQ_EXISTS | maps.MPQ_COMPRESS
            sectors = [raw[at:at + 4096] for at in range(0, len(raw), 4096)]
            units = [b'\x02' + zlib.compress(part) if len(zlib.compress(part)) + 1 < len(part) else part for part in sectors]
            offsets = [4 * (len(units) + 1)]
            for unit in units: offsets.append(offsets[-1] + len(unit))
            data = struct.pack('<%dI' % len(offsets), *offsets) + b''.join(units)
        elif len(packed) < len(raw):
            flags |= maps.MPQ_COMPRESS; data = packed
        else:
            data = raw
        if name == '(listfile)' and listfile_flags is not None: flags = listfile_flags
        blocks.append((header + len(body), len(data), len(raw), flags)); body += data
    count = 16
    while count < 2 * len(files): count *= 2
    table = [0xFFFFFFFF] * (4 * count)
    for index, name in enumerate(files):
        slot = maps.mpq_hash(name, 0) & (count - 1)
        while table[4 * slot + 3] != 0xFFFFFFFF: slot = (slot + 1) & (count - 1)
        table[4 * slot:4 * slot + 4] = [maps.mpq_hash(name, 1), maps.mpq_hash(name, 2), 0, index]
    hash_offset = header + len(body)
    block_offset = hash_offset + 16 * count
    size = block_offset + 16 * len(blocks)
    head = struct.pack('<4sIIHHIIII', b'MPQ\x1a', header, size, version, 3, hash_offset, block_offset, count, len(blocks))
    if version == 1: head += struct.pack('<QHH', 0, 0, 0)
    flat = [value for row in blocks for value in row]
    return head + bytes(body) + mpq_encrypt(table, maps.mpq_hash('(hash table)', 3)) + \
        mpq_encrypt(flat, maps.mpq_hash('(block table)', 3))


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
if '--esteria-order' in args:
    order = Path(args[args.index('--esteria-order') + 1])
    (Path(os.environ['FAKE_SPEC']).parent / 'order.tsv').write_bytes(order.read_bytes())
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
        # The profile's own navigation configuration beside its generator, pinned like the real one.
        (self.navigation / 'etc').mkdir()
        self.navigation_config = self.navigation / 'etc/mmaps-config.yaml'
        self.navigation_config.write_text('dataDir: "./"\n# seamless seas\n')
        original_config = maps.NAVIGATION_CONFIG
        maps.NAVIGATION_CONFIG = maps.storage.identity(self.navigation_config, 1 << 20)
        self.addCleanup(setattr, maps, 'NAVIGATION_CONFIG', original_config)
        self.game = self.root / 'game'
        data = self.game / 'generations' / GENERATION / 'data'
        for name in ('Data/common.MPQ', 'Data/enUS/locale-enUS.MPQ', 'Data/enUS/speech-enUS.MPQ', 'Data/patch-A.MPQ'):
            (data / name).parent.mkdir(parents=True, exist_ok=True)
            (data / name).write_bytes(mpq({'DBFilesClient\\Map.dbc': name.encode() * 3}))
        self.data = data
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

    def test_the_navigation_configuration_must_be_the_pinned_one(self):
        self.navigation_config.write_text('dataDir: "./"\n# another configuration\n')
        with self.assertRaisesRegex(ValueError, "navigation configuration differs"):
            self.generate()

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

    # ------------------------------------------------------------ custom client archives

    def archive(self, raw, name='probe.MPQ'):
        path = self.root / name; path.write_bytes(raw); return path

    def test_the_archive_check_accepts_what_the_ordered_reader_opens(self):
        self.assertIsNone(maps.archive_problem(self.archive(mpq())))
        many = ['World\\Maps\\Custom\\Custom_%02d_%02d.adt' % (x, y) for x in range(20) for y in range(20)]
        self.assertIsNone(maps.archive_problem(self.archive(mpq(sectored=True, names=many))))
        self.assertIn('ASCII path rule', maps.archive_problem(self.archive(mpq(sectored=True, names=many + ['World\\\xe9.blp']))))
        self.assertIsNone(maps.archive_problem(self.archive(mpq(version=1))))
        # libmpq finds a header at a later 512-byte step, behind user data.
        self.assertIsNone(maps.archive_problem(self.archive(b'MPQ\x1b' + b'\x00' * 508 + mpq())))
        # An empty listfile lists nothing and is accepted.
        self.assertIsNone(maps.archive_problem(self.archive(mpq({'a.txt': b'x'}, names=[]))))

    def test_the_archive_check_names_what_the_ordered_reader_refuses(self):
        cases = {
            'no MPQ v0/v1 header': os.urandom(4096).replace(b'MPQ', b'mpq'),
            'no (listfile)': mpq(listfile=False),
            'encrypted (listfile)': mpq(listfile_flags=maps.MPQ_EXISTS | maps.MPQ_SINGLE_UNIT | maps.MPQ_ENCRYPTED),
            '(listfile) is marked deleted': mpq(listfile_flags=maps.MPQ_EXISTS | maps.MPQ_DELETE_MARKER),
            "ASCII path rule": mpq(names=['Interface\\\xc9t\xe9.blp']),
            '260 bytes': mpq(names=['a' * 300]),
        }
        newer = bytearray(mpq()); struct.pack_into('<H', newer, 12, 2); cases['no MPQ v0/v1 header where'] = bytes(newer)
        odd = bytearray(mpq()); struct.pack_into('<I', odd, 24, 12); cases['hash table size'] = bytes(odd)
        for expected, raw in cases.items():
            with self.subTest(expected):
                self.assertIn(expected, maps.archive_problem(self.archive(raw)) or '')
        saved = maps.READER_MAX_ARCHIVE; maps.READER_MAX_ARCHIVE = 64
        try:
            self.assertIn('16 GiB', maps.archive_problem(self.archive(mpq())))
        finally:
            maps.READER_MAX_ARCHIVE = saved

    def test_archives_and_folders_the_reader_refuses_are_left_out_and_loose_folders_ignored(self):
        (self.data / 'Data/patch-B.MPQ').write_bytes(os.urandom(2048).replace(b'MPQ', b'mpq'))
        bad = self.data / 'Data/patch-C.MPQ/Interface'; bad.mkdir(parents=True)
        (bad / '\u0422\u0435\u0441\u0442.blp').write_bytes(b'x')
        good = self.data / 'Data/patch-D.MPQ/World/Maps/Custom'; good.mkdir(parents=True)
        (good / 'Custom.wdt').write_bytes(b'MVER')
        loose = self.data / 'Data/World/\u041a\u0430\u0440\u0442\u0430'; loose.mkdir(parents=True)
        (loose / 'x.blp').write_bytes(b'loose')
        import contextlib, io
        events = io.StringIO()
        with contextlib.redirect_stdout(events):
            receipt = self.generate()
        inventory = [json.loads(line) for line in events.getvalue().splitlines() if '"provider-inventory"' in line]
        self.assertEqual(len(inventory), 1)
        self.assertIn('4 archives', inventory[0]['detail']); self.assertIn('1 folder archives (1 files)', inventory[0]['detail'])
        self.assertIn('2 left out', inventory[0]['detail']); self.assertIn('1 other Data entries', inventory[0]['detail'])
        self.assertTrue(any('"archives-left-out"' in line for line in events.getvalue().splitlines()))
        left = {row['path']: row['reason'] for row in receipt['providerOrder']['leftOut']}
        self.assertEqual(set(left), {'Data/patch-B.MPQ', 'Data/patch-C.MPQ'})
        self.assertIn('no MPQ v0/v1 header', left['Data/patch-B.MPQ'])
        self.assertIn('ASCII path rule inside: Interface/', left['Data/patch-C.MPQ'])
        manifest = (self.root / 'order.tsv').read_text()
        self.assertIn('P\tdirectory\tData/patch-D.MPQ\t', manifest)
        self.assertIn('F\tWorld/Maps/Custom/Custom.wdt\t4\t', manifest)
        self.assertIn('P\tmpq\tData/patch-A.MPQ\t', manifest)
        self.assertNotIn('patch-B', manifest); self.assertNotIn('patch-C', manifest); self.assertNotIn('World/', manifest.replace('World/Maps/Custom', ''))

    def test_a_mandatory_base_archive_that_does_not_open_stops_with_its_reason(self):
        (self.data / 'Data/common.MPQ').write_bytes(b'\x00' * 4096)
        with self.assertRaisesRegex(ValueError, r'common\.MPQ.*left out: Data/common\.MPQ \(no MPQ v0/v1 header'):
            self.generate()

    def test_content_identity_survives_a_new_inode_number_but_not_new_bytes(self):
        path = self.root / 'archive.MPQ'; path.write_bytes(b'stable bytes')
        real = path.lstat()

        class Moving(type(path)):
            stamps = []
            def lstat(self):
                info = os.lstat(self)
                shift = Moving.stamps.pop(0) if Moving.stamps else (0, 0)
                values = list(info); values[1] += shift[0]; values[9] += shift[1]  # st_ino, st_ctime
                result = os.stat_result(values)
                return result if shift[1] == 0 else os.stat_result(values[:8] + [values[8] + 1] + values[9:])
        moving = Moving(path)
        Moving.stamps = [(0, 0), (7, 0)]  # the inode number moves while reading
        self.assertEqual(maps.content_identity(moving, 'archive.MPQ'), {'bytes': real.st_size, 'sha256': hashlib.sha256(b'stable bytes').hexdigest()})
        Moving.stamps = [(0, 0), (0, 1), (0, 1)]  # the modification time moved; the bytes read twice are equal
        self.assertEqual(maps.content_identity(moving, 'archive.MPQ')['sha256'], hashlib.sha256(b'stable bytes').hexdigest())

        class Growing(type(path)):
            def lstat(self):
                info = os.lstat(self)
                if not hasattr(Growing, 'seen'): Growing.seen = True; return info
                return os.stat_result(list(info)[:6] + [info.st_size + 1] + list(info)[7:])
        with self.assertRaisesRegex(ValueError, 'changed while hashing: archive.MPQ'):
            maps.content_identity(Growing(path), 'archive.MPQ')

    def test_a_stock_world_mounted_under_another_name_is_read_with_its_own_name(self):
        _, root = self.stock_world()
        mounted = self.root / 'esteria-terrain'; os.rename(root, mounted)
        stock = maps.StockWorld(mounted, self.selection_digest, 'd' * 64)
        self.assertTrue(stock.comparable); self.assertEqual(stock.generation, 'd' * 64)
        with self.assertRaisesRegex(ValueError, 'generation name required'):
            maps.StockWorld(mounted, self.selection_digest)
        receipt = self.generate(stock)
        self.assertEqual(receipt['navigation']['copied'], [0])
        self.assertEqual(receipt['stockWorld'], {'generation': 'd' * 64, 'comparable': True})

    def test_the_navigation_configuration_must_be_the_pinned_source_file(self):
        self.selection = {'files': {'etc/mmaps-config.yaml': {'bytes': 1, 'sha256': '0' * 64}}}
        with self.assertRaisesRegex(ValueError, 'configuration'):
            self.generate()


if __name__ == '__main__':
    unittest.main()
