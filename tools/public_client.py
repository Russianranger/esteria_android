#!/usr/bin/env python3
"""The public ChromieCraft 3.3.5a client, for one CI run: every file of the archive, verified.

The archive's own torrent (its digest is pinned in tools/qualify_stock_shader_corpus.py, whose reader
this uses) fixes every 2 MiB piece of the 17.7 GB ZIP. Members are read by range, checked piece by piece
and unpacked in parallel; the ZIP itself is never stored. CI runners only: nothing of the client is
kept, cached or published.
"""
from __future__ import annotations

import argparse
import concurrent.futures
import io
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import sys
import threading
import time
import urllib.request
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tools import qualify_stock_shader_corpus as corpus  # noqa: E402

# Where the project publishes the archive (chromiecraft.com/en/downloads); it has moved before. The bytes are
# held to the pinned torrent wherever they come from.
SOURCES = ('https://btground.dedyn.io/chmi/ChromieCraft_3.3.5a.zip', corpus.URL)
SKIPPED = re.compile(r'(^|/)(WTF|Cache|Logs|Errors|Screenshots|Interface/AddOns)/|\.(url|html?|pdf|avi)$', re.I)


def locate() -> None:
    """Point the shared range reader at the first source that serves the archive by range."""
    for source in SOURCES:
        try:
            request = urllib.request.Request(source, headers={'Range': 'bytes=0-0', 'Accept-Encoding': 'identity'})
            with urllib.request.urlopen(request, timeout=60) as response:
                length, tag = response.headers.get('Content-Range'), response.headers.get('ETag')
                print(json.dumps(dict(source=source, status=response.status, range=length, tag=tag)), flush=True)
                if response.status == 206 and length == f'bytes 0-0/{corpus.TOTAL}' and tag:
                    corpus.URL, corpus.ETAG = response.geturl(), tag
                    return
        except OSError as error:
            print(json.dumps(dict(source=source, error=str(error))), flush=True)
    raise SystemExit('no source serves the public client archive now')


class Archive(io.RawIOBase):
    """A seekable view of the remote ZIP that only ever returns verified bytes."""

    def __init__(self, hashes: bytes, deadline: float, window: int = 16 * corpus.PIECE):
        self.hashes, self.deadline, self.window, self.position = hashes, deadline, window, 0
        self.block, self.start = b'', 0

    def readable(self): return True
    def seekable(self): return True
    def tell(self): return self.position

    def seek(self, offset, whence=0):
        self.position = offset + (0 if whence == 0 else self.position if whence == 1 else corpus.TOTAL)
        return self.position

    def readinto(self, target):
        if self.position >= corpus.TOTAL: return 0
        if not self.start <= self.position < self.start + len(self.block):
            # Small reads (headers, the directory) fetch one piece; a member read in sequence fetches a window.
            sequential = self.position == self.start + len(self.block) and self.block
            size = self.window if sequential else corpus.PIECE
            self.start = self.position
            size = min(size, corpus.TOTAL - self.start)
            self.block = b''.join(bytes(part) for part in corpus.verified_slices(
                self.start, size, self.hashes, lambda first, end: corpus.range_bytes(first, end, self.deadline)))
        offset = self.position - self.start
        count = min(len(target), len(self.block) - offset)
        target[:count] = self.block[offset:offset + count]; self.position += count
        return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True); parser.add_argument('--workers', type=int, default=8)
    parser.add_argument('--minutes', type=float, default=80)
    args = parser.parse_args()
    deadline = time.monotonic() + args.minutes * 60
    locate()
    hashes = corpus.torrent_pieces(); local = threading.local()

    def archive():
        if not hasattr(local, 'archive'):
            local.archive = zipfile.ZipFile(io.BufferedReader(Archive(hashes, deadline), 1 << 20))
        return local.archive
    members = []
    for info in archive().infolist():
        path = PurePosixPath(info.filename)
        if info.is_dir() or not info.filename.startswith(corpus.PREFIX): continue
        name = info.filename[len(corpus.PREFIX):]
        if '..' in path.parts or path.is_absolute(): raise SystemExit('unsafe member')
        if not SKIPPED.search(name): members.append((info.filename, name, info.file_size))
    total = sum(size for _, _, size in members)
    print(json.dumps(dict(files=len(members), bytes=total, root=sorted({name for _, name, _ in members if '/' not in name}))), flush=True)
    done, lock, began = [0, 0], threading.Lock(), time.monotonic()

    def unpack(row):
        member, name, size = row; target = args.output / name
        target.parent.mkdir(parents=True, exist_ok=True)
        with archive().open(member) as incoming, target.open('xb') as outgoing:  # zipfile checks size and CRC
            shutil.copyfileobj(incoming, outgoing, 4 << 20)
        with lock:
            done[0] += 1; done[1] += size
            if size > 100 << 20: print(f'{name}: {size >> 20} MiB; {done[1] >> 20} of {total >> 20} MiB after {time.monotonic() - began:.0f} s', flush=True)
    with concurrent.futures.ThreadPoolExecutor(args.workers) as pool:
        for result in pool.map(unpack, sorted(members, key=lambda row: -row[2])): pass
    print(json.dumps(dict(unpacked=done[0], bytes=done[1], seconds=round(time.monotonic() - began))))


if __name__ == '__main__':
    main()
