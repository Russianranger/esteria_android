#!/usr/bin/env python3
"""The public ChromieCraft 3.3.5a client, for one CI run, by the project's own torrent.

The project offers a clean 3.3.5a client as a torrent (chromiecraft.com/en/downloads); its web host refuses CI
machines. The torrent file's digest is pinned (tools/qualify_stock_shader_corpus.py), so every 2 MiB piece of the
17.7 GB archive is fixed before the first byte arrives, and aria2 refuses a piece that differs. This machine passes
nothing on to others (one byte a second is the program's lowest limit). CI runners only, and only on the owner's word:
nothing of the client is kept, cached or published. The archive goes once it is unpacked, the files with the machine.

  --check   nothing of the client: whether the torrent file, its trackers and other peers answer from this machine
"""
from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import json
from pathlib import Path, PurePosixPath
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
from urllib.parse import quote, urlsplit
import urllib.request
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import qualify_stock_shader_corpus as corpus  # noqa: E402

NAME = 'ChromieCraft_3.3.5a.zip'
# The magnet link on the project's own downloads page, read on 2026-12-21; the pinned torrent file must describe the same.
PUBLISHED = '2ba2833baf733ce0a16040d43ed09491f2bf2ab2'
TRACKERS = ('udp://tracker.openbittorrent.com:80/announce', 'http://tracker.opentrackr.org:1337/announce', 'udp://tracker.uw0.xyz:6969/announce',
            'udp://tracker.zerobytes.xyz:1337/announce')
# Large public trackers, for the peers the project's own no longer know.
MORE_TRACKERS = ('udp://tracker.opentrackr.org:1337/announce', 'udp://open.stealth.si:80/announce', 'udp://tracker.torrent.eu.org:451/announce',
                 'udp://exodus.desync.com:6969/announce', 'udp://explodie.org:6969/announce', 'udp://open.demonii.com:1337/announce')


def say(**fields):
    print(json.dumps(fields, sort_keys=True), flush=True)


def decode(raw: bytes, at: int = 0):
    """One bencoded value and where it ends; a dictionary's own values also with the bytes they stand in (key + '.raw')."""
    kind = raw[at:at + 1]
    if kind == b'i':
        end = raw.index(b'e', at); return int(raw[at + 1:end]), end + 1
    if kind == b'l':
        found, at = [], at + 1
        while raw[at:at + 1] != b'e':
            value, at = decode(raw, at); found.append(value)
        return found, at + 1
    if kind == b'd':
        table, at = {}, at + 1
        while raw[at:at + 1] != b'e':
            key, at = decode(raw, at); began = at
            value, at = decode(raw, at); table[key.decode('latin-1')] = value; table[key.decode('latin-1') + '.raw'] = raw[began:at]
        return table, at + 1
    colon = raw.index(b':', at); end = colon + 1 + int(raw[at:colon])
    if end > len(raw): raise ValueError('a torrent that ends early')
    return raw[colon + 1:end], end


def encode(value) -> bytes:
    if isinstance(value, int): return b'i%de' % value
    if isinstance(value, bytes): return b'%d:' % len(value) + value
    if isinstance(value, str): return encode(value.encode())
    return b'l' + b''.join(map(encode, value)) + b'e'


class Torrent:
    """The pinned torrent file: what the archive is, piece by piece, and who may know its peers."""

    def __init__(self, raw: bytes):
        document, _ = decode(raw)
        info = document['info']; self.info = document['info.raw']
        self.identity = hashlib.sha1(self.info).hexdigest()
        listed = [document.get('announce', b'')] + [each for tier in document.get('announce-list', []) for each in tier]
        self.trackers = list(dict.fromkeys(filter(None, [each.decode('ascii', 'replace') for each in listed] + [*TRACKERS, *MORE_TRACKERS])))
        seeds = document.get('url-list', [])
        self.web_seeds = [each.decode('ascii', 'replace') for each in (seeds if isinstance(seeds, list) else [seeds])]
        self.name, self.length, self.pieces = info['name'].decode(), info['length'], len(info['pieces']) // 20
        corpus.require(self.name == NAME and self.length == corpus.TOTAL and info['piece length'] == corpus.PIECE, 'the torrent describes another file')

    def plain(self) -> bytes:
        """The same torrent with these trackers and without web hosts, which refuse this machine anyway."""
        return (b'd' + encode('announce') + encode(self.trackers[0]) + encode('announce-list') + encode([[each] for each in self.trackers]) +
                encode('info') + self.info + b'e')


def torrent() -> Torrent:
    with urllib.request.urlopen(corpus.TORRENT, timeout=60) as response:
        raw = response.read(1 << 20)
    corpus.checked_torrent_pieces(raw)
    return Torrent(raw)


def scrape(tracker: str, identity: str, timeout: float = 6) -> dict:
    """What a tracker knows about the swarm (BEP 15): how many hold the whole archive, how many are still loading it."""
    address = urlsplit(tracker)
    if address.scheme != 'udp': return dict(tracker=tracker, answer='not asked')
    number = secrets.randbits(31)
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as link:
            link.settimeout(timeout); link.connect((address.hostname, address.port))
            link.send(struct.pack('>QII', 0x41727101980, 0, number)); action, same, connection = struct.unpack('>IIQ', link.recv(2048)[:16])
            if (action, same) != (0, number): raise ValueError('another answer')
            link.send(struct.pack('>QII', connection, 2, number) + bytes.fromhex(identity)); answer = link.recv(2048)
            action, same = struct.unpack('>II', answer[:8])
            if (action, same) != (2, number): raise ValueError(answer[8:80].decode('ascii', 'replace'))
            seeds, completed, loading = struct.unpack('>III', answer[8:20])
            return dict(tracker=tracker, seeds=seeds, completed=completed, loading=loading)
    except (OSError, ValueError, struct.error) as error:
        return dict(tracker=tracker, answer=f'{type(error).__name__}: {error}'[:120])


COMMON = ['aria2c', '--no-conf=true', '--max-upload-limit=1', '--max-overall-upload-limit=1', '--seed-time=0', '--bt-enable-lpd=false', '--enable-dht=true',
          '--enable-dht6=false', '--enable-peer-exchange=true', '--dht-entry-point=router.bittorrent.com:6881', '--listen-port=6881-6999',
          '--dht-listen-port=6881-6999', '--bt-max-peers=250', '--bt-request-peer-speed-limit=400M', '--bt-tracker-connect-timeout=15', '--bt-tracker-timeout=20',
          '--summary-interval=30', '--show-console-readout=false', '--console-log-level=warn', '--enable-color=false']


def check(work: Path) -> None:
    """Without the client: the torrent's description comes from other peers, so one that sends it can be reached from here."""
    identities = [PUBLISHED]
    try:
        known = torrent(); identities = list(dict.fromkeys([known.identity, PUBLISHED]))
        say(torrentFile='as pinned', identity=known.identity, sameAsPublished=known.identity == PUBLISHED, pieces=known.pieces, trackers=known.trackers,
            webSeeds=known.web_seeds)
        trackers = known.trackers
    except (OSError, corpus.Invalid, ValueError, KeyError) as error:
        say(torrentFile=f'{type(error).__name__}: {error}'); trackers = [*TRACKERS, *MORE_TRACKERS]
    for identity in identities:
        for row in map(lambda each: scrape(each, identity), trackers): say(identity=identity[:12], **row)
        magnet = f'magnet:?xt=urn:btih:{identity}&dn={NAME}' + ''.join('&tr=' + quote(each, safe='') for each in trackers)
        folder = work / identity; folder.mkdir(parents=True, exist_ok=True); began = time.monotonic()
        code = subprocess.run([*COMMON, '--bt-metadata-only=true', '--bt-save-metadata=true', '--stop=240', f'--dir={folder}', f'--dht-file-path={folder}/dht.dat',
                               magnet], stdout=sys.stdout, stderr=subprocess.STDOUT).returncode
        found = folder / f'{identity}.torrent'
        said = dict(peersAnswered=found.is_file(), seconds=round(time.monotonic() - began), exitCode=code)
        if found.is_file():
            info, _ = decode(found.read_bytes()); said |= dict(sameArchive=info['info']['length'] == corpus.TOTAL)
        say(identity=identity[:12], **said)


def download(folder: Path, minutes: float) -> Path:
    try:
        known = torrent(); source = folder / 'client.torrent'; source.write_bytes(known.plain()); identity = known.identity
    except (OSError, corpus.Invalid, ValueError, KeyError) as error:
        # The mirror may be away or changed; the project's magnet link names the torrent by its hash.
        say(torrentFile=f'{type(error).__name__}: {error}'); identity = PUBLISHED
        source = f'magnet:?xt=urn:btih:{identity}&dn={NAME}' + ''.join('&tr=' + quote(each, safe='') for each in [*TRACKERS, *MORE_TRACKERS])
    say(downloading=identity, bytes=corpus.TOTAL)
    began = time.monotonic()
    code = subprocess.run([*COMMON, '--file-allocation=none', '--disk-cache=256M', '--bt-stop-timeout=1800', f'--stop={round(minutes * 60)}', f'--dir={folder}',
                           f'--dht-file-path={folder}/dht.dat', '--follow-torrent=mem', str(source)], stdout=sys.stdout, stderr=subprocess.STDOUT).returncode
    archive, seconds = folder / NAME, round(time.monotonic() - began)
    size = archive.stat().st_blocks * 512 if archive.is_file() else 0
    corpus.require(code == 0 and archive.is_file() and archive.stat().st_size == corpus.TOTAL and not (folder / (NAME + '.aria2')).exists(),
                   f'the client did not arrive: aria2 ended with {code} after {seconds} s and {size >> 20} MiB')
    say(downloaded=corpus.TOTAL, seconds=seconds, megabytesPerSecond=round(corpus.TOTAL / 1e6 / max(1, seconds), 1))
    return archive


def unpack(source: Path, output: Path, workers: int) -> None:
    """The client folder as a player has it; zipfile checks every file's size and CRC."""
    local, began = threading.local(), time.monotonic()

    def archive():
        if not hasattr(local, 'archive'): local.archive = zipfile.ZipFile(source)
        return local.archive
    members = []
    for info in archive().infolist():
        path = PurePosixPath(info.filename)
        if info.is_dir() or not info.filename.startswith(corpus.PREFIX): continue
        corpus.require('..' not in path.parts and not path.is_absolute() and '\\' not in info.filename, 'unsafe member')
        members.append((info.filename, info.filename[len(corpus.PREFIX):], info.file_size))
    say(files=len(members), bytes=sum(size for *_, size in members), root=sorted({name.split('/')[0] for _, name, _ in members}))

    def one(row):
        member, name, _ = row; target = output / name; target.parent.mkdir(parents=True, exist_ok=True)
        with archive().open(member) as incoming, target.open('xb') as outgoing: shutil.copyfileobj(incoming, outgoing, 4 << 20)
    with concurrent.futures.ThreadPoolExecutor(workers) as pool:
        for _ in pool.map(one, sorted(members, key=lambda row: -row[2])): pass
    program = next((output / name for _, name, _ in members if name.lower() == 'wow.exe'), None)
    corpus.require(program is not None, 'the archive has no Wow.exe')
    raw = program.read_bytes(); header = int.from_bytes(raw[60:64], 'little')
    say(unpacked=len(members), seconds=round(time.monotonic() - began), program=dict(
        bytes=len(raw), md5=hashlib.md5(raw).hexdigest(), sha256=hashlib.sha256(raw).hexdigest(), above2GiB=bool(int.from_bytes(raw[header + 22:header + 24], 'little') & 0x20)))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--output', type=Path, required=True); parser.add_argument('--workers', type=int, default=4)
    parser.add_argument('--minutes', type=float, default=180); parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    folder = args.output.with_name(args.output.name + '-archive'); folder.mkdir(parents=True, exist_ok=True)
    try:
        if args.check: check(folder); return 0
        archive = download(folder, args.minutes)
        unpack(archive, args.output, args.workers)
        return 0
    except (corpus.Invalid, OSError, zipfile.BadZipFile, ValueError, KeyError) as error:
        say(failed=f'{type(error).__name__}: {error}'[:600]); return 1
    finally:
        shutil.rmtree(folder, ignore_errors=True)


if __name__ == '__main__':
    raise SystemExit(main())
