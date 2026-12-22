#!/usr/bin/env python3
"""Build this app's own client bundles: the reconstructed client in a server layout, and its shader translator.

There are two layouts (--layout). `esteria` is the Esteria profile's client, described below. `standard`
(profiles/standard-client) is the same client built for the update fields of an unmodified 3.3.5a server,
25 quests and 36 container slots; it brings no shader translator of its own, because its translator sources
are the Esteria client's byte for byte (checked against that bundle, --translator), so it uses that one.

The client is the ARM64 build of wowdecomp_esteria at the profile's pinned client revision, taken
from that repository's own CI artifact: profiles/esteria/client-provider.lock.json pins the run,
the artifact id and the artifact's byte size and SHA-256, so every byte of it is fixed. It is
packaged the way tools/provider_client_runtime.py packages the stock client (that frozen tool is
reused, unchanged, for every shared step), with the 1000-slot quest protocol this profile's server
needs and the notices of that source tree.

The shader translator is the stock shader tool bundle with the translator sources of the same
client revision. Only bls/archive.py (the client's locale rotation) and bls/emitter.py (more D3D9
instructions) differ from the stock revision; the compiler, provenance, notices and corresponding
sources are the stock bundle's byte for byte. tools/provider_shader_tools.py (unchanged) packages
it from a derived input lock written next to it.

Output, what -PesteriaClientBundleDir expects:
  client-bundle.json   the descriptor that profiles/esteria/client-bundle.lock.json pins
  client-runtime/      client-arm64.archive, provider.json, NOTICE.txt
  shader-tools/        shader-tools-arm64.archive, provider.json, bundle.json, NOTICE.txt, input-lock.json
"""
from __future__ import annotations

import argparse
import contextlib
import dataclasses
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import types

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import package_shader_tools as shader_bundle  # noqa: E402
from tools import provider_client_runtime as client  # noqa: E402
from tools import provider_shader_tools as shader_provider  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
CLIENT_LOCK = ROOT / 'profiles/esteria/client-provider.lock.json'
SOURCE_LOCK = ROOT / 'profiles/esteria/sources.lock.json'
RUNTIME_LOCK = ROOT / 'runtime/runtime-sources.lock.json'
REPOSITORY = 'Russianranger/wowdecomp_esteria'
QUEST_SLOTS = 1000


@dataclasses.dataclass(frozen=True)
class Layout:
    """One server layout the client is built for, and where its pins live."""
    name: str
    profile: str
    folder: Path
    quests: int
    containers: int
    artifact: str
    translator: bool

    @property
    def client_lock(self) -> Path: return self.folder / 'client-provider.lock.json'
    @property
    def source_lock(self) -> Path: return self.folder / 'sources.lock.json'
    @property
    def bundle_lock(self) -> Path: return self.folder / 'client-bundle.lock.json'
    @property
    def compatibility(self) -> dict:
        return dict(base_client_build=12340, extended_limits=True, container_slots=self.containers,
                    quest_log_slots=self.quests, client_class_capacity=32)


ESTERIA = Layout('esteria', 'esteria-custom', ROOT / 'profiles/esteria', QUEST_SLOTS, 254, 'client-ARM64-', True)
STANDARD = Layout('standard', 'standard-client', ROOT / 'profiles/standard-client', 25, 36, 'client-ARM64-standard-', False)
LAYOUTS = {layout.name: layout for layout in (ESTERIA, STANDARD)}
COMPATIBILITY = ESTERIA.compatibility
# zlib became zlib-ng in the Esteria line (its LICENSE.md matches the notice pattern already).
EXTRA_NOTICES = ['ThirdParty/zlib-ng/README.md', 'ThirdParty/freetype/docs/FTL.txt', 'ThirdParty/freetype/docs/GPL.txt',
                 'ThirdParty/freetype/src/autohint/CatharonLicense.txt']
RECIPES = ['cmake/XvidPortable.cmake', 'Tools/XvidDecoder/CMakeLists.txt', 'Tools/XvidDecoder/XvidDecoder.cpp',
           'Tools/XvidDecoder/XvidDecoder.def', 'Tools/RuntimeManifest/generate.py']
MAX_BINARY = 192 << 20
TRANSLATOR = shader_bundle.PYTHON
DERIVED_SHADER_FILES = {'tools/bls/archive.py', 'tools/bls/emitter.py'}
require = client.require
encoded = client.encoded


def identity(path: Path) -> dict:
    return client.identity(path)


def load_client_lock(path: Path | None = None, layout: Layout = ESTERIA) -> tuple[bytes, dict]:
    raw = client.small(path or layout.client_lock)
    lock = json.loads(raw)
    sources = json.loads(client.small(layout.source_lock))
    revision = sources['sources']['client']['commit']
    require(raw == encoded(lock), 'esteria-client-lock-not-canonical')
    require(set(lock) == {'formatVersion', 'scope', 'repository', 'workflowRun', 'attempt', 'artifactId', 'artifactName',
                          'sourceRevision', 'buildId', 'artifact', 'androidRuntimeQualified'} and
            lock['formatVersion'] == 1 and lock['scope'] == 'esteria-client-build-artifact' and
            lock['repository'] == REPOSITORY and type(lock['workflowRun']) is int and type(lock['attempt']) is int and
            type(lock['artifactId']) is int and lock['sourceRevision'] == revision and
            lock['artifactName'] == layout.artifact + revision and
            lock['buildId'] == '%d.%d' % (lock['workflowRun'], lock['attempt']) and
            set(lock['artifact']) == {'bytes', 'sha256'} and type(lock['artifact']['bytes']) is int and
            re.fullmatch('[0-9a-f]{64}', lock['artifact']['sha256']) and lock['androidRuntimeQualified'] is False,
            'esteria-client-lock-format')
    return raw, lock


def download(output: Path, layout: Layout = ESTERIA) -> dict:
    """The pinned artifact zip through the GitHub API (the repository is public)."""
    _, lock = load_client_lock(layout=layout)
    require(not os.path.lexists(output), 'esteria-client-download-exists')
    partial = output.with_name(output.name + '.partial')
    with partial.open('xb') as target:
        subprocess.run(['gh', 'api', '-H', 'Accept: application/vnd.github+json',
                        'repos/%s/actions/artifacts/%d/zip' % (REPOSITORY, lock['artifactId'])], check=True, stdout=target)
    found = identity(partial)
    require(found == lock['artifact'], 'esteria-client-artifact-identity:%s' % json.dumps(found))
    os.replace(partial, output)
    return found


# ------------------------------------------------------------------ the client provider

def derived_pin(artifact: Path, lock: dict) -> dict:
    """The stock provider's input shape; the build manifest digest is read from the pinned bytes."""
    with client.archives.plain_file(artifact) as stream, client.checked_zip(stream) as archive:
        entry = archive.getinfo('bin/Win/ARM64/client-build.json')
        require(0 < entry.file_size <= client.META_LIMIT, 'esteria-client-build-manifest-size')
        build = archive.read(entry)
    return dict(formatVersion=1, scope='measured-reconstructed-client-provider-inputs', sourceRevision=lock['sourceRevision'],
                workflowRun=lock['workflowRun'], buildId=lock['buildId'], artifactId=lock['artifactId'],
                artifact=lock['artifact'], buildManifestSha256=hashlib.sha256(build).hexdigest(),
                androidRuntimeQualified=False)


# Esteria's patch archives replace GlueXML and FrameXML, so its client must be built without the stock
# interface and MPQ file-signature checks: with them it stops at "Your login interface files are
# corrupt" (owner Thor report on v38). The pinned artifact carries the build's CMake cache.
REQUIRED_BUILD_OPTIONS = {'WOWDECOMP_DISABLE_SIGNATURE_CHECKS': 'ON', 'WOWDECOMP_QUEST_LOG_SLOTS': str(QUEST_SLOTS),
                          'WOWDECOMP_EXTENDED_LIMITS': 'ON', 'WOWDECOMP_RETAIL_ASSETS': 'ON'}
CMAKE_CACHE = 'build/client/CMakeCache.txt'


def build_options(cache: bytes) -> dict:
    """The WOWDECOMP_* entries of a CMake cache (NAME:TYPE=VALUE lines)."""
    options = {}
    for line in cache.decode('utf-8', 'replace').splitlines():
        match = re.fullmatch(r'(WOWDECOMP_[A-Z0-9_]+):[A-Z]+=(.*)', line.strip())
        if match: options[match.group(1)] = match.group(2)
    return options


def require_build_options(cache: bytes, layout: Layout = ESTERIA):
    options, required = build_options(cache), dict(REQUIRED_BUILD_OPTIONS)
    if layout is not ESTERIA:
        required.update(WOWDECOMP_QUEST_LOG_SLOTS=str(layout.quests), WOWDECOMP_CONTAINER_SLOTS=str(layout.containers))
    for name, value in required.items():
        require(options.get(name) == value, 'esteria-client-build-option:%s=%s' % (name, options.get(name)))


def copy_selected(archive, tree):
    """provider_client_runtime.copy_selected with room for the larger Esteria executable."""
    for original, name in client.SELECTED.items():
        entry = archive.getinfo(original)
        maximum = MAX_BINARY if name.startswith('bin/') else client.META_LIMIT
        require(0 < entry.file_size <= maximum, 'esteria-client-selected-member-size-limit:' + original)
        target = tree / name; target.parent.mkdir(parents=True, exist_ok=True)
        with archive.open(entry) as incoming, target.open('xb') as output:
            shutil.copyfileobj(incoming, output, client.archives.BUFFER)
        require(target.stat().st_size == entry.file_size, 'esteria-client-member-size-changed')


def prepare_client(artifact: Path, source: Path, tree: Path, pin: dict, source_bytes: bytes, layout: Layout = ESTERIA):
    """provider_client_runtime.prepare for the layout's lock and its protocol."""
    runtime_raw, _, wine = client.runtime_selection(RUNTIME_LOCK)
    lock = json.loads(source_bytes); source_pin = lock['sources']['client']
    require(source_pin['commit'] == pin['sourceRevision'] and not source_pin['patches'] and not source_pin['submodules'],
            'esteria-client-source-pin-mismatch')
    client.fetch_sources.verify_checkout(source, source_pin, [])
    require(lock['compatibility'] == layout.compatibility, 'esteria-client-protocol-lock-mismatch')
    with client.archives.plain_file(artifact) as stream:
        before = os.fstat(stream.fileno())
        require(before.st_size == pin['artifact']['bytes'] and
                client.archives.hash_stream(stream, before.st_size) == pin['artifact']['sha256'], 'esteria-client-artifact-identity')
        with client.checked_zip(stream) as archive:
            entry = archive.getinfo(CMAKE_CACHE)
            require(0 < entry.file_size <= 4 << 20, 'esteria-client-cmake-cache-size')
            require_build_options(archive.read(entry), layout)
            copy_selected(archive, tree)
    build_bytes = client.small(tree / 'metadata/client-build.json'); manifest = json.loads(build_bytes)
    require(hashlib.sha256(build_bytes).hexdigest() == pin['buildManifestSha256'], 'esteria-client-build-manifest-pin')
    parser = types.ModuleType('pinned_client_manifest')
    parser_source = client.source_blob(source, pin['sourceRevision'], 'Tools/RuntimeManifest/generate.py')
    exec(compile(parser_source, 'pinned-client/Tools/RuntimeManifest/generate.py', 'exec'), parser.__dict__)
    protocol = dict(parser.PROTOCOL, quest_slots=layout.quests, container_slots=layout.containers)
    actual = [parser.inspect_file(tree / 'bin' / name, 'ARM64', name.endswith('.dll')) for name in client.BINARIES]
    expected = dict(schema_version=1, component='esteria-reconstructed-client', evidence='build-only',
                    architecture='ARM64', source_revision=pin['sourceRevision'], build_id=pin['buildId'], protocol=protocol,
                    descriptor_manifest=parser.descriptor_info(tree / 'metadata/limits.json', protocol), files=actual)
    selected_capabilities = client.capabilities(parser)
    if selected_capabilities is not None: expected['capabilities'] = selected_capabilities
    if encoded(manifest) != encoded(expected):
        # Say which field differs: the manifest is small and holds no secrets.
        fields = sorted(key for key in set(manifest) | set(expected) if manifest.get(key) != expected.get(key))
        raise ValueError('esteria-client-build-manifest-differs-from-actual-images: ' + ', '.join(fields) + '\n' +
                         json.dumps({key: manifest.get(key) for key in fields}, sort_keys=True)[:4000])
    for name in client.BINARIES: client.no_delay_imports(tree / 'bin' / name)
    imports = sorted({name.casefold() for image in actual for name in image['imports']})
    require('xviddecoder.dll' in imports, 'esteria-client-local-codec-import-missing')
    tracked = client.fetch_sources.run('git', 'ls-tree', '-r', '--name-only', pin['sourceRevision'], cwd=source).splitlines()
    notices = [name for name in tracked if re.fullmatch(r'(?:license|copying|notice|copyright)(?:[._-].*)?',
                                                        PurePosixPath(name).name, re.I)]
    notices += EXTRA_NOTICES
    require(len(set(notices)) <= 128, 'esteria-client-notice-count-limit')
    for prefix, names in [('notices', sorted(set(notices))), ('source-recipes', RECIPES)]:
        for name in names:
            target = tree / prefix / name; target.parent.mkdir(parents=True, exist_ok=True)
            data = client.source_blob(source, pin['sourceRevision'], name)
            if target.exists(): require(client.small(target) == data, 'esteria-artifact-source-notice-mismatch')
            else: target.write_bytes(data)
    (tree / 'NOTICE.txt').write_bytes(client.NOTICE)
    (tree / 'metadata/sources.lock.json').write_bytes(source_bytes)
    marker = dict(formatVersion=1, scope='packaged-reconstructed-windows-arm64-client',
        source=source_pin, sourceLockSha256=hashlib.sha256(source_bytes).hexdigest(), inputArtifact=pin,
        buildId=pin['buildId'], protocol=manifest['protocol'], executable='bin/WowClient64.exe',
        runtimeDlls=['bin/XvidDecoder.dll'], directWineImports=[name for name in imports if name != 'xviddecoder.dll'],
        delayImportsAbsent=True, peImportsVerified=True, completeDynamicImportClosureQualified=False,
        requiredExternalContent=['build-12340-effective-Data', 'matching-Esteria-catalogs', 'generated-VulkanShaders'],
        mutableSessionPaths=['WTF', 'Cache', 'Logs', 'Screenshots', 'WowClient_crash.log', 'EsteriaDecomp.log'],
        requiredWineRuntime=dict(archiveSha256=wine['archive']['sha256'], manifestSha256=wine['manifest']['sha256']),
        windowsCompatibilityRuntimeRequired=True, androidRuntimeQualified=False, gameInitializationQualified=False,
        gameLoginQualified=False)
    if selected_capabilities is not None: marker['capabilities'] = selected_capabilities
    marker['selectedInputs'] = {client.RUNTIME_INPUT: dict(bytes=len(runtime_raw), sha256=hashlib.sha256(runtime_raw).hexdigest())}
    (tree / client.MARKER).write_bytes(encoded(marker))
    inventory = {str(path.relative_to(tree)): identity(path) for path in sorted(tree.rglob('*')) if path.is_file()}
    for image in actual: inventory['bin/' + image['name']].update(peMachine='0xaa64')
    return marker, inventory


def client_provider(artifact: Path, source: Path, output: Path, layout: Layout = ESTERIA) -> dict:
    """output/{client-arm64.archive, provider.json, NOTICE.txt}, shaped as the stock provider."""
    lock_raw, lock = load_client_lock(layout=layout)
    pin = derived_pin(artifact, lock)
    source_bytes = client.small(layout.source_lock); client.fetch_sources.load_lock(layout.source_lock)
    with tempfile.TemporaryDirectory(prefix='esteria-client-provider-') as temporary:
        tree = Path(temporary) / 'tree'; tree.mkdir()
        marker, inventory = prepare_client(artifact, source, tree, pin, source_bytes, layout)
        output.mkdir(parents=True)
        archive = output / client.ARCHIVE
        client.write_archive(archive, tree, inventory)
        limits = client.audit(archive, inventory)
    proof = dict(formatVersion=1, scope='android-reconstructed-client-install-only', packageKey='client-arm64',
        archive=dict(identity(archive), assetPath='client-runtime/' + client.ARCHIVE),
        inputLockSha256=hashlib.sha256(lock_raw).hexdigest(), sourceRevision=pin['sourceRevision'],
        sourceLockSha256=marker['sourceLockSha256'], buildId=pin['buildId'], protocol=marker['protocol'],
        requiredWineRuntime=marker['requiredWineRuntime'],
        requiredWineArchiveSha256=marker['requiredWineRuntime']['archiveSha256'],
        requiredFiles=inventory, archiveEntries=len(inventory), archiveFileBytes=limits['fileBytes'],
        limits=dict(limits, metadataBytes=16 * 1024**2), maximumHardLinkCopies=0, maximumHardLinkCopyBytes=0,
        maximumPhysicalFileBytes=limits['fileBytes'],
        freshSetupFreeBytes=archive.stat().st_size + limits['fileBytes'] + 80 * 1024**2,
        archiveVerified=True, peHeadersAndDirectImportsVerified=True, completeDynamicImportClosureQualified=False,
        androidRuntimeQualified=False, gameInitializationQualified=False, gameLoginQualified=False,
        capabilities=marker.get('capabilities'), selectedInputs=marker['selectedInputs'], inputArtifact=pin)
    if proof['capabilities'] is None: del proof['capabilities']
    require(len(encoded(proof)) <= client.META_LIMIT, 'esteria-client-provider-metadata-limit')
    (output / 'provider.json').write_bytes(encoded(proof))
    (output / 'NOTICE.txt').write_bytes(client.NOTICE)
    return proof


# ------------------------------------------------------------------ the shader translator

def stock_shader_members(archive: Path) -> dict:
    """Every member of the stock shader provider archive, after the stock verifier read it back."""
    pin = shader_provider.load_pin()
    shader_provider.verify_archive(archive, pin)
    members = {}
    with tarfile.open(archive, 'r:gz') as tar:
        for item in tar:
            require(item.isfile() and item.name in shader_provider.inventory(pin), 'esteria-stock-shader-member')
            members[item.name] = tar.extractfile(item).read()
    require(set(members) == set(shader_provider.inventory(pin)), 'esteria-stock-shader-members')
    return pin, members


def shader_tools(stock_archive: Path, source: Path, output: Path) -> dict:
    """The stock bundle with this client revision's translator, packaged by the stock provider tool."""
    revision = json.loads(client.small(SOURCE_LOCK))['sources']['client']['commit']
    stock, members = stock_shader_members(stock_archive)
    files, git_files = {}, {}
    for name in TRANSLATOR:
        raw, pin = shader_bundle.checkout_blob(source, revision, 'Tools/VulkanShaders/' + name)
        changed = members['tools/' + name] != raw
        require(changed == ('tools/' + name in DERIVED_SHADER_FILES), 'esteria-shader-translator-difference:' + name)
        members['tools/' + name] = raw
        files[name] = {k: pin[k] for k in ('bytes', 'sha256')}; git_files[name] = pin
    files['bin/glslangValidator'] = {k: stock['files'][shader_provider.COMPILER][k] for k in ('bytes', 'sha256')}
    readme, _ = shader_bundle.checkout_blob(source, revision, 'Tools/VulkanShaders/README.md')
    members['provenance/client-shader-README.md'] = readme
    manifest = shader_bundle.encoded(dict(formatVersion=1, clientRevision=revision, files=files))
    members['tools/shader-tools.json'] = manifest
    report = json.loads(members['provenance/bundle.json'])
    require(report['clientRevision'] == stock['clientRevision'], 'esteria-stock-shader-report')
    report.update(clientRevision=revision, clientGitFiles=git_files, toolManifestSha256=hashlib.sha256(manifest).hexdigest(),
                  derivedFrom=dict(clientRevision=stock['clientRevision'], bundleReceiptSha256=stock['bundleReceiptSha256'],
                                   changedFiles=sorted(DERIVED_SHADER_FILES), reason='translator of the Esteria client revision'))
    receipt = shader_bundle.encoded(report)
    members['provenance/bundle.json'] = receipt
    pin = json.loads(json.dumps(stock))
    pin.update(clientRevision=revision, bundleReceiptSha256=hashlib.sha256(receipt).hexdigest(),
               toolManifestSha256=hashlib.sha256(manifest).hexdigest())
    for name, raw in members.items():
        if name in pin['files']: pin['files'][name] = dict(bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())
    with tempfile.TemporaryDirectory(prefix='esteria-shader-tools-') as temporary:
        directory = Path(temporary) / 'bundle'
        for name, raw in members.items():
            if name == pin['helper']['installedPath']: continue
            target = directory / name; target.parent.mkdir(parents=True, exist_ok=True); target.write_bytes(raw)
            if name == shader_provider.COMPILER: target.chmod(0o755)
        input_lock = Path(temporary) / 'input-lock.json'
        input_lock.write_bytes(shader_bundle.encoded(pin))
        built = Path(temporary) / 'provider'
        shader_provider.build(directory, built, input_lock=input_lock)
        assets = built / 'assets' / shader_provider.ASSETS
        output.mkdir(parents=True)
        for name in sorted(shader_provider.NAMES): shutil.copy2(assets / name, output / name)
        shutil.copy2(input_lock, output / 'input-lock.json')
    return json.loads((output / 'provider.json').read_bytes())


def shared_translator(source: Path, revision: str, bundle: Path) -> dict:
    """The Esteria bundle's shader tools, once this client's translator sources proved to be the same files."""
    descriptor = verify(bundle)
    pinned = json.loads(client.small(bundle / 'shader-tools/input-lock.json'))['files']
    for name in TRANSLATOR:
        raw, _ = shader_bundle.checkout_blob(source, revision, 'Tools/VulkanShaders/' + name)
        require(pinned['tools/' + name] == dict(bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest()),
                'standard-client-translator-differs:' + name)
    return dict(requiredWineArchiveSha256=descriptor['requiredWineArchiveSha256'], **descriptor['shaderTools'])


# ------------------------------------------------------------------ the bundle

def build(artifact: Path, source: Path, stock_shader_archive: Path | None, output: Path, layout: Layout = ESTERIA,
          translator: Path | None = None) -> dict:
    output = Path(os.path.abspath(output))
    require(not os.path.lexists(output), 'esteria-client-bundle-output-exists')
    stage = Path(tempfile.mkdtemp(prefix='.' + output.name + '.', dir=output.parent))
    try:
        provider = client_provider(artifact, source, stage / 'client-runtime', layout)
        shaders = shader_tools(stock_shader_archive, source, stage / 'shader-tools') if layout.translator else \
            shared_translator(source, provider['sourceRevision'], translator)
        require(provider['requiredWineArchiveSha256'] == shaders['requiredWineArchiveSha256'],
                'esteria-client-and-shader-wine-differ')
        lock_raw, lock = load_client_lock(layout=layout)
        descriptor = dict(formatVersion=1, scope='esteria-client-bundle', profile=layout.profile,
            clientRevision=lock['sourceRevision'], sourceLockSha256=identity(layout.source_lock)['sha256'],
            clientInputLockSha256=hashlib.sha256(lock_raw).hexdigest(), clientArtifact=lock,
            protocol=provider['protocol'], requiredWineArchiveSha256=provider['requiredWineArchiveSha256'],
            files={folder + '/' + path.name: identity(path) for folder in ('client-runtime', 'shader-tools')
                   if (stage / folder).is_dir() for path in sorted((stage / folder).iterdir())},
            shaderTools=dict(inputLockSha256=shaders['inputLockSha256'], toolManifestSha256=shaders['toolManifestSha256'],
                             clientRevision=shaders['clientRevision']),
            androidRuntimeQualified=False, gameInitializationQualified=False, gameplayQualified=False)
        (stage / 'client-bundle.json').write_bytes(encoded(descriptor))
        verify(stage, layout)
        os.replace(stage, output)
        return descriptor
    finally:
        if stage.exists(): shutil.rmtree(stage)


def verify(directory: Path, layout: Layout = ESTERIA) -> dict:
    """The bundle's files against its descriptor, and both providers against their own verifiers."""
    descriptor = json.loads(client.small(directory / 'client-bundle.json'))
    require(descriptor.get('formatVersion') == 1 and descriptor.get('scope') == 'esteria-client-bundle' and
            descriptor.get('profile') == layout.profile, 'esteria-client-bundle-descriptor')
    found = {path.relative_to(directory).as_posix() for path in directory.rglob('*') if path.is_file()}
    require(found == set(descriptor['files']) | {'client-bundle.json'}, 'esteria-client-bundle-file-set')
    for name, pin in descriptor['files'].items():
        require(identity(directory / name) == pin, 'esteria-client-bundle-file:' + name)
    proof = json.loads(client.small(directory / 'client-runtime/provider.json'))
    client.audit(directory / 'client-runtime' / client.ARCHIVE, proof['requiredFiles'])
    require(proof['archive']['sha256'] == descriptor['files']['client-runtime/' + client.ARCHIVE]['sha256'] and
            proof['sourceRevision'] == descriptor['clientRevision'] and proof['protocol']['quest_slots'] == layout.quests and
            proof['protocol']['container_slots'] == layout.containers, 'esteria-client-provider-descriptor')
    if not layout.translator:
        return descriptor
    with tempfile.TemporaryDirectory(prefix='esteria-shader-verify-') as temporary:
        assets = Path(temporary) / 'assets' / shader_provider.ASSETS; assets.mkdir(parents=True)
        for name in shader_provider.NAMES: shutil.copy2(directory / 'shader-tools' / name, assets / name)
        shader_provider.verify(Path(temporary), input_lock=directory / 'shader-tools/input-lock.json')
    return descriptor


BUNDLE_LOCK = ROOT / 'profiles/esteria/client-bundle.lock.json'


def load_bundle_lock(path: Path | None = None, layout: Layout = ESTERIA) -> dict:
    lock = json.loads(client.small(path or layout.bundle_lock))
    revision = json.loads(client.small(layout.source_lock))['sources']['client']['commit']
    require(set(lock) == {'formatVersion', 'scope', 'repository', 'workflowRun', 'artifactId', 'artifact',
                          'bundleDescriptorSha256', 'clientRevision'} and
            lock['formatVersion'] == 1 and lock['scope'] == 'esteria-client-bundle-artifact' and
            lock['repository'] == 'Russianranger/esteria_android' and type(lock['workflowRun']) is int and
            type(lock['artifactId']) is int and lock['clientRevision'] == revision and
            re.fullmatch('[0-9a-f]{64}', lock['bundleDescriptorSha256']) and
            set(lock['artifact']) == {'bytes', 'sha256'} and re.fullmatch('[0-9a-f]{64}', lock['artifact']['sha256']),
            'esteria-client-bundle-lock-format')
    return lock


def acquire(output: Path, lock_path: Path | None = None, layout: Layout = ESTERIA) -> dict:
    """The pinned bundle artifact, unpacked and verified: what -PesteriaClientBundleDir (-PstandardClientBundleDir) expects."""
    import zipfile
    lock = load_bundle_lock(lock_path, layout)
    output = Path(os.path.abspath(output))
    require(not os.path.lexists(output), 'esteria-client-bundle-output-exists')
    api = ['gh', 'api', '-H', 'Accept: application/vnd.github+json']
    metadata = json.loads(subprocess.run([*api, 'repos/%s/actions/artifacts/%d' % (lock['repository'], lock['artifactId'])],
                                         check=True, capture_output=True).stdout)
    require(metadata.get('expired') is False and metadata.get('size_in_bytes') == lock['artifact']['bytes'] and
            metadata.get('digest') == 'sha256:' + lock['artifact']['sha256'] and
            metadata.get('workflow_run', {}).get('id') == lock['workflowRun'], 'esteria-client-bundle-remote-artifact-changed')
    stage = Path(tempfile.mkdtemp(prefix='.' + output.name + '.', dir=output.parent))
    try:
        archive = stage / 'bundle.zip'
        with archive.open('xb') as target:
            subprocess.run([*api, 'repos/%s/actions/artifacts/%d/zip' % (lock['repository'], lock['artifactId'])],
                           check=True, stdout=target)
        require(identity(archive) == lock['artifact'], 'esteria-client-bundle-download-differs')
        bundle = stage / 'bundle'
        with zipfile.ZipFile(archive) as packed:
            for info in packed.infolist():
                if info.is_dir(): continue
                name = PurePosixPath(info.filename)
                require(not name.is_absolute() and '..' not in name.parts and len(name.parts) <= 2 and
                        (len(name.parts) == 1 or name.parts[0] in ('client-runtime', 'shader-tools')), 'esteria-client-bundle-member')
                target = bundle / name; target.parent.mkdir(parents=True, exist_ok=True)
                with packed.open(info) as source, target.open('xb') as written: shutil.copyfileobj(source, written, 1 << 20)
        require(identity(bundle / 'client-bundle.json')['sha256'] == lock['bundleDescriptorSha256'],
                'esteria-client-bundle-descriptor-differs')
        descriptor = verify(bundle, layout)
        os.replace(bundle, output)
    finally:
        shutil.rmtree(stage)
    return dict(scope='esteria-client-bundle-acquired', artifactId=lock['artifactId'], workflowRun=lock['workflowRun'],
                clientRevision=descriptor['clientRevision'], descriptorSha256=lock['bundleDescriptorSha256'],
                shaderTools=descriptor['shaderTools'])


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest='command', required=True)
    fetched = commands.add_parser('download'); fetched.add_argument('--output', type=Path, required=True)
    acquired = commands.add_parser('acquire'); acquired.add_argument('--output', type=Path, required=True)
    built = commands.add_parser('build')
    built.add_argument('--artifact', type=Path, required=True)
    built.add_argument('--client-source', type=Path, required=True)
    built.add_argument('--stock-shader-archive', type=Path)
    built.add_argument('--translator', type=Path, help='the acquired Esteria bundle whose shader translator the standard client uses')
    built.add_argument('--output', type=Path, required=True)
    checked = commands.add_parser('verify'); checked.add_argument('--bundle', type=Path, required=True)
    for command in (fetched, acquired, built, checked):
        command.add_argument('--layout', choices=sorted(LAYOUTS), default='esteria')
    args = parser.parse_args(); layout = LAYOUTS[args.layout]
    if args.command == 'download':
        print(json.dumps(download(args.output, layout), sort_keys=True))
    elif args.command == 'acquire':
        print(json.dumps(acquire(args.output, layout=layout), indent=1, sort_keys=True))
    elif args.command == 'build':
        if (args.stock_shader_archive is None) == layout.translator or (args.translator is None) != layout.translator:
            parser.error('--stock-shader-archive belongs to the esteria layout, --translator to the standard one')
        print(json.dumps(build(args.artifact, args.client_source.resolve(), args.stock_shader_archive, args.output, layout, args.translator),
                         indent=2, sort_keys=True))
    else:
        print(json.dumps(verify(args.bundle, layout), indent=2, sort_keys=True))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
