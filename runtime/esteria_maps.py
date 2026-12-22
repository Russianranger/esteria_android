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
import array
import bz2
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import struct
import time
import uuid
import zlib

import server_data_generation as gen
import extractor_order as order
import shader_generation as storage
import server_data_preflight as formats
import world_io

SCOPE = 'esteria-profile-map-pack'
NAVIGATION_SERVER_REVISION = 'a53fb1b513ab38170693fd5a93300d8e11eb77b8'
# EsteriaWoW's own src/tools/mmaps_generator/mmaps-config.yaml at that revision, carried in the profile's
# map tools as etc/mmaps-config.yaml: the stock configuration plus per-tile settings for the seamless
# seas' densest tiles (maps 1462, 1464, 1466). Maps that both configurations describe alike keep the
# stock world's navigation.
NAVIGATION_CONFIG = {'bytes': 16793, 'sha256': '2476f2e0813ead3599537a879171fb292a874bc0a35e2097bf668fa0f8621f09'}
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
    """The stock profile's prepared world, read where that profile is parked.

    The app mounts the generation directory under another name, so it passes the generation's own
    name, which its receipt must carry; without one the directory name is used.
    """

    def __init__(self, generation, tool_selection, name=None):
        self.root = storage.canonical(generation)
        self.data = storage.canonical(self.root / 'data')
        self.generation = self.root.name if name is None else name
        require(re.fullmatch('[0-9a-f]{64}', self.generation) is not None, 'stock world generation name required')
        receipt = gen.document(self.root / 'receipt.json')
        require(type(receipt) is dict and receipt.get('scope') == gen.SCOPE and
                receipt.get('generation') == self.generation and type(receipt.get('files')) is dict,
                'stock world receipt differs')
        # Same stock tools, so its navigation came from the same generator source and settings.
        self.comparable = receipt.get('inputs', {}).get('toolSelectionSha256') == tool_selection
        self.files = receipt['files']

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

def navigation_config(navigation):
    """EsteriaWoW's navigation configuration beside its generator, exactly as pinned."""
    config = storage.canonical(navigation / 'etc/mmaps-config.yaml', False)
    require(storage.identity(config, 1 << 20) == NAVIGATION_CONFIG,
            "Esteria's navigation configuration differs from the pinned EsteriaWoW source configuration")
    return config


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


# ---------------------------------------------------------------- the provider order of a custom client
#
# The stock planner (extractor_order.py, unchanged) is run with this profile's inventory: archives are
# hashed with an identity that survives SD card storage, only what the classical reader opens is
# inventoried, and an archive the ordered reader would refuse is left out with its reason, as the
# desktop extractors skip an archive they cannot open. The ordered reader itself is unchanged and
# still checks every archive it opens.

# The ordered reader's own bounds (runtime/server/extractor-order/EsteriaArchiveOrder.h).
READER_MAX_ARCHIVE = 16 << 30
READER_MAX_MEMBER = 1 << 30
READER_MAX_LISTFILE = 16 << 20
READER_MAX_LISTED = 100000
HEADER_SEARCH = 64 << 20
MASK32 = 0xFFFFFFFF
MPQ_IMPLODE, MPQ_COMPRESS, MPQ_ENCRYPTED, MPQ_PATCH = 0x100, 0x200, 0x10000, 0x100000
MPQ_SINGLE_UNIT, MPQ_DELETE_MARKER, MPQ_SECTOR_CRC, MPQ_EXISTS = 0x1000000, 0x2000000, 0x4000000, 0x80000000
LIBMPQ_METHODS = 0x01 | 0x02 | 0x08 | 0x10 | 0x40 | 0x80
LOCALE_FOLDERS = frozenset(value.lower() for value in order.LOCALES)


def _crypt_table():
    table, seed = [0] * 0x500, 0x00100001
    for first in range(0x100):
        index = first
        for _ in range(5):
            seed = (seed * 125 + 3) % 0x2AAAAB
            high = (seed & 0xFFFF) << 16
            seed = (seed * 125 + 3) % 0x2AAAAB
            table[index] = high | (seed & 0xFFFF)
            index += 0x100
    return table


CRYPT = _crypt_table()


def mpq_hash(name, kind):
    """Storm's name hash (libmpq__hash_string): kind 0 the table index, 1 and 2 the checks, 3 a key."""
    seed1, seed2 = 0x7FED7FED, 0xEEEEEEEE
    for value in name.upper().encode('ascii'):
        seed1 = (CRYPT[(kind << 8) + value] ^ (seed1 + seed2)) & MASK32
        seed2 = (value + seed1 + seed2 + (seed2 << 5) + 3) & MASK32
    return seed1


WORDS = next(code for code in ('I', 'L') if array.array(code).itemsize == 4)


def mpq_decrypt(raw, key, seed2=0xEEEEEEEE):
    """libmpq__decrypt_block; returns the words and the state that continues the stream."""
    out = array.array(WORDS)
    for value in struct.unpack('<%dI' % (len(raw) // 4), raw):
        seed2 = (seed2 + CRYPT[0x400 + (key & 0xFF)]) & MASK32
        plain = value ^ ((key + seed2) & MASK32)
        key = ((((~key) << 0x15) + 0x11111111) & MASK32) | (key >> 0x0B)
        seed2 = (plain + seed2 + (seed2 << 5) + 3) & MASK32
        out.append(plain)
    return out, key, seed2


def _table(source, offset, entries, key, each=None):
    """An encrypted MPQ table read a megabyte at a time: kept whole, or only passed to each()."""
    kept, seed2, position, remaining = array.array(WORDS), 0xEEEEEEEE, offset, 16 * entries
    while remaining:
        count = min(remaining, 1 << 20)
        words, key, seed2 = mpq_decrypt(_read_at(source, position, count), key, seed2)
        if each is None: kept.extend(words)
        else: each(words)
        position += count; remaining -= count
    return kept


class _Refused(Exception):
    pass


def _read_at(source, offset, count):
    source.seek(offset)
    raw = source.read(count)
    if len(raw) != count: raise _Refused('MPQ data outside the archive')
    return raw


def _find_header(source, size):
    """The first v0/v1 header at a 512-byte step, where libmpq 0.4 looks (it skips other versions)."""
    position = 0
    while position < min(size, HEADER_SEARCH):
        source.seek(position)
        block = source.read(min(1 << 20, size - position))
        if not block: break
        for at in range(0, len(block) - 31, 512):
            if block[at:at + 4] == b'MPQ\x1a':
                fields = struct.unpack_from('<4sIIHHIIII', block, at)
                if fields[3] in (0, 1): return position + at, fields
        position += len(block)
    return None, None


def _decompress(chunk):
    """One compressed unit; None when only libmpq's other methods decode it."""
    if not chunk: raise _Refused('empty compressed (listfile) unit')
    mask, payload = chunk[0], chunk[1:]
    if mask == 0x12: raise _Refused('LZMA-compressed (listfile), which libmpq does not decode')
    if mask & ~LIBMPQ_METHODS: raise _Refused('(listfile) compressed with a method libmpq does not decode')
    try:
        if mask == 0x02: return zlib.decompress(payload)
        if mask == 0x10: return bz2.decompress(payload)
    except (zlib.error, OSError, ValueError, EOFError):
        raise _Refused('(listfile) does not decompress')
    return None


def _member(source, position, packed, unpacked, flags, sector):
    """A member's bytes as libmpq reads them; None when it is compressed a way this check skips."""
    data = _read_at(source, position, packed)
    if not flags & (MPQ_COMPRESS | MPQ_IMPLODE):
        if packed < unpacked: raise _Refused('(listfile) shorter than its size')
        return data[:unpacked]
    if flags & MPQ_IMPLODE: return None
    if flags & MPQ_SINGLE_UNIT: return data[:unpacked] if packed >= unpacked else _decompress(data)
    count = (unpacked + sector - 1) // sector
    entries = count + 1 + (1 if flags & MPQ_SECTOR_CRC else 0)
    if len(data) < 4 * entries: raise _Refused('(listfile) sector table outside its data')
    table = struct.unpack_from('<%dI' % entries, data)
    out = bytearray()
    for index in range(count):
        if not table[index] <= table[index + 1] <= len(data): raise _Refused('(listfile) sector outside its data')
        chunk, expected = data[table[index]:table[index + 1]], min(sector, unpacked - index * sector)
        if len(chunk) >= expected: out += chunk[:expected]; continue
        part = _decompress(chunk)
        if part is None: return None
        out += part
    return bytes(out)


def _listed_problem(raw):
    """The ordered reader's rules for listfile names (FileList and Relative)."""
    scanned = 0
    for line in raw.split(b'\n'):
        if line.endswith(b'\r'): line = line[:-1]
        if line.endswith(b'\0'): line = line[:-1]
        if not line or line[:1] == b'(': continue
        scanned += 1
        if scanned > READER_MAX_LISTED: return '(listfile) names more than 100000 files'
        if len(line) >= 260: return '(listfile) holds a name of 260 bytes or more'
        name = line.replace(b'\\', b'/')
        shown = name[:96].decode('latin-1')
        if (name.startswith(b'/') or name.endswith(b'/') or any(part in (b'', b'.', b'..') for part in name.split(b'/')) or
                any(value < 32 or value >= 127 or value == 58 for value in name)):
            return "(listfile) name outside the ordered reader's ASCII path rule: " + shown.encode('ascii', 'backslashreplace').decode()
    return None


def archive_problem(path):
    """Why the ordered reader would refuse this archive, or None.

    Mirrors what EsteriaArchiveOrder.h and libmpq 0.4 require: the archive size bound, a v0/v1
    header, the hash table bound, no delta-patch blocks, and a neutral (listfile) that is present,
    unencrypted, within its bounds and made of names the reader accepts. A listfile compressed with
    another method libmpq decodes is not decoded here; the reader checks that one itself. Storage
    errors are raised, never reported as a format.
    """
    size = path.stat().st_size
    if size == 0: return 'empty archive'
    if size > READER_MAX_ARCHIVE: return "larger than the ordered reader's 16 GiB archive bound"
    with path.open('rb') as source:
        try:
            return _archive_problem(source, size)
        except _Refused as refused:
            return str(refused)
        except struct.error:
            return 'truncated MPQ structure'


def _archive_problem(source, size):
    offset, header = _find_header(source, size)
    if header is None: return 'no MPQ v0/v1 header where libmpq looks (the first 64 MiB, at 512-byte steps)'
    _, _, _, version, shift, hash_offset, block_offset, hash_count, block_count = header
    hi_blocks = hash_high = block_high = 0
    if version == 1:
        hi_blocks, hash_high, block_high = struct.unpack('<QHH', _read_at(source, offset + 32, 12))
    if not (0 < hash_count <= 1 << 24 and hash_count & (hash_count - 1) == 0):
        return 'hash table size the ordered reader refuses (%d)' % hash_count
    if block_count > 1 << 24: return 'block table larger than this check reads (%d entries)' % block_count
    hashes = _table(source, offset + (hash_high << 32 | hash_offset), hash_count, mpq_hash('(hash table)', 3))
    start = mpq_hash('(listfile)', 0) & (hash_count - 1)
    check_a, check_b = mpq_hash('(listfile)', 1), mpq_hash('(listfile)', 2)
    index, block = start, None
    while True:
        name_a, name_b, locale_platform, found = hashes[4 * index:4 * index + 4]
        if found == 0xFFFFFFFF: break
        if (found != 0xFFFFFFFE and name_a == check_a and name_b == check_b and locale_platform & 0xFFFF == 0 and
                (locale_platform >> 16) & 0xFF == 0):
            block = found; break
        index = (index + 1) & (hash_count - 1)
        if index == start: break
    if block is None: return 'no (listfile), which the ordered reader needs to list DBC files'
    if block >= block_count: return '(listfile) points outside the block table'
    del hashes
    seen, wanted = [0, False], []

    def blocks(words):
        for index in range(0, len(words), 4):
            if words[index + 3] & MPQ_PATCH: seen[1] = True
            if seen[0] == block: wanted.extend(words[index:index + 4])
            seen[0] += 1
    _table(source, offset + (block_high << 32 | block_offset), block_count, mpq_hash('(block table)', 3), blocks)
    if seen[1]: return 'MPQ delta-patch members, which the ordered reader refuses'
    low, packed, unpacked, flags = wanted
    if flags & MPQ_DELETE_MARKER: return '(listfile) is marked deleted'
    if not flags & MPQ_EXISTS: return '(listfile) has no block'
    if flags & MPQ_ENCRYPTED: return 'encrypted (listfile), which the ordered reader refuses'
    if unpacked > READER_MAX_LISTFILE: return '(listfile) larger than 16 MiB'
    high = struct.unpack('<H', _read_at(source, offset + hi_blocks + 2 * block, 2))[0] if hi_blocks else 0
    raw = _member(source, offset + (high << 32 | low), packed, unpacked, flags, 512 << shift)
    return None if raw is None else _listed_problem(raw)


def content_identity(path, name):
    """The planner's file identity for SD card storage.

    Android's FUSE layer over an exFAT or FAT card reports the inode number and change time cached
    when the file was looked up; when the card's inode is reloaded during a long read, the same file
    gets another number. Type, size and modification time mark a change; when only the time moved,
    equal bytes on a second read show the content did not change.
    """
    def stamp(info):
        return stat.S_IFMT(info.st_mode), info.st_size, info.st_mtime_ns

    def digest():
        value = hashlib.sha256()
        with path.open('rb') as source:
            while block := source.read(order.BLOCK): value.update(block)
        return value.hexdigest()

    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_size <= order.MAX_FILE, 'extractor input must be a bounded regular file: ' + name)
    first = digest()
    after = path.lstat()
    if stamp(after) != stamp(info):
        require(stamp(after)[:2] == stamp(info)[:2], 'extractor input changed while hashing: ' + name)
        second, final = digest(), path.lstat()
        require(second == first and stamp(final) == stamp(after), 'extractor input changed while hashing: ' + name)
    return dict(bytes=info.st_size, sha256=first)


def _safe(relative):
    try:
        order.safe(relative); return True
    except order.OrderError:
        return False


class ClientInventory(order.Inventory):
    """The stock planner's inventory, scoped to what the classical reader opens.

    Data's own archives, its locale folders and its folder archives are listed: the planner and the
    ordered reader consume nothing else, so loose folders elsewhere in Data (whatever their names or
    counts) cannot stop the order. An archive or folder archive the ordered reader would refuse is
    left out with the reason. A mandatory base archive left out still stops the planner, which then
    says why.
    """

    def __init__(self, root):  # noqa: the stock __init__ walks all of Data
        self.root = Path(os.path.abspath(root))
        require(self.root == self.root.resolve() and self.root.is_dir(), 'owned canonical extractor input root required')
        self.entries, self.identities, self.children = {}, {}, {}
        self.left_out, self.ignored, self.archives, self.folders, self.members, self.bytes = [], 0, 0, 0, 0, 0
        data = [path for path in self.root.iterdir() if path.name.lower() == 'data']
        require(len(data) == 1 and stat.S_ISDIR(data[0].lstat().st_mode), 'one unlinked Data directory required')
        data_name = order.safe(data[0].name)
        self.entries[data_name] = 'directory'; self.children['.'] = {'data': data_name}
        for name, path, is_directory in self._level(data[0], locales=True):
            if is_directory and name.lower() in LOCALE_FOLDERS:
                for inner, inner_path, inner_directory in self._level(path, locales=False):
                    self._provider(inner, inner_path, inner_directory)
            else:
                self._provider(name, path, is_directory)
        require(len(self.entries) <= order.MAX_FILES, 'extractor input inventory bound')

    def _level(self, directory, *, locales):
        """One directory's entries the planner may consume: archives, folder archives, locale folders."""
        relative_directory = directory.relative_to(self.root).as_posix()
        children, kept = self.children.setdefault(relative_directory, {}), []
        folded_names = set(children)
        for name in sorted(os.listdir(directory)):
            path = directory / name
            info = path.lstat()
            is_directory = stat.S_ISDIR(info.st_mode)
            relative = path.relative_to(self.root).as_posix()
            folded = name.lower()
            wanted = folded.endswith('.mpq') or (locales and is_directory and folded in LOCALE_FOLDERS)
            if not wanted:
                self.ignored += 1; continue
            if not (is_directory or stat.S_ISREG(info.st_mode)):
                self.leave(relative, 'a link or special file'); continue
            if not _safe(relative):
                self.leave(relative, "a name outside the ordered reader's ASCII path rule"); continue
            require(folded not in folded_names, 'case-insensitive extractor input collision: ' + relative)
            folded_names.add(folded)
            kept.append((name, path, is_directory))
            if is_directory and not folded.endswith('.mpq'):
                children[folded] = relative; self.entries[relative] = 'directory'
                self.children.setdefault(relative, {})
        return kept

    def _provider(self, name, path, is_directory):
        relative = path.relative_to(self.root).as_posix()
        parent = path.parent.relative_to(self.root).as_posix()
        if is_directory:
            problem, members, folders = self._folder(path)
            if problem: self.leave(relative, problem); return
            self.children[parent][name.lower()] = relative; self.entries[relative] = 'directory'
            for member, kind in members: self.entries[member] = kind
            self.children.update(folders)
            self.folders += 1; self.members += sum(kind == 'mpq' for _, kind in members)
        else:
            problem = archive_problem(path)
            if problem: self.leave(relative, problem); return
            self.children[parent][name.lower()] = relative; self.entries[relative] = 'mpq'
            self.archives += 1; self.bytes += path.stat().st_size

    def describe(self):
        return ('%d archives (%.1f GiB) and %d folder archives (%d files) checked for the ordered reader; %d left out; '
                '%d other Data entries are not read by map extraction' %
                (self.archives, self.bytes / (1 << 30), self.folders, self.members, len(self.left_out), self.ignored))

    def _folder(self, path):
        """A folder archive: every entry, or the first reason the ordered reader would refuse it."""
        members, folders = [], {}
        for parent, names, files in os.walk(path, followlinks=False):
            parent = Path(parent); children = {}
            for name in sorted(names + files):
                child = parent / name
                info = child.lstat()
                relative, member = child.relative_to(self.root).as_posix(), child.relative_to(path).as_posix()
                if not (stat.S_ISDIR(info.st_mode) or stat.S_ISREG(info.st_mode)):
                    return 'a link or special file inside: ' + member, (), {}
                if not _safe(relative):
                    return "a name outside the ordered reader's ASCII path rule inside: " + member.encode('ascii', 'backslashreplace').decode(), (), {}
                if name.lower() in children: return 'names differing only in case inside: ' + member, (), {}
                if stat.S_ISREG(info.st_mode) and info.st_size > READER_MAX_MEMBER:
                    return "a file above the ordered reader's 1 GiB member bound inside: " + member, (), {}
                children[name.lower()] = relative
                members.append((relative, 'directory' if stat.S_ISDIR(info.st_mode) else 'mpq'))
                if len(members) > order.MAX_FILES: return 'more than 100000 entries', (), {}
            folders[parent.relative_to(self.root).as_posix()] = children
        return None, members, folders

    def leave(self, relative, reason):
        self.left_out.append(dict(path=relative, reason=reason[:240]))

    def identity(self, name):
        if name not in self.identities: self.identities[name] = content_identity(self.root / name, name)
        return self.identities[name]


@contextlib.contextmanager
def client_planner(inventoried=lambda inventory: None):
    """The stock planner with ClientInventory and any archive size; the stock files are unchanged."""
    saved, made = order.Inventory, []

    class Recorded(ClientInventory):
        def __init__(self, root):
            made.append(self); super().__init__(root); inventoried(self)

    order.Inventory = Recorded
    try:
        with any_archive_size():
            yield made
    finally:
        order.Inventory = saved


def left_out_text(left_out, limit=300):
    shown = '; '.join(row['path'] + ' (' + row['reason'] + ')' for row in left_out[:8])
    more = len(left_out) - 8
    return (shown + ('; and %d more' % more if more > 0 else ''))[:limit]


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
             stock=None, dbc=False, cancelled=lambda: False):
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
                "the stock map tools' navigation configuration differs from the pinned stock source configuration")
        generator, generator_identity = navigation_tool(navigation, navigation_sha256)
        config = navigation_config(navigation)
        inputs = dict(formatVersion=1, scope=SCOPE, importGeneration=generation, locale=locale,
                      importMetadata=storage.imported(game, generation), terrainToolSelectionSha256=tool_selection,
                      navigationGenerator=generator_identity, navigationServerRevision=NAVIGATION_SERVER_REVISION,
                      navigationConfig=NAVIGATION_CONFIG, helpers=helper_identity())
        if dbc:
            inputs['dbc'] = True  # the client's own DBC tables too, for a server that reads the client's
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
        plan_path, left_out_path = work / 'order.json', work / 'left-out.json'
        if plan_path.exists():
            plan = gen.document(plan_path)
            wire = order.wire(plan)
            require(storage.read(work / 'order.tsv', order.MAX_MANIFEST) == wire, 'cached provider order changed')
            left_out = gen.document(left_out_path)['leftOut']
        else:
            report('extraction-provider-order')
            # The inventory and archive checks take minutes; hashing the archives then reads each once.
            with client_planner(lambda inventory: emit(event='phase', phase='provider-inventory', detail=inventory.describe())) as made:
                try:
                    plan = order.plan(source, locale, profile=gen.PROFILE)
                except order.OrderError as refused:
                    found = made[-1].left_out if made else []
                    raise order.OrderError(str(refused) + ('; left out: ' + left_out_text(found, 1500) if found else '')) from refused
            left_out = made[-1].left_out
            wire = order.wire(plan)
            # The plan is reused only with its record of what was left out, so that is written first.
            storage.atomic(left_out_path, storage.encoded(dict(formatVersion=1, leftOut=left_out)))
            storage.atomic(work / 'order.tsv', wire)
            storage.atomic(plan_path, order.canonical(plan))
        if left_out:
            emit(event='phase', phase='archives-left-out', count=len(left_out), detail=left_out_text(left_out))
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
            summary.update(build_navigation(data, at, generator=generator, config=config,
                threads=threads, deadline=deadline, stock=stock, phases=phases, cancelled=cancelled))
        nav = gen.phase(work, 'navigation', navigate, progress=report, navigation_inputs=(maps, vmaps))
        if not summary:
            saved = nav.parent / 'navigation-summary.json'
            summary = gen.document(saved) if saved.exists() else {}
        report('map-pack-assembly')
        final = work / ('final-' + uuid.uuid4().hex); final.mkdir(mode=0o700)
        data = final / 'data'; data.mkdir(mode=0o700)
        for base, names in ((maps, ('maps', 'Cameras') + (('dbc',) if dbc else ())), (vmaps, ('vmaps',)), (nav, ('mmaps',))):
            for name in names:
                require((base / name).is_dir(), 'map pack phase has no ' + name)
                gen.clone(base / name, data / name)
        report('map-pack-format-check')
        checked = check_pack(data)
        rows = gen.inventory(data)
        receipt = dict(formatVersion=1, scope=SCOPE, generation=key, inputs=inputs, files=rows, formats=checked,
                       providerOrder=dict(effectiveLocale=plan['effectiveLocale'],
                                          manifest=storage.identity(plan_path, order.MAX_MANIFEST), leftOut=left_out),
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
    parser.add_argument('--stock-world-generation', help="that generation's own name, when it is mounted under another")
    parser.add_argument('--locale', required=True)
    parser.add_argument('--threads', type=int, default=2, choices=(1, 2))
    parser.add_argument('--android-low-memory', action='store_true')
    parser.add_argument('--with-dbc', action='store_true', help="keep the client's DBC tables in the pack, for a server without its own")
    args = parser.parse_args()
    try:
        def run():
            selection = gen.document(args.selection)
            stock = None
            if args.stock_world is not None:
                try:
                    stock = StockWorld(args.stock_world, gen.tools_verified(args.tools, selection), args.stock_world_generation)
                except (OSError, ValueError) as unusable:
                    emit(event='phase', phase='stock-world-not-comparable', detail=str(unusable)[:300])
            return generate(args.store, args.game, args.generation, args.tools, selection, args.navigation,
                            args.navigation_sha256, args.locale, threads=args.threads, stock=stock, dbc=args.with_dbc)
        if args.android_low_memory:
            with world_io.android_policy(progress=report):
                receipt = run()
        else:
            receipt = run()
        result = {k: receipt[k] for k in ('generation', 'formats', 'navigation', 'seconds', 'stockWorld') if k in receipt}
        left_out = receipt.get('providerOrder', {}).get('leftOut', [])
        result['archivesLeftOut'] = len(left_out)
        if left_out: result['archivesLeftOutText'] = left_out_text(left_out, 1500)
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
