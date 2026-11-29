#!/usr/bin/env python3
"""Esteria profile map packs: terrain and navigation from the profile's own client.

The Esteria client (linked in place or imported) is read in the reconstructed client's own
provider order by the stock profile's ordered map_extractor and vmap4_extractor, with the stock
vmap4_assembler. EsteriaWoW f35f04d (the stock server) and ccb64f09 (this profile's server) carry
byte-identical sources for those three tools and for everything they link (src/common, deps,
cmake), so the stock tools are this profile's tools; the ordered client reader they follow is
unchanged in the Esteria client. Navigation comes from EsteriaWoW's own mmaps_generator, whose
only difference from the stock one is the four-digit map id support that custom maps (1000 and
above) need.

A map whose navigation inputs (its terrain tiles, model tiles and tree, and every model they
place) are byte-identical to the stock profile's prepared world copies that world's navigation for
the map instead of rebuilding it; every other map is built here, one map at a time. The stock world
is only read: copying, never linking, leaves its files' metadata and fast-start cache intact.

Each finished phase is kept; an interrupted run resumes at the first unfinished phase and, for
navigation, at the first unfinished map. The published pack is format-checked terrain, not world
coverage or gameplay. JSON events go to stdout, one per line.
"""
from __future__ import annotations

import argparse
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import time
import uuid

import server_data_generation as gen
import extractor_order as order
import shader_generation as storage
import server_data_preflight as formats
import world_io

SCOPE = 'esteria-profile-map-pack'
NAVIGATION_SERVER_REVISION = 'ccb64f091a3e73425e37d88b0a6e20af7b60f1da'
TERRAIN = ('maps', 'vmaps', 'mmaps', 'Cameras')
HELPERS = ('esteria_maps.py',) + gen.PREPARATION_HELPERS
VMAP_MAGIC = b'VMAP_4.8'
MOD_HAS_BOUND = 4
# A complete run with the pinned navigation configuration (skipJunkMaps: true, nothing else
# skipped) leaves these maps out. A one-map run skips nothing, so they are left out here.
JUNK_MAPS = frozenset((13, 25, 29, 42, 169, 451, 573, 597, 605, 606))
TRANSPORT_MAPS = frozenset((582, 584, 586, 587, 588, 589, 590, 591, 592, 593, 594, 596, 610, 612, 613, 614,
                            620, 621, 622, 623, 641, 642, 647, 672, 673, 712, 713, 718))
SKIPPED_MAPS = JUNK_MAPS | TRANSPORT_MAPS
MAP_TILE = re.compile(r'([0-9]{3,5})([0-9]{2})([0-9]{2})\.map')
MODEL_TILE = re.compile(r'([0-9]{3,5})_([0-9]{2})_([0-9]{2})\.vmtile')
MODEL_TREE = re.compile(r'([0-9]{3,5})\.vmtree')
NAV_MESH = re.compile(r'([0-9]{3,5})\.mmap')
NAV_TILE = re.compile(r'([0-9]{3,5})([0-9]{2})([0-9]{2})\.mmtile')
MAX_MODEL_FILE = 256 << 20
DEADLINE = 36 * 3600
require = gen.require


def emit(**fields):
    print(json.dumps(fields, sort_keys=True), flush=True)


def report(value):
    """Stock helpers report plain phase names; the I/O policy reports WORLD_IO lines."""
    value = str(value)
    if value.startswith('WORLD_IO '): print(value, flush=True)
    else: emit(event='phase', phase=value[:200])


def map_id(relative):
    """The map a terrain, model or navigation file belongs to, or None."""
    kind, _, name = relative.partition('/')
    pattern = {'maps': MAP_TILE, 'mmaps': NAV_TILE}.get(kind)
    if pattern is not None:
        found = pattern.fullmatch(name) or (NAV_MESH.fullmatch(name) if kind == 'mmaps' else None)
    elif kind == 'vmaps':
        found = MODEL_TILE.fullmatch(name) or MODEL_TREE.fullmatch(name)
    else:
        return None
    return int(found.group(1)) if found else None


def prefix(value):
    return '%03d' % value


# ---------------------------------------------------------------- model references

def _spawn(raw, offset):
    """One VMAP_4.8 ModelSpawn (src/common/Collision/Models/ModelInstance.cpp): its model name."""
    require(offset + 42 <= len(raw), 'truncated model spawn')
    flags = struct.unpack_from('<I', raw, offset)[0]
    offset += 4 + 2 + 4 + 12 + 12 + 4 + (24 if flags & MOD_HAS_BOUND else 0)
    require(offset + 4 <= len(raw), 'truncated model spawn')
    length = struct.unpack_from('<I', raw, offset)[0]; offset += 4
    require(0 < length <= 500 and offset + length <= len(raw), 'invalid model spawn name')
    name = raw[offset:offset + length].decode('ascii')
    require('/' not in name and '\\' not in name and name not in ('.', '..'), 'unsafe model spawn name')
    return name, offset + length


def tile_models(raw):
    """Model names a .vmtile places (StaticMapTree::LoadMapTile)."""
    require(raw[:8] == VMAP_MAGIC and len(raw) >= 12, 'model tile is not VMAP_4.8')
    count = struct.unpack_from('<I', raw, 8)[0]; offset = 12
    require(count <= 1 << 20, 'model tile spawn count bound')
    names = set()
    for _ in range(count):
        name, offset = _spawn(raw, offset)
        require(offset + 4 <= len(raw), 'truncated model tile reference')
        offset += 4
        names.add(name)
    return names


def tree_models(raw):
    """The global model of an untiled .vmtree (StaticMapTree::InitMap); none for tiled maps."""
    require(raw[:8] == VMAP_MAGIC and len(raw) >= 9 + 4 + 24 + 4, 'model tree is not VMAP_4.8')
    tiled = raw[8]; offset = 9
    require(raw[offset:offset + 4] == b'NODE', 'model tree has no NODE chunk'); offset += 4 + 24
    size = struct.unpack_from('<I', raw, offset)[0]; offset += 4 + 4 * size
    require(offset + 4 <= len(raw), 'truncated model tree'); count = struct.unpack_from('<I', raw, offset)[0]
    offset += 4 + 4 * count
    require(raw[offset:offset + 4] == b'GOBJ', 'model tree has no GOBJ chunk'); offset += 4
    if tiled or offset >= len(raw): return set()
    return {_spawn(raw, offset)[0]}


def _read(path):
    storage.canonical(path, False)
    with path.open('rb') as source:
        require(os.fstat(source.fileno()).st_size <= MAX_MODEL_FILE, 'model tile or tree exceeds bound')
        return source.read(MAX_MODEL_FILE + 1)


def navigation_inputs(root, rows, value):
    """Every file the navigation generator reads for one map, with its identity.

    Tiles are found the generator's way (a "%03u*" name prefix), so a prefix shared with another
    map's files only widens the set compared. Models come from this map's own tiles and tree.
    Returns None when a tile or tree cannot be parsed: such a map is always rebuilt.
    """
    stem = prefix(value)
    names = sorted(name for name in rows if
        (name.startswith('maps/' + stem) and name.endswith('.map')) or
        (name.startswith('vmaps/' + stem) and name.endswith(('.vmtile', '.vmtree'))))
    models = set()
    try:
        for name in names:
            leaf = name.partition('/')[2]
            if name.startswith('vmaps/') and map_id(name) == value:
                raw = _read(root / name)
                models |= tile_models(raw) if leaf.endswith('.vmtile') else tree_models(raw)
    except (ValueError, UnicodeDecodeError, struct.error):
        return None
    selected = {name: rows[name] for name in names}
    for model in sorted(models):
        name = 'vmaps/' + model + '.vmo'
        selected[name] = rows.get(name, 'missing')
    return hashlib.sha256(storage.encoded(selected)).hexdigest() if selected else None


def maps_in(rows):
    return sorted({value for value in (map_id(name) for name in rows
                   if name.startswith(('maps/', 'vmaps/')) and not name.endswith('.vmo')) if value is not None})


# ---------------------------------------------------------------- the stock world

class StockWorld:
    """The stock profile's prepared world, read where that profile is parked."""

    def __init__(self, generation, tool_selection):
        self.root = storage.canonical(generation)
        self.data = storage.canonical(self.root / 'data')
        receipt = gen.document(self.root / 'receipt.json')
        require(type(receipt) is dict and receipt.get('scope') == gen.SCOPE and
                receipt.get('generation') == self.root.name and type(receipt.get('files')) is dict,
                'stock world receipt differs')
        # Same stock tools, so its navigation came from the same generator source and settings.
        self.comparable = receipt.get('inputs', {}).get('toolSelectionSha256') == tool_selection
        self.files = receipt['files']
        self.generation = self.root.name

    def navigation(self, value):
        stem = prefix(value)
        return sorted(name for name in self.files if name.startswith('mmaps/') and map_id(name) == value and
                      name.partition('/')[2].startswith(stem))

    def copy(self, names, destination, scratch, cancelled):
        """Byte-checked copies into this pack's navigation, never links into the stock world.

        A copy is written in the attempt's scratch directory (navigation output may hold only
        navigation files) and lands by rename only after its bytes matched, so a present file of the
        expected size is a finished copy from an earlier attempt.
        """
        copied = 0
        for name in names:
            require(not cancelled(), 'map pack preparation cancelled; finished maps retained')
            expected = self.files[name]
            target = destination / name.partition('/')[2]
            if target.exists():
                if target.is_file() and not target.is_symlink() and target.stat().st_size == expected['bytes']: continue
                target.unlink()
            temporary = scratch / ('.stock-' + uuid.uuid4().hex)
            digest, count = hashlib.sha256(), 0
            try:
                with (self.data / name).open('rb') as incoming, temporary.open('xb') as outgoing:
                    os.chmod(temporary, 0o600)
                    for block in world_io.chunks(incoming, 1 << 20):
                        digest.update(block); count += len(block); outgoing.write(block)
                    outgoing.flush(); os.fsync(outgoing.fileno())
                require({'bytes': count, 'sha256': digest.hexdigest()} == expected,
                        'stock world navigation file differs from its receipt: ' + name)
                os.replace(temporary, target)
            finally:
                if temporary.exists(): temporary.unlink()
            copied += count
        return copied


# ---------------------------------------------------------------- navigation

def navigation_tool(navigation, expected_sha256):
    binary = storage.canonical(navigation / 'bin/mmaps_generator', False)
    found = storage.identity(binary, gen.MAX_FILE)
    require(found['sha256'] == expected_sha256, "Esteria's navigation generator differs from the installed profile")
    require(os.access(binary, os.X_OK), 'navigation generator is not executable')
    with binary.open('rb') as source:
        header = source.read(64)
    require(len(header) == 64 and header[:7] == b'\x7fELF\x02\x01\x01' and header[18:20] == b'\xb7\x00',
            'ARM64 ELF navigation generator required')
    return binary, found


def build_navigation(data, at, *, generator, config, threads, deadline, stock, phases, cancelled):
    """Navigation for every map: copied from the stock world where its inputs match, else built."""
    mmaps = data / 'mmaps'
    if not mmaps.exists(): mmaps.mkdir(mode=0o700)
    for path in at.iterdir():
        if re.fullmatch(r'navigation-[0-9]{1,5}-[0-9a-f]{32}\.log|\.stock-[0-9a-f]{32}', path.name): path.unlink()
    rows = dict(phases['maps']); rows.update(phases['vmaps'])
    values = maps_in(rows)
    progress_path = at / 'navigation-maps.json'
    finished = set(gen.document(progress_path)['finished']) if progress_path.exists() else set()
    summary = dict(maps=len(values), skipped=[], copied=[], built=[], copiedBytes=0)
    stock_rows = stock.files if stock is not None and stock.comparable else None
    plan = []
    for value in values:
        if value in SKIPPED_MAPS:
            summary['skipped'].append(value); continue
        if stock_rows is not None and 'mmaps/%s.mmap' % prefix(value) in stock_rows:
            mine = navigation_inputs(data, rows, value)
            theirs = navigation_inputs(stock.data, stock_rows, value)
            if mine is not None and mine == theirs:
                plan.append((value, 'copy')); continue
        plan.append((value, 'build'))
    built = [value for value, how in plan if how == 'build']
    emit(event='phase', phase='navigation-plan', maps=len(values), copy=len(plan) - len(built), build=len(built),
         skipped=len(summary['skipped']))
    for value, how in plan:
        if how == 'copy':
            summary['copiedBytes'] += stock.copy(stock.navigation(value), mmaps, at, cancelled)
            summary['copied'].append(value)
    for index, value in enumerate(built):
        if value not in finished:
            require(not cancelled(), 'map pack preparation cancelled; finished maps retained')
            remaining = int(deadline - time.monotonic())
            require(remaining > 0, 'map pack preparation deadline exceeded')
            emit(event='phase', phase='navigation-map', map=value, index=index + 1, total=len(built))
            world_io.phase('navigation-map-' + str(value))
            workers = threads
            while True:
                try:
                    gen.execute([str(generator), str(value), '--config', str(config), '--threads', str(workers), '--silent'],
                                data, at / ('navigation-%d-%s.log' % (value, uuid.uuid4().hex)),
                                max(1, int(deadline - time.monotonic())), cancelled=cancelled)
                    break
                except ValueError as failure:
                    # Two workers share the native address-space limit; a map too large for that
                    # continues with one (finished tiles are kept and skipped by the generator).
                    if isinstance(failure, world_io.PreparationPaused) or workers == 1 or cancelled(): raise
                    workers = 1
                    emit(event='phase', phase='navigation-map-one-worker', map=value, detail=str(failure)[:300])
            finished.add(value)
            storage.atomic(progress_path, storage.encoded(dict(formatVersion=1, finished=sorted(finished))))
        summary['built'].append(value)
    storage.atomic(at / 'navigation-summary.json', storage.encoded(summary))
    return summary


# ---------------------------------------------------------------- the pack

@contextlib.contextmanager
def any_archive_size():
    """A whole custom client may hold archives above the stock planner's 16 GiB file bound.

    Hashing is paced and constant-memory, so this profile accepts any archive size. The bound is
    restored afterwards; the stock helper files are unchanged.
    """
    saved = order.MAX_FILE
    order.MAX_FILE = max(saved, 1 << 50)
    try:
        yield
    finally:
        order.MAX_FILE = saved


def helper_identity():
    root = Path(__file__).resolve().parent
    return {name: storage.identity(root / name, 1 << 20) for name in HELPERS}


def generate(store, game, generation, tools, selection, navigation, navigation_sha256, locale, *, threads=2,
             stock=None, cancelled=lambda: False):
    require(locale in order.LOCALES, 'explicit extraction locale required')
    require(threads in (1, 2), 'one or two navigation workers required')
    store, game, tools = storage.canonical(store, create=True), storage.canonical(game), storage.canonical(tools)
    navigation = storage.canonical(navigation)
    started = time.monotonic(); deadline = started + DEADLINE
    lock = os.open(store / '.setup.lock', os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        emit(event='phase', phase='inputs')
        tool_selection = gen.tools_verified(tools, selection)
        require(selection['files']['etc/mmaps-config.yaml'] == gen.MMAP_CONFIG,
                'navigation configuration differs from the pinned EsteriaWoW source configuration')
        generator, generator_identity = navigation_tool(navigation, navigation_sha256)
        inputs = dict(formatVersion=1, scope=SCOPE, importGeneration=generation, locale=locale,
                      importMetadata=storage.imported(game, generation), terrainToolSelectionSha256=tool_selection,
                      navigationGenerator=generator_identity, navigationServerRevision=NAVIGATION_SERVER_REVISION,
                      helpers=helper_identity())
        key = hashlib.sha256(storage.encoded(inputs)).hexdigest()
        generations = storage.canonical(store / 'generations', create=True)
        destination = generations / key
        if destination.exists():
            receipt = gen.document(destination / 'receipt.json')
            require(receipt.get('generation') == key and receipt.get('inputs') == inputs, 'existing map pack differs')
            emit(event='phase', phase='verifying-existing-pack')
            require(gen.inventory(destination / 'data') == receipt['files'], 'existing map pack files changed')
            publish(store, key)
            return dict(receipt, reused=True)
        source = storage.canonical(game / 'generations' / generation / 'data')
        work = storage.canonical(store / 'staging' / key, create=True)
        plan_path = work / 'order.json'
        if plan_path.exists():
            plan = gen.document(plan_path)
            wire = order.wire(plan)
            require(storage.read(work / 'order.tsv', order.MAX_MANIFEST) == wire, 'cached provider order changed')
        else:
            report('extraction-provider-order')
            with any_archive_size():
                plan = order.plan(source, locale, profile=gen.PROFILE)
            wire = order.wire(plan)
            storage.atomic(work / 'order.tsv', wire)
            storage.atomic(plan_path, order.canonical(plan))
        ordered = ['--esteria-order', str(work / 'order.tsv'), '--esteria-order-sha256', hashlib.sha256(wire).hexdigest(),
                   '--esteria-input-root', str(source)]
        archives = tuple(source / row['path'] for row in plan['providers'] if row['kind'] == 'mpq')

        def run(name, arguments, cwd, log, reads=()):
            remaining = int(deadline - time.monotonic())
            require(remaining > 0, 'map pack preparation deadline exceeded')
            report('extraction-' + name)
            world_io.phase('extraction-' + name)
            return gen.execute([str(tools / 'bin' / name), *arguments], cwd, log, remaining, cancelled=cancelled,
                               cache_inputs=reads)

        for name, phase_name in (('map_extractor', 'maps-dbc-cameras'), ('vmap4_extractor', 'raw-vmaps')):
            if (work / (phase_name + '-complete')).exists(): continue
            log = work / ('capability-' + name + '-' + uuid.uuid4().hex + '.log')
            run(name, ['--esteria-order-capabilities'], work, log)
            require(storage.read(log, 4096).rstrip(b'\n') == gen.CAPABILITY, 'ordered extractor capability differs')
            log.unlink()
        maps = gen.phase(work, 'maps-dbc-cameras', lambda data, at:
            run('map_extractor', [*ordered, '-o', '.', '-e', '7'], data, at / 'extract.log', archives), progress=report)
        raw = gen.phase(work, 'raw-vmaps', lambda data, at:
            run('vmap4_extractor', ordered, data, at / 'extract.log', archives), progress=report)

        def assemble(data, at):
            (data / 'vmaps').mkdir(mode=0o700)
            run('vmap4_assembler', [str(raw / 'Buildings'), str(data / 'vmaps')], data, at / 'extract.log')
        vmaps = gen.phase(work, 'assembled-vmaps', assemble, progress=report)
        phases = {name: gen.document(path.parent / 'phase.json')['files'] for name, path in
                  (('maps', maps), ('vmaps', vmaps))}
        summary = {}

        def navigate(data, at):
            summary.update(build_navigation(data, at, generator=generator, config=tools / 'etc/mmaps-config.yaml',
                threads=threads, deadline=deadline, stock=stock, phases=phases, cancelled=cancelled))
        nav = gen.phase(work, 'navigation', navigate, progress=report, navigation_inputs=(maps, vmaps))
        if not summary:
            saved = nav.parent / 'navigation-summary.json'
            summary = gen.document(saved) if saved.exists() else {}
        report('map-pack-assembly')
        final = work / ('final-' + uuid.uuid4().hex); final.mkdir(mode=0o700)
        data = final / 'data'; data.mkdir(mode=0o700)
        for base, names in ((maps, ('maps', 'Cameras')), (vmaps, ('vmaps',)), (nav, ('mmaps',))):
            for name in names:
                require((base / name).is_dir(), 'map pack phase has no ' + name)
                gen.clone(base / name, data / name)
        report('map-pack-format-check')
        checked = check_pack(data)
        rows = gen.inventory(data)
        receipt = dict(formatVersion=1, scope=SCOPE, generation=key, inputs=inputs, files=rows, formats=checked,
                       providerOrder=dict(effectiveLocale=plan['effectiveLocale'],
                                          manifest=storage.identity(plan_path, order.MAX_MANIFEST)),
                       navigation=summary, stockWorld=None if stock is None else
                           dict(generation=stock.generation, comparable=stock.comparable),
                       seconds=round(time.monotonic() - started, 1), worldQualified=False, gameplayQualified=False)
        for parent, _, _ in os.walk(data, topdown=False):
            storage.sync(Path(parent))
        storage.atomic(final / 'receipt.json', storage.encoded(receipt))
        os.rename(final, destination); storage.sync(generations)
        publish(store, key)
        retire(store, key)
        return receipt
    finally:
        os.close(lock)


def check_pack(data):
    counts = {}
    for kind in TERRAIN:
        top = data / kind
        found = 0
        for path in sorted(top.rglob('*')) if top.is_dir() else ():
            if not path.is_file(): continue
            with path.open('rb') as source: head = source.read(16)
            name = path.name
            if kind == 'maps' and name.endswith('.map'):
                require(head[:4] == b'MAPS' and struct.unpack('<II', head[4:12]) == (9, 12340), 'maps/' + name + ': MAPS v9 build 12340 expected')
            elif kind == 'vmaps' and name.endswith(('.vmtree', '.vmtile', '.vmo')):
                require(head[:8] == VMAP_MAGIC, 'vmaps/' + name + ': VMAP_4.8 expected')
            elif kind == 'mmaps' and name.endswith('.mmtile'):
                formats.check_mmtile(path)
            elif kind == 'mmaps' and name.endswith('.mmap'):
                formats.check_mmap(path)
            found += 1
        require(found or kind == 'Cameras', 'map pack has no ' + kind)
        counts[kind] = found
    return counts


def publish(store, key):
    pointer = store / ('.current-' + uuid.uuid4().hex)
    storage.atomic(pointer, (key + '\n').encode())
    os.replace(pointer, store / 'current'); storage.sync(store)


def retire(store, key):
    """Only the published pack and its finished-phase staging are needed afterwards."""
    for kind in ('staging', 'generations'):
        root = store / kind
        for path in root.iterdir() if root.is_dir() else ():
            if path.name != key and re.fullmatch('[0-9a-f]{64}', path.name) and not path.is_symlink():
                shutil.rmtree(path)
    staging = store / 'staging' / key
    if staging.exists(): shutil.rmtree(staging)


def current(store):
    pointer = store / 'current'
    if not pointer.exists(): return None
    key = storage.read(pointer, 128).decode('ascii').strip()
    require(re.fullmatch('[0-9a-f]{64}', key) is not None, 'invalid map pack pointer')
    return store / 'generations' / key


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--store', type=Path, required=True)
    parser.add_argument('--game', type=Path, required=True)
    parser.add_argument('--generation', required=True)
    parser.add_argument('--tools', type=Path, required=True, help='the stock ordered data tools')
    parser.add_argument('--selection', type=Path, required=True, help="the app's verified data tool selection")
    parser.add_argument('--navigation', type=Path, required=True, help="the Esteria profile's map tools")
    parser.add_argument('--navigation-sha256', required=True)
    parser.add_argument('--stock-world', type=Path, help="the stock profile's prepared world generation, read only")
    parser.add_argument('--locale', required=True)
    parser.add_argument('--threads', type=int, default=2, choices=(1, 2))
    parser.add_argument('--android-low-memory', action='store_true')
    args = parser.parse_args()
    try:
        def run():
            selection = gen.document(args.selection)
            stock = None
            if args.stock_world is not None:
                try:
                    stock = StockWorld(args.stock_world, gen.tools_verified(args.tools, selection))
                except (OSError, ValueError) as unusable:
                    emit(event='phase', phase='stock-world-not-comparable', detail=str(unusable)[:300])
            return generate(args.store, args.game, args.generation, args.tools, selection, args.navigation,
                            args.navigation_sha256, args.locale, threads=args.threads, stock=stock)
        if args.android_low_memory:
            with world_io.android_policy(progress=report):
                receipt = run()
        else:
            receipt = run()
        result = {k: receipt[k] for k in ('generation', 'formats', 'navigation', 'seconds', 'stockWorld') if k in receipt}
        result['data'] = str(Path(args.store) / 'generations' / receipt['generation'] / 'data')
        result['files'] = len(receipt['files'])
        result['bytes'] = sum(row['bytes'] for row in receipt['files'].values())
        emit(event='done', result=result)
        return 0
    except world_io.PreparationPaused as paused:
        emit(event='failed', reason='paused', detail=str(paused)[:2000])
        return world_io.PAUSED_EXIT_CODE
    except (OSError, ValueError, KeyError, json.JSONDecodeError) as error:
        emit(event='failed', reason=type(error).__name__, detail=str(error)[:2000])
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
