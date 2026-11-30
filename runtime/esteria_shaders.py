#!/usr/bin/env python3
"""Vulkan shaders for the Esteria profile's client, from its own shader translator.

Coordinator: the stock shader store and receipt (shader_generation.py's storage contract and the
fields stock_shader_generation.py writes) with content profile esteria-custom and this helper
closure. The receipt binds the import, the shader tools, the locale and these helpers; a complete
generation is reused, and a damaged one is rebuilt with --repair.

Translator: the Esteria shader tools' unchanged translate_shaders.py and bls package, in a fresh
child, with a provider index for a client with many archives. The stock adapter keeps every
provider's hash and block tables at once, bounded for the stock client's archives; here one
archive's tables are read at a time and only the entries of listed shader paths are kept. Pass
one lists every provider's shader paths; pass two looks each listed path up in every provider, so
an archive that holds a container without listing it still wins, as it does in the client.

What the engine does with a container it cannot use is kept: a missing or bad container falls
back one profile, and a delete marker removes that profile's path. What this reader cannot read
(an archive's tables, a listfile, a winning container) and records it cannot translate (shader
model 1 streams, which the Vulkan device's 3_0 chain does not select, records the emitter refuses
and modules the compiler rejects) are left out and listed in left-out.json beside the receipt; the
client still loads them and draws them with its untranslated fallback. Each distinct record is
emitted and compiled once before the translator's own --strict run, which then reuses that
compiler result for the identical module text, so its strict manifest holds every record kept.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import fcntl
import hashlib
import importlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import shutil
import struct
import sys
from types import SimpleNamespace
import uuid

try:
    from . import shader_generation as storage, stock_content_inspection as stock
    from . import stock_shader_translate as adapter, world_io
except ImportError:
    import shader_generation as storage
    import stock_content_inspection as stock
    import stock_shader_translate as adapter
    import world_io

CONTENT_PROFILE = 'esteria-custom'
HELPER_DIRECTORY = Path(__file__).resolve().parent
PREPARATION_HELPERS = ('esteria_shaders.py', 'stock_content_inspection.py', 'stock_shader_translate.py',
                       'shader_generation.py', 'extractor_order.py', 'world_io.py')
MAX_TABLE = 1 << 21            # entries in one archive's hash or block table, read one archive at a time
MAX_RETAINED = 1 << 20         # shader entries kept over all archives
MAX_LISTED_BYTES = 64 << 20    # listed shader paths over all archives
MAX_REPORTED = 64              # left-out items named in the report, per kind
MAX_REPORT_BYTES = 1 << 20
READ_ERRORS = (OSError, ValueError, RuntimeError, struct.error, IndexError, EOFError, MemoryError)
require = storage.require
identity = world_io.identity
execute = world_io.shader_execute


def helper_files():
    return {name: identity(HELPER_DIRECTORY / name, 131072) for name in PREPARATION_HELPERS}


# ------------------------------------------------------------------ what was left out

class Report:
    """Bounded record of what the translation could not use; counts are complete."""
    KINDS = ('archives', 'listfiles', 'containers', 'records', 'compiles')

    def __init__(self):
        self.counts = {kind: 0 for kind in self.KINDS}
        self.items = {kind: [] for kind in self.KINDS}

    def add(self, kind, **item):
        self.counts[kind] += 1
        if len(self.items[kind]) < MAX_REPORTED:
            self.items[kind].append({key: str(value)[:300] for key, value in item.items()})

    def summary(self):
        return dict(formatVersion=1, scope='esteria-shader-inputs-left-out', counts=dict(self.counts), **self.items)

    def write(self, path):
        raw = (json.dumps(self.summary(), sort_keys=True, separators=(',', ':')) + '\n').encode()
        require(len(raw) <= MAX_REPORT_BYTES, 'shader report exceeds its bound')
        storage.atomic(path, raw)


def reason(error):
    text = str(error) or type(error).__name__
    return type(error).__name__ + ': ' + text


# ------------------------------------------------------------------ the provider index

def name_hashes(mq, name):
    """The reader's three hashes of a name; they do not depend on the archive."""
    return mq.hash_string(name, 0), mq.hash_string(name, 1), mq.hash_string(name, 2)


def probe(table, size, blocks, hashes, locale, path):
    """mpq_extract.MPQ.find with precomputed hashes: the exact locale, else the neutral one."""
    first, a, b = hashes
    start, neutral = first % size, None
    for offset in range(size):
        na, nb, entry_locale, platform, block = table[(start + offset) % size]
        if block == 0xFFFFFFFF:
            break
        if na == a and nb == b and block != 0xFFFFFFFE:
            if block >= blocks:
                raise ValueError('invalid MPQ block index: %s' % path)
            if entry_locale == locale:
                return block
            if entry_locale == 0:
                neutral = block
    return neutral


def indexed_mpq_class(reader):
    """The reader's MPQ with its tables held only while the archive opens.

    Listing mode (wanted is None) reads the archive's (listfile) and keeps its shader paths;
    index mode keeps the block entries of the wanted names. Afterwards find() and read_file()
    see only those entries, with the stock adapter's delete-marker and size rules.
    """
    mq = reader.mq

    class IndexedMPQ(mq.MPQ):
        def __init__(self, path, locale=0, wanted=None):
            self._wanted, self._index = wanted, None
            self.listed, self.listing_problem = [], None
            super().__init__(path, locale)

        def _read_exact(self, size):
            maximum = mq.MAX_FILE_SIZE + ((mq.MAX_FILE_SIZE + 511) // 512 + 2) * 4
            stock.require(0 <= size <= maximum, 'MPQ read exceeds bounded member and sector-table limit: ' + str(self.path))
            return super()._read_exact(size)

        def _read_tables(self):
            hash_stored, block_stored = stock.table_spans(self, MAX_TABLE)
            tables = {}
            for name, position, stored, count, format_ in (
                    ('hash', self.hash_table_pos, hash_stored, self.hash_table_size, '<IIHHI'),
                    ('block', self.block_table_pos, block_stored, self.block_table_size, '<IIII')):
                self.f.seek(self.archive_offset + position)
                raw = stock.read_decrypted_table(self, stored, mq.hash_string('(%s table)' % name, 3), mq.CT)
                if stored != count * 16:
                    raw = mq.decompress_sector(bytes(raw), count * 16)
                high = None
                if name == 'block' and self.high_block_pos:
                    self.f.seek(self.archive_offset + self.high_block_pos)
                    high = self._read_exact(count * 2)
                tables[name] = stock.PackedTable(raw, format_, count, high)
            self.hash_table, self.block_table = tables['hash'], tables['block']
            kept, index = [], {}
            if self._wanted is None:
                try:
                    self._list()
                except READ_ERRORS as error:
                    self.listed, self.listing_problem = [], reason(error)
            else:
                for upper, hashes in self._wanted.items():
                    block = probe(self.hash_table, self.hash_table_size, len(self.block_table), hashes, self.locale, self.path)
                    if block is not None:
                        index[upper] = len(kept)
                        kept.append(self.block_table[block])
            # The archive's tables go; only the kept entries remain.
            self.hash_table, self.block_table, self._index = None, kept, index

        def _list(self):
            raw, _ = self.read_file('(listfile)') or (None, None)
            if raw is None:
                self.listing_problem = 'no (listfile)'
                return
            stock.require(len(raw) <= adapter.MAX_LISTFILE, 'shader listfile exceeds memory bound')
            found = set()
            for line in io.StringIO(raw.decode('ascii', 'replace')):
                line = line.strip()
                # The reader hashes str.upper() code points through a 256-entry table, so only
                # ASCII names can be looked up; shader paths are ASCII.
                if line.lower().startswith('shaders') and line.isascii():
                    found.add(line)
            self.listed = sorted(found)

        def find(self, name):
            if self._index is None:
                return mq.MPQ.find(self, name)
            return self._index.get(name.upper())

        def read_file(self, name):
            index = self.find(name)
            if index is not None:
                _, _, size, flags = self.block_table[index]
                if flags & adapter.MPQ_FILE_DELETE_MARKER:
                    member = '%s in %s' % (name, self.path)
                    stock.require(flags & mq.FLAG_EXISTS, 'MPQ hash references an absent block: ' + member)
                    stock.require(not flags & adapter.MPQ_FILE_PATCH_FILE, 'ambiguous MPQ delete marker and delta-patch: ' + member)
                    raise adapter.DeletedMember('MPQ delete marker for ' + member)
                maximum = adapter.MAX_LISTFILE if name.lower() == '(listfile)' else mq.MAX_FILE_SIZE
                stock.require(size <= maximum, 'shader/listfile member exceeds bound before allocation: ' + str(self.path))
            return super().read_file(name)

    return IndexedMPQ


def bounded_folder_class(reader):
    class BoundedFolder(reader.FolderArchive):
        def read_file(self, name):
            if name.lower() == '(listfile)':
                stock.require(len(self.files) <= adapter.MAX_RECORDS and
                    sum(len(item[0].encode('utf-8')) + 1 for item in self.files.values()) <= adapter.MAX_LISTFILE,
                    'folder shader inventory exceeds memory bound')
            return super().read_file(name)
    return BoundedFolder


def open_providers(reader, datadir, locale, report):
    """The engine's providers in priority order, indexed for the listed shader paths.

    Returns (opened, listed): opened is [(relative path, provider)], lowest priority first, and
    listed is every listed shader path as written. A standard archive whose tables cannot be
    read stops the translation; any other is left out and reported.
    """
    IndexedMPQ, BoundedFolder = indexed_mpq_class(reader), bounded_folder_class(reader)
    selected = reader.select_locale(datadir, locale)
    paths = reader.provider_paths(datadir, selected)
    hash_locale = reader.LOCALES.get(selected, 0)
    usable, listed, listed_bytes = [], set(), 0

    def keep(lines):
        nonlocal listed_bytes
        for line in lines:
            if line not in listed:
                listed_bytes += len(line) + 64
                require(len(listed) < adapter.MAX_RECORDS and listed_bytes <= MAX_LISTED_BYTES,
                        'combined shader inventory memory bound')
                listed.add(line)

    for path in paths:
        relative = str(path.relative_to(datadir)).replace(os.sep, '/')
        if path.is_dir():
            folder = BoundedFolder(path)
            keep(item[0] for item in folder.files.values())
            usable.append((relative, path, folder))
            continue
        try:
            listing = IndexedMPQ(path, hash_locale)
        except READ_ERRORS as error:
            require(not stock.standard_provider('Data/' + relative, selected or 'enUS'),
                    'a standard archive the shader reader cannot open: %s (%s)' % (relative, reason(error)))
            report.add('archives', archive=relative, reason=reason(error))
            continue
        try:
            if listing.listing_problem:
                report.add('listfiles', archive=relative, reason=listing.listing_problem)
            keep(listing.listed)
        finally:
            listing.close()
        usable.append((relative, path, None))
    mq = reader.mq
    wanted = {line.upper(): name_hashes(mq, line) for line in listed}
    opened, retained = [], 0
    try:
        for relative, path, folder in usable:
            if folder is not None:
                opened.append((relative, folder))
                continue
            provider = IndexedMPQ(path, hash_locale, wanted)
            opened.append((relative, provider))
            retained += len(provider.block_table)
            require(retained <= MAX_RETAINED, 'retained shader entries exceed their bound')
        return opened, sorted(listed)
    except BaseException:
        for _, provider in opened:
            provider.close()
        raise


# ------------------------------------------------------------------ the translator adapter

# The emitter's second line names every engine name that shares the record's bytes; the strict run
# knows them all, a record's trial only its own. It is a comment, so the compiler output is the same.
NAMES_LINE = re.compile(r'// .* (\((?:vs|ps)_\d_\d\), \d+ bytes, md5 [0-9a-f]{32})\Z')


def module_key(text):
    """The identity of a module's compiled form: its text with the names comment set aside."""
    lines = text.split('\n')
    if len(lines) > 1:
        match = NAMES_LINE.match(lines[1])
        if match:
            lines[1] = '// ' + match.group(1)
    return hashlib.sha256('\n'.join(lines).encode('utf-8')).hexdigest()

@contextmanager
def esteria_adapter(reader, translate, report, glslang, scratch):
    """Install the provider index, bounded records and emitter in this helper process only.

    scratch is an empty private directory for the compiler results of the record trials.
    """
    original = (reader.archives, reader.entries, reader.enumerate_records, translate.Emitter, translate.compile_glsl)
    emitter_module = importlib.import_module(reader.__package__ + '.emitter')
    last_emitter, state = [None], {'listed': []}
    compiled = {}  # sha256 of a module's text -> (its SPIR-V file, its disassembly file)

    def precompile(text, kind, name, stage):
        """Compile one module once with the original call; None when it compiled, else the log."""
        key = module_key(text)
        if key in compiled:
            return None
        folder = scratch / kind
        folder.mkdir(mode=0o700, exist_ok=True)
        source, module = folder / (name + '.glsl'), folder / (name + '.spv')
        source.write_text(text, encoding='utf-8', newline='\n')
        try:
            ok, listing, log = original[4](str(glslang), str(source), str(module), stage)
        finally:
            source.unlink()
        if not ok:
            return ' '.join(str(log).split())[:300] or 'rejected'
        disassembly = folder / (name + '.dis')
        disassembly.write_text(listing, encoding='utf-8', newline='\n')
        compiled[key] = (module, disassembly)
        return None

    def archives(datadir, locale=None):
        opened, state['listed'] = open_providers(reader, Path(datadir), locale, report)
        return opened

    def entries(archives_, prefix='shaders'):
        # The listed paths were collected while the providers opened, one archive at a time.
        return sorted(line for line in state['listed'] if line.lower().startswith(prefix.lower()))

    def container(provider, data, path, strict):
        """The container's records, or None when the engine would fall back past it."""
        if data is None or len(data) < 12:
            return None
        try:
            return list(adapter.container_records(data, True))
        except ValueError as error:
            report.add('containers', path=path, archive=provider, reason=reason(error))
            return None

    def trial(record, shader):
        """Emit and compile the record (and its fixed-function companion) once; '' when both work."""
        try:
            record._active_shader = shader
            emitter = original[3](record)
            text = emitter.run()
            problem = precompile(text, record.kind, record.md5, 'vert' if record.kind == 'vertex' else 'frag')
            if problem:
                return 'compiler: ' + problem
            if record.kind == 'vertex' and emitter.flags:
                companion, _ = emitter_module.companion_module(emitter, record)
                problem = precompile(companion, 'pixel', hashlib.md5(companion.encode('utf-8')).hexdigest(), 'frag')
                if problem:
                    return 'fixed-function companion compiler: ' + problem
            return ''
        except emitter_module.Refused as error:
            return 'refused: ' + str(error)
        except Exception as error:  # an emitter fault must not stop every other record
            return 'emitter ' + reason(error)
        finally:
            record._active_shader = None

    def verdict(record, kind):
        """'' for a record the strict run translates, else why it is left out; and its summary."""
        try:
            shader = reader.ir.decode_strict(record.code)
            if shader.kind != ('ps' if kind == 'pixel' else 'vs'):
                raise ValueError('stage mismatch: ' + shader.profile)
        except ValueError as error:
            model = (struct.unpack_from('<I', record.code)[0] >> 8) & 0xff if len(record.code) >= 4 else 0
            if model < 2:
                return 'shader model %d stream; the Vulkan device selects 3_0 profiles' % model, None
            return 'undecodable: ' + str(error), None
        summary = SimpleNamespace(kind=shader.kind, major=shader.major, minor=shader.minor, profile=shader.profile)
        return trial(record, shader), summary

    def enumerate_records(datadir, locale=None, strict=False):
        opened = archives(datadir, locale)
        result, code_pool, code_bytes, metadata_bytes = [], {}, 0, 0
        verdicts = {}  # md5 -> ('' or why it is left out, summary)
        try:
            inventory = reader.inventory(opened)
            for kind, profile, name in reader.resolve(inventory):
                chain = reader.VS_FALLBACK if kind == 'vertex' else reader.PS_FALLBACK
                records = None
                for candidate in chain[chain.index(profile):]:
                    low = name.lower()
                    if low not in inventory.get((kind, candidate), {}):
                        continue
                    candidate_name = inventory[(kind, candidate)][low]
                    path = reader.BS.join(['Shaders', kind.capitalize(), candidate, candidate_name + '.bls'])
                    try:
                        provider, data = reader.grab(opened, path)
                    except adapter.DeletedMember:
                        continue
                    except READ_ERRORS as error:
                        # The engine reads it; this reader cannot. Do not fall back to a container
                        # the engine would not select.
                        report.add('containers', path=path, reason=reason(error))
                        break
                    records = container(provider, data, path, strict)
                    if records is not None:
                        profile, name = candidate, candidate_name
                        break
                if not records:
                    continue
                for permutation, header, code in records:
                    stock.require(len(result) < adapter.MAX_RECORDS, 'shader record count exceeds memory bound')
                    metadata_bytes += 256 + len(name.encode('utf-8')) * 4
                    stock.require(metadata_bytes <= adapter.MAX_RECORD_METADATA, 'shader record metadata exceeds memory bound')
                    digest = hashlib.sha256(code).digest()
                    pooled = code_pool.get(digest)
                    if pooled is None or pooled != code:
                        code_bytes += len(code)
                        stock.require(code_bytes <= adapter.MAX_CODE_BYTES, 'distinct shader bytecode exceeds memory bound')
                        code_pool.setdefault(digest, code)
                    else:
                        code = pooled
                    record = adapter.CompactRecord()
                    record.kind, record.profile, record.name, record.perm = kind, profile, name, permutation
                    record.code, record.md5, record.hdr = code, hashlib.md5(code).hexdigest(), header
                    record.names, record._active_shader, record._strict, record._summary = [], None, True, None
                    known = verdicts.get(record.md5)
                    if known is None:
                        # The same bytecode is the same module: decide once per md5.
                        known = verdicts[record.md5] = verdict(record, kind)
                        if known[0]:
                            report.add('records', record='%s %s:%d' % (kind, name, permutation), md5=record.md5, reason=known[0])
                    elif known[0]:
                        report.counts['records'] += 1
                    if known[0]:
                        continue
                    record._summary = known[1]
                    result.append(record)
            return result
        finally:
            for _, provider in opened:
                provider.close()

    class BoundedEmitter(original[3]):
        def __init__(self, record):
            if last_emitter[0] is not None:
                last_emitter[0].release_metadata()
            if isinstance(record, adapter.CompactRecord):
                record._active_shader = reader.ir.decode_strict(record.code)
                try:
                    super().__init__(record)
                finally:
                    record._active_shader = None
            else:
                super().__init__(record)
            last_emitter[0] = self

        def release_metadata(self):
            for name in ('inputs', 'samplers', 'flags', 'reads', 'outputs'):
                value = getattr(self, name, None)
                if value is not None:
                    value.clear()

        def run(self):
            try:
                return super().run()
            finally:
                if isinstance(self.rec, adapter.CompactRecord):
                    self.sh = self.rec._summary
                    for name in ('body', 'defs', 'defi', 'temps', 'helpers', 'ops_used', 'outregs', 'in_masks', 'out_sems'):
                        getattr(self, name).clear()

    def compile_glsl(glslang, glsl_path, spv_path, stage, **bounds):
        """The trial's compiler result for the identical module text, else the original call."""
        text = Path(glsl_path).read_text(encoding='utf-8')
        cached = compiled.get(module_key(text))
        if cached is None:
            ok, listing, log = original[4](glslang, glsl_path, spv_path, stage, **bounds)
            if not ok:
                report.add('compiles', module=os.path.basename(str(glsl_path)), stage=stage,
                           reason=' '.join(str(log).split())[:300])
            return ok, listing, log
        module, disassembly = cached
        if os.path.lexists(spv_path):
            os.remove(spv_path)
        shutil.copyfile(module, spv_path)
        return True, disassembly.read_text(encoding='utf-8'), ''

    reader.archives, reader.entries, reader.enumerate_records = archives, entries, enumerate_records
    translate.Emitter, translate.compile_glsl = BoundedEmitter, compile_glsl
    try:
        yield
    finally:
        if last_emitter[0] is not None:
            last_emitter[0].release_metadata()
            last_emitter[0] = None
        reader.archives, reader.entries, reader.enumerate_records, translate.Emitter, translate.compile_glsl = original


def run(tools, revision, arguments, report, scratch):
    previous_bytecode, previous_bls, previous_path = sys.dont_write_bytecode, sys.modules.get('bls'), list(sys.path)
    try:
        sys.dont_write_bytecode = True
        reader, manifest = stock.load_reader(Path(tools), revision)
        package = sys.modules[reader.__package__]
        translate = importlib.import_module(reader.__package__ + '.translate')
        specification = importlib.util.spec_from_file_location('_esteria_custom_shader_entry', Path(tools) / 'translate_shaders.py')
        entry = importlib.util.module_from_spec(specification)
        specification.loader.exec_module(entry)
        sys.modules['bls'] = package
        with esteria_adapter(reader, translate, report, Path(tools) / 'bin/glslangValidator', Path(scratch)):
            result = entry.main(arguments)
        stock.require(stock.storage.tool_identity(Path(tools), revision) == manifest,
                      'immutable shader provider changed during translation')
        return result
    finally:
        if previous_bls is None:
            sys.modules.pop('bls', None)
        else:
            sys.modules['bls'] = previous_bls
        sys.path[:] = previous_path
        sys.dont_write_bytecode = previous_bytecode


def translate_main(argv):
    parser = argparse.ArgumentParser(prog='esteria_shaders.py translate')
    for name in ('tools', 'client', 'out', 'glslang', 'report'):
        parser.add_argument('--' + name, required=True, type=Path)
    parser.add_argument('--client-revision', required=True)
    parser.add_argument('--locale', required=True)
    parser.add_argument('--android-low-memory', action='store_true')
    args = parser.parse_args(argv)
    require(args.glslang == args.tools / 'bin/glslangValidator', 'verified shader compiler path required')
    arguments = ['--strict', '--client', str(args.client), '--locale', args.locale,
                 '--glslang', str(args.glslang), '--out', str(args.out)]
    report = Report()
    scratch = args.report.parent / ('.trial-compiles-' + uuid.uuid4().hex)
    scratch.mkdir(mode=0o700)
    try:
        if args.android_low_memory:
            with world_io.android_policy():
                result = run(args.tools, args.client_revision, arguments, report, scratch)
        else:
            result = run(args.tools, args.client_revision, arguments, report, scratch)
    except world_io.PreparationPaused:
        world_io.print_pause()
        return world_io.PAUSED_EXIT_CODE
    finally:
        shutil.rmtree(scratch, ignore_errors=True)
        try:
            report.write(args.report)
        except (OSError, ValueError) as error:
            print('shader report not written: ' + str(error), file=sys.stderr)
    print('ESTERIA_SHADERS_LEFT_OUT ' + json.dumps(report.counts, sort_keys=True), flush=True)
    return result


# ------------------------------------------------------------------ the coordinator

def generate(store, game, generation, tools, revision, locale, timeout=7200, *, android_low_memory=False, repair=False):
    if android_low_memory:
        with world_io.android_policy():
            return _generate(store, game, generation, tools, revision, locale, timeout, repair=repair)
    if world_io.enabled():
        return _generate(store, game, generation, tools, revision, locale, timeout, repair=repair)
    with world_io.adapt_helpers():
        return _generate(store, game, generation, tools, revision, locale, timeout, repair=repair)


def _complete(destination, inputs, key):
    """The receipt of a complete generation whose inputs and outputs still match, else None."""
    try:
        storage.canonical(destination)
        receipt = json.loads(storage.read(destination / 'receipt.json', storage.MAX_TEXT))
        require(type(receipt) is dict and set(receipt) == {'formatVersion', 'scope', 'generation', 'inputs',
                'outputs', 'graphicsQualified', 'androidQualified', 'gameplayQualified'} and
                type(receipt['formatVersion']) is int and receipt['formatVersion'] == 1 and
                receipt['scope'] == 'local-generated-shaders-not-render-qualified' and
                all(receipt[name] is False for name in ('graphicsQualified', 'androidQualified', 'gameplayQualified')) and
                receipt.get('inputs') == inputs and receipt.get('generation') == key and
                receipt.get('outputs') == storage.validate_output(destination / 'shaders'), 'prepared shader generation changed')
        return receipt
    except (OSError, ValueError) as error:
        raise storage.ShaderError('prepared shader generation changed; repair shaders (' + str(error)[:200] + ')') from error


def _generate(store, game, generation, tools, revision, locale, timeout=7200, *, repair=False):
    require(locale in storage.LOCALES, 'explicit supported locale required')
    store, game, tools = storage.canonical(store, create=True), storage.canonical(game), storage.canonical(tools)
    require(not any(a == b or a in b.parents or b in a.parents for a, b in
                    ((store, game), (store, tools), (game, tools))), 'shader/input/tool roots must be separate')
    lock = os.open(store / '.setup.lock', os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        inputs = {'formatVersion': 1, 'contentProfile': CONTENT_PROFILE, 'importGeneration': generation,
                  'clientRevision': revision, 'locale': locale, 'importMetadata': storage.imported(game, generation),
                  'toolManifestSha256': storage.tool_identity(tools, revision),
                  'preparationHelperSha256': identity(Path(__file__).resolve(), 131072)['sha256'],
                  'preparationHelperFiles': helper_files()}
        key = hashlib.sha256(storage.encoded(inputs)).hexdigest()
        generations = storage.canonical(store / 'generations', create=True)
        destination = generations / key
        receipt = None
        if destination.exists() or destination.is_symlink():
            try:
                receipt = _complete(destination, inputs, key)
            except storage.ShaderError:
                if not repair:
                    raise
                # The damaged generation is kept aside for the support bundle, never reused.
                damaged = storage.canonical(store / 'damaged', create=True)
                os.rename(destination, damaged / (key + '-' + uuid.uuid4().hex))
                storage.sync(generations)
        if receipt is None:
            receipt = _build(store, game, generation, tools, revision, locale, timeout, inputs, key, generations)
        require(storage.imported(game, generation) == inputs['importMetadata'] and
                identity(Path(__file__).resolve(), 131072)['sha256'] == inputs['preparationHelperSha256'] and
                helper_files() == inputs['preparationHelperFiles'], 'import or helper changed before shader activation')
        storage.atomic(store / 'current', (key + '\n').encode())
        return receipt
    finally:
        os.close(lock)


def _build(store, game, generation, tools, revision, locale, timeout, inputs, key, generations):
    staging = storage.canonical(store / 'staging', create=True) / (key + '-' + uuid.uuid4().hex)
    staging.mkdir(mode=0o700)
    try:
        shaders = staging / 'shaders'
        shaders.mkdir(mode=0o700)
        data = game / 'generations' / generation / 'data'
        command = [sys.executable, '-B', '-s', '-E', str(Path(__file__).resolve()), 'translate',
                   '--tools', str(tools), '--client-revision', revision, '--client', str(data),
                   '--locale', locale, '--glslang', str(tools / 'bin/glslangValidator'),
                   '--out', str(shaders), '--report', str(staging / 'left-out.json')]
        if world_io.enabled():
            command.append('--android-low-memory')
            execute(command, staging / 'setup.log', timeout, cache_inputs=world_io.archive_paths(data))
        else:
            execute(command, staging / 'setup.log', timeout)
        outputs = storage.validate_output(shaders)
        require(storage.imported(game, generation) == inputs['importMetadata'] and
                storage.tool_identity(tools, revision) == inputs['toolManifestSha256'] and
                identity(Path(__file__).resolve(), 131072)['sha256'] == inputs['preparationHelperSha256'] and
                helper_files() == inputs['preparationHelperFiles'], 'inputs changed during shader setup')
        left_out = json.loads(storage.read(staging / 'left-out.json', MAX_REPORT_BYTES))
        require(type(left_out) is dict and left_out.get('scope') == 'esteria-shader-inputs-left-out',
                'invalid shader left-out report')
        receipt = {'formatVersion': 1, 'scope': 'local-generated-shaders-not-render-qualified',
                   'generation': key, 'inputs': inputs, 'outputs': outputs,
                   'graphicsQualified': False, 'androidQualified': False, 'gameplayQualified': False}
        for name in outputs:
            with (shaders / name).open('rb') as source:
                os.fsync(source.fileno())
        for folder in ('vertex', 'pixel'):
            storage.sync(shaders / folder)
        storage.sync(shaders)
        storage.atomic(staging / 'receipt.json', storage.encoded(receipt))
        os.rename(staging, generations / key)
        storage.sync(generations)
        print('ESTERIA_SHADERS ' + json.dumps(dict(generation=key, modules=sum(1 for name in outputs if name.endswith('.spv')),
                                                  leftOut=left_out['counts']), sort_keys=True), flush=True)
        return receipt
    finally:
        if staging.exists():
            shutil.rmtree(staging, ignore_errors=True)


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    if argv[:1] == ['translate']:
        return translate_main(argv[1:])
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    for name in ('store', 'game', 'tools'):
        parser.add_argument('--' + name, required=True, type=Path)
    parser.add_argument('--generation', required=True)
    parser.add_argument('--client-revision', required=True)
    parser.add_argument('--locale', required=True)
    parser.add_argument('--content-profile', choices=(CONTENT_PROFILE,), default=CONTENT_PROFILE)
    parser.add_argument('--android-low-memory', action='store_true')
    parser.add_argument('--repair', action='store_true')
    args = parser.parse_args(argv)
    try:
        receipt = generate(args.store, args.game, args.generation, args.tools, args.client_revision, args.locale,
                           android_low_memory=args.android_low_memory, repair=args.repair)
        print('Shader generation prepared: ' + receipt['generation'] + '; rendering remains unqualified')
        return 0
    except world_io.PreparationPaused:
        world_io.print_pause()
        return world_io.PAUSED_EXIT_CODE
    except (OSError, ValueError) as error:
        print('Shader generation failed (' + type(error).__name__ + '): ' + str(error) + '; previous output preserved', file=sys.stderr)
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
