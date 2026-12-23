"""release_azerrothmulti.py check|readback: one signed AzeRRothMulti APK as a public GitHub release (owner decision, 2026-12-22).

check SIGNED --build-tools DIR --source-sha SHA --signing-run N --output DIR
    SIGNED is the folder azerrothmulti-signing.yml uploaded. The APK is the one its receipt names: package, version, the owner's
    certificate, not debuggable. There is a page about this version (release-notes/<versionCode>.md). The sources the page names
    can be read by anyone. Everything in the APK, archives inside it included, is searched for what must not become public by
    accident: private keys, access tokens, keystores and files in the game's formats. What is found passes only when anyone can
    already get it byte for byte from the kept dependency releases, the bundled server's repository or the pinned add-on.
    Writes notes.md and release.json.
readback RELEASE_JSON DOWNLOADED
    The file anyone gets from the release is that APK.

Publishing itself is azerrothmulti-release.yml's one step. Nothing here changes or removes a release.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import sys
import tarfile
import tempfile
import urllib.request
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import sign_android_apk as signing  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = 'Russianranger/esteria_android'
SECRETS = re.compile(rb'-----BEGIN (?:[A-Z]+ )*PRIVATE KEY-----|(?<![A-Za-z0-9])(?:gh[pousr]_[A-Za-z0-9]{36}|github_pat_[A-Za-z0-9_]{50}|'
                     rb'AKIA[0-9A-Z]{16}(?![A-Za-z0-9])|xox[abprs]-[A-Za-z0-9-]{24}|AIza[0-9A-Za-z_-]{35}|sk-ant-[A-Za-z0-9_-]{24})')
OVERLAP = 128  # longer than any of these
KEYSTORES = re.compile(r'\.(?:jks|keystore|p12|pfx|bks)$', re.I)
GAME_FILES = re.compile(r'\.(?:mpq|dbc|db2|blp|m2|mdx|wmo|adt|wdt|wdl|wdb)$', re.I)
# The third-party parts and the releases that keep their exact sources, as the locks of this package name them.
SOURCES = (('Wine and FEX', 'deps-wine-arm64-681b2e9-c0e13ed15a69'), ('Turnip', 'deps-wine-cohort-471ee42f-c0e13ed15a69'),
           ('Ubuntu, MySQL and Python for the servers', 'deps-server-arm64-b06de55-21a9e8020aac'),
           ('the stock server', 'deps-local-server-f35f04d-21ce4e1b-b7d9b72c'),
           ('display and sound', 'deps-guest-bridges-ae5534d-a91e2e7cf749'), ('shader tools', 'deps-shader-tools-c77db08-7937274c8379'))
require = signing.require


def kind(path: Path) -> str:
    """What an archive is by its first bytes; '' for anything else."""
    with path.open('rb') as stream:
        head = stream.read(512)
    if head.startswith(b'PK\x03\x04'):
        return 'zip'
    if head.startswith(b'\x28\xb5\x2f\xfd'):
        return 'zstd'
    if head.startswith((b'\x1f\x8b', b'\xfd7zXZ\x00', b'BZh')) or head[257:262] == b'ustar':
        return 'tar'
    return ''


class Search:
    """Every byte of a package and of what is packed in it: what was found where, and what each file is that holds a find."""

    def __init__(self):
        self.found: list[tuple[str, str]] = []; self.holders: dict[str, tuple[str, str]] = {}; self.files = self.bytes = 0

    def file(self, path: Path, name: str, depth: int = 0) -> None:
        self.files += 1; self.bytes += path.stat().st_size; before = len(self.found)
        if KEYSTORES.search(name):
            self.found.append(('keystore', name))
        if GAME_FILES.search(name):
            self.found.append(('game file', name))
        with path.open('rb') as stream:
            tail = b''
            while block := stream.read(4 << 20):
                self.found += [('secret', name)] * len(SECRETS.findall(tail + block))
                tail = block[-OVERLAP:]
        packed = kind(path)
        if packed and depth < 4:
            require(packed != 'zstd', f'cannot-look-into {name}')
            self.archive(path, packed, name, depth)
        if len(self.found) > before:
            data = path.read_bytes()
            self.holders[name] = (hashlib.sha256(data).hexdigest(), hashlib.sha1(b'blob %d\0' % len(data) + data).hexdigest())

    def archive(self, path: Path, packed: str, name: str, depth: int) -> None:
        def member(stream, inner):
            with tempfile.NamedTemporaryFile(dir=path.parent) as part:
                shutil.copyfileobj(stream, part, 1 << 20); part.flush()
                self.file(Path(part.name), f'{name}!{inner}', depth + 1)

        if packed == 'zip':
            with zipfile.ZipFile(path) as archive:
                for entry in archive.infolist():
                    if not entry.is_dir():
                        with archive.open(entry) as stream:
                            member(stream, entry.filename)
            return
        try:
            with tarfile.open(path, 'r:*') as archive:
                for entry in archive:
                    if entry.isfile():
                        member(archive.extractfile(entry), entry.name)
        except tarfile.ReadError:
            import bz2, gzip, lzma  # noqa: E401  one compressed file, not an archive
            with path.open('rb') as stream:
                head = stream.read(6)
            with (gzip if head[:2] == b'\x1f\x8b' else bz2 if head[:3] == b'BZh' else lzma).open(path) as stream:
                member(stream, 'content')


class Public:
    """What anyone can already get, by its SHA-256, and the folder of the bundled server's content that its public repository has."""
    SERVER = 'assets/profiles/esteria-custom/server-content.archive'

    def __init__(self, repository: str = '', commit: str = ''):
        self.files: dict[str, str] = {}; self.repository, self.commit, self.folders = repository, commit, {}

    def release(self, tag: str, assets: list[dict]) -> None:
        for asset in assets:
            if (asset.get('digest') or '').startswith('sha256:'):
                self.files[asset['digest'][7:]] = tag

    def add_on(self, archive: Path, name: str) -> None:
        with zipfile.ZipFile(archive) as opened:
            for entry in opened.infolist():
                if not entry.is_dir():
                    self.files[hashlib.sha256(opened.read(entry)).hexdigest()] = name

    def in_repository(self, path: str, blob: str) -> bool:
        folder, _, name = path.rpartition('/')
        if folder not in self.folders:
            self.folders[folder] = {entry['name']: entry['sha'] for entry in anyone(f'https://api.github.com/repos/{self.repository}/contents/{folder}?ref={self.commit}')}
        return self.folders[folder].get(name) == blob

    def where(self, name: str, holders: dict[str, tuple[str, str]]) -> str:
        """Where anyone can get the file of this name, or one it is packed in; '' when nowhere."""
        parts = name.split('!')
        for end in range(2, len(parts) + 1):
            sha256, blob = holders['!'.join(parts[:end])]
            if sha256 in self.files:
                return self.files[sha256]
            if parts[1] == self.SERVER and end == 3 and self.in_repository(parts[2], blob):
                return f'{self.repository} at {self.commit[:12]}'
        return ''


def anyone(url: str):
    """What GitHub says to anyone. The job's token (GH_TOKEN) only lifts the limit for machines that share an address: it has
    no rights outside this repository, so what it can read elsewhere is public, and here check() asks for what is not a draft."""
    headers = {'Accept': 'application/vnd.github+json', 'User-Agent': 'azerrothmulti-release'}
    if os.environ.get('GH_TOKEN'):
        headers['Authorization'] = 'Bearer ' + os.environ['GH_TOKEN']
    request = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.load(response)


def built_from() -> list[tuple[str, str, str]]:
    """The client and server builds the package carries: what, repository, commit."""
    lock = lambda name: json.loads((ROOT / 'profiles' / name).read_text())
    own, standard, server = lock('esteria/client-provider.lock.json'), lock('standard-client/client-provider.lock.json'), lock('esteria/bundle.lock.json')
    return [('Esteria client', own['repository'], own['sourceRevision']), ('standard client', standard['repository'], standard['sourceRevision']),
            ('Esteria server', 'Russianranger/EsteriaWoW', server['serverRevision'])]


def tag_of(version: int) -> str:
    return f'azerrothmulti-v{version}'


def notes(signed: dict, name: str, source: str, news: str) -> str:
    page = f'https://github.com/{REPOSITORY}'
    builds = '\n'.join(f'- {what}: [{repository.split("/")[1]}](https://github.com/{repository}/tree/{commit}) at `{commit[:12]}`' for what, repository, commit in built_from())
    parts = ', '.join(f'[{what}]({page}/releases/tag/{tag})' for what, tag in SOURCES)
    wine = json.loads((ROOT / 'runtime/runtime-sources.lock.json').read_text())['packages']['wine-arm64']['archive']
    return f'''**[Download {name}]({page}/releases/download/{tag_of(signed['versionCode'])}/{name})** ({round(signed['apkBytes'] / 1e6)} MB)

AzeRRothMulti runs a World of Warcraft 3.3.5a server and client together on one ARM64 Android handheld. You play offline. This is a test build, made for the AYN Thor.

**Install:** open the file on the device. It installs over an older AzeRRothMulti and keeps its data, and beside the Esteria apps. Android 8 or newer.

**You need** your own 3.3.5a client folder. The game is not included, only the Esteria server's data tables as its repository has them. The first setup downloads Wine once ({round(wine['bytes'] / 1e6)} MB).

{news.strip()}

## What this file is

- Version {signed['versionName']} (versionCode {signed['versionCode']}), {signed['apkBytes']:,} bytes
- APK SHA-256 `{signed['apkSha256']}`
- Signed with the certificate `{signed['certificateSha256']}`

## Sources

- The app: [this repository at `{source[:12]}`]({page}/tree/{source}), GPL-3.0
{builds}
- Third-party parts with their sources: {parts}, [DXVK 1.10.3](https://github.com/doitsujin/dxvk/tree/v1.10.3). The lock files in this repository pin everything else the build fetched.

The licenses of the third-party parts are inside the app package as well. This is a fan project and has nothing to do with Blizzard Entertainment.
'''


def check(args) -> None:
    receipt = json.loads((args.signed / 'signing-receipt.json').read_text())
    signed = receipt['signedApk']
    require(re.fullmatch('[0-9a-f]{40}', args.source_sha) and re.fullmatch(r'\d+', args.signing_run), 'source-identity')
    require(receipt['persistentSigningIdentityVerified'] is True and receipt['qualificationOnly'] is False and signed['packageId'] == signing.APP_PACKAGE,
            'not-the-signed-app')
    name = f'{signing.APP_IDENTITY["apkBaseName"]}-v{signed["versionCode"]}-arm64.apk'
    apk = args.signed / name
    lock = signing.load_lock(ROOT / signing.APP_IDENTITY['signingLock'])
    require(signing.verify(apk, signing.sdk_tools(args.build_tools), lock, signed['versionCode']) == signed, 'apk-differs-from-its-receipt')
    news = ROOT / 'release-notes' / f'{signed["versionCode"]}.md'
    require(news.is_file(), f'no-page-about-version-{signed["versionCode"]}')
    require(anyone(f'https://api.github.com/repos/{REPOSITORY}')['private'] is False, 'repository-not-public')
    public = Public(*built_from()[-1][1:])
    for what, repository, commit in built_from():
        seen = anyone(f'https://api.github.com/repos/{repository}/commits/{commit}')
        require(seen['sha'] == commit, f'source-not-public {what}'); print(f'public source: {what} {repository} {commit[:12]}')
    for what, tag in SOURCES:
        kept = anyone(f'https://api.github.com/repos/{REPOSITORY}/releases/tags/{tag}')
        require(not kept['draft'] and kept['assets'], f'sources-not-public {what}'); public.release(tag, kept['assets']); print(f'public sources: {what} {tag}, {len(kept["assets"])} files')

    with zipfile.ZipFile(apk) as archive:
        sizes: dict[str, int] = {}
        for entry in archive.infolist():
            top = '/'.join(entry.filename.split('/')[:3 if entry.filename.startswith('assets/') else 1])
            sizes[top] = sizes.get(top, 0) + entry.compress_size
        for top, size in sorted(sizes.items(), key=lambda row: -row[1])[:60]:
            print(f'in the package: {size:>12,} {top}')
    search = Search(); groups: dict[tuple[str, str, str], list[str]] = {}
    with tempfile.TemporaryDirectory(dir=args.output.parent) as space:
        pinned = json.loads((ROOT / 'profiles/esteria/controller-addons.lock.json').read_text())['consolePort']; add_on = Path(space) / 'add-on.zip'
        with urllib.request.urlopen(pinned['url'], timeout=120) as response, add_on.open('wb') as out:
            shutil.copyfileobj(response, out)
        require(signing.digest(add_on) == pinned['sha256'], 'add-on-differs-from-its-pin'); public.add_on(add_on, f'{pinned["repository"]} {pinned["tag"]}')
        copy = Path(space) / name; shutil.copyfile(apk, copy); search.file(copy, name)
    for what, place in search.found:
        outer = '!'.join(place.split('!')[1:3 if place.count('!') > 2 else 2]) or place
        groups.setdefault((public.where(place, search.holders), what, outer), []).append(place)
    print(f'searched {search.files:,} files, {search.bytes:,} bytes')
    for (where, what, outer), places in sorted(groups.items()):
        print(f'{"already public in " + where if where else "NOT PUBLIC YET"}: {len(places)} x {what} in {outer}: ' + ', '.join(sorted({place.rsplit("/", 1)[-1] for place in places})[:6]))
    found = [places for (where, _, _), places in groups.items() if not where]
    require(not found, 'the-package-holds-what-must-not-be-public')

    args.output.mkdir(parents=True, exist_ok=True)
    (args.output / 'notes.md').write_text(notes(signed, name, args.source_sha, news.read_text()), encoding='utf-8')
    release = {'tag': tag_of(signed['versionCode']), 'title': f'AzeRRothMulti v{signed["versionCode"]}', 'source': args.source_sha, 'file': name,
               'sha256': signed['apkSha256'], 'bytes': signed['apkBytes'], 'versionCode': signed['versionCode'], 'signingRun': int(args.signing_run)}
    (args.output / 'release.json').write_text(json.dumps(release, indent=2) + '\n'); print(json.dumps(release))


def readback(args) -> None:
    release = json.loads(args.release.read_text())
    require(args.downloaded.stat().st_size == release['bytes'] and signing.digest(args.downloaded) == release['sha256'], 'the-public-file-differs')
    print(f'the public file is {release["file"]}, {release["bytes"]:,} bytes, SHA-256 {release["sha256"]}')


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0]); actions = parser.add_subparsers(dest='action', required=True)
    first = actions.add_parser('check'); first.add_argument('signed', type=Path); first.add_argument('--build-tools', type=Path, required=True)
    first.add_argument('--source-sha', required=True); first.add_argument('--signing-run', required=True); first.add_argument('--output', type=Path, required=True)
    second = actions.add_parser('readback'); second.add_argument('release', type=Path); second.add_argument('downloaded', type=Path)
    args = parser.parse_args(argv)
    check(args) if args.action == 'check' else readback(args)
    return 0


if __name__ == '__main__':
    sys.exit(main())
