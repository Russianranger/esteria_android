#!/usr/bin/env python3
"""Reads the source archives in the app's vault: ZIP or tar.gz, as GitHub makes them or packed elsewhere.

An archive is other people's data. Names are checked before anything uses them, links are only
described, sizes are bounded while reading, and nothing is unpacked here: callers pick the members
they need, in the archive's own order, and read each while it is current.
"""
from __future__ import annotations

import datetime
from pathlib import Path, PurePosixPath
import re
import stat
import struct
import tarfile
import zipfile
import zlib

MAX_MEMBERS, MAX_MEMBER_BYTES, MAX_NAME, MAX_LINK = 400_000, 4 << 30, 1024, 4096
REVISION = re.compile(r'[0-9a-f]{40}')


class Invalid(ValueError):
    pass


def require(condition, reason):
    if not condition:
        raise Invalid('the stored source ' + reason)


def checked_name(name: str) -> str:
    while name.startswith('./'):
        name = name[2:]
    parts = PurePosixPath(name).parts
    require(name and not name.startswith('/') and '..' not in parts and '\\' not in name and len(name) <= MAX_NAME
            and name.isprintable(), 'has an unsafe file name')
    return '/'.join(parts)


class Member:
    """One file or link of an archive, with its name below the archive's single top folder."""

    def __init__(self, name: str, size: int, link: str | None, executable: bool, stream):
        self.name, self.size, self.link, self.executable, self._stream = name, size, link, executable, stream

    def open(self):
        return self._stream()

    def read(self) -> bytes:
        with self.open() as stream:
            data = stream.read(self.size + 1)
        require(len(data) == self.size, f'has a member of another size than it says: {self.name}')
        return data


def blocks(stream, packed: bool):
    """A member's bytes in bounded blocks; of a gzip file, what it holds (the stream may not seek)."""
    if not packed:
        while block := stream.read(1 << 20):
            yield block
        return
    worker, begun = zlib.decompressobj(31), False
    while block := stream.read(1 << 18):
        while block:
            begun = True
            data = worker.decompress(block, 1 << 20)
            if data:
                yield data
            if worker.eof:
                block, worker, begun = worker.unused_data.lstrip(b'\0'), zlib.decompressobj(31), False
            else:
                block = worker.unconsumed_tail
                if not block and len(data) == 1 << 20:
                    if data := worker.decompress(b'', 1 << 20):
                        yield data
    require(not begun, 'holds a packed file that is cut short')


def _zip_time(member: zipfile.ZipInfo) -> int | None:
    """The time in the extended timestamp field git writes (UTC); the plain DOS time has no zone."""
    extra = member.extra
    while len(extra) >= 4:
        kind, size = struct.unpack_from('<HH', extra)
        if kind == 0x5455 and size >= 5 and len(extra) >= 4 + size and extra[4] & 1:
            return struct.unpack_from('<i', extra, 5)[0]
        extra = extra[4 + size:]
    return None


class SourceArchive:
    """One archive: the commit it records, when its files were committed, and its members."""

    def __init__(self, path: Path):
        self.path = Path(path)
        with self.path.open('rb') as stream:
            magic = stream.read(4)
        self.zip = magic[:2] == b'PK'
        require(self.zip or magic[:2] == b'\x1f\x8b', 'is neither a ZIP nor a .tar.gz')
        self.commit, self.time = None, None
        names, layout = [], False
        for name, folder in self._scan():
            require(len(names) < MAX_MEMBERS, 'holds too many files')
            names.append((name.split('/', 1)[0], '/' in name or folder))
            layout = layout or name == 'CMakeLists.txt'
        tops = {top for top, _below in names}
        # GitHub puts everything below one folder; an archive packed at the source's own top has none.
        self.top = tops.pop() if len(tops) == 1 and not layout and all(below for _top, below in names) else ''

    def _note(self, comment, times) -> None:
        comment = (comment or '').strip()
        if REVISION.fullmatch(comment):
            self.commit = comment
        times = [time for time in times if time is not None and 0 < time < 1 << 33]
        if times:
            self.time = max(times)

    def _scan(self):
        if self.zip:
            with zipfile.ZipFile(self.path) as archive:
                members = archive.infolist()
                self._note(archive.comment.decode('ascii', 'replace'), (_zip_time(member) for member in members[:2000]))
                for member in members:
                    yield checked_name(member.filename), member.is_dir()
            return
        times = []
        with tarfile.open(self.path, 'r|gz') as archive:
            for member in archive:
                if len(times) < 2000:
                    times.append(int(member.mtime))
                archive.members.clear()
                yield checked_name(member.name), member.isdir()
            self._note(archive.pax_headers.get('comment'), times)

    def date(self) -> str:
        """The commit's time as git prints it (%ci), in UTC."""
        moment = datetime.datetime.fromtimestamp(self.time or 0, datetime.timezone.utc)
        return moment.strftime('%Y-%m-%d %H:%M:%S +0000')

    def _below(self, name: str) -> str:
        if not self.top:
            return name
        return name[len(self.top) + 1:]

    def members(self):
        """Every file and symbolic link in the archive's order; anything but files, folders and links is refused."""
        seen = set()
        for member in self._zip_members() if self.zip else self._tar_members():
            require(member.name not in seen, f'lists {member.name} twice')
            seen.add(member.name)
            require(member.size <= MAX_MEMBER_BYTES, f'holds a file that is too large: {member.name}')
            yield member

    def _zip_members(self):
        with zipfile.ZipFile(self.path) as archive:
            for item in archive.infolist():
                name = self._below(checked_name(item.filename))
                if item.is_dir() or not name:
                    continue
                mode = item.external_attr >> 16
                kind = stat.S_IFMT(mode)
                require(kind in (0, stat.S_IFREG, stat.S_IFLNK), 'holds something other than files')
                if kind == stat.S_IFLNK:
                    require(item.file_size <= MAX_LINK, 'has a link that is too long')
                    yield Member(name, 0, archive.read(item).decode('utf-8', 'strict'), False, None)
                else:
                    yield Member(name, item.file_size, None, bool(mode & 0o111), lambda item=item: archive.open(item))

    def _tar_members(self):
        with tarfile.open(self.path, 'r|gz') as archive:
            for item in archive:
                archive.members.clear()
                name = self._below(checked_name(item.name))
                if item.isdir() or not name:
                    continue
                require(item.isreg() or item.issym(), 'holds something other than files')
                if item.issym():
                    require(len(item.linkname) <= MAX_LINK, 'has a link that is too long')
                    yield Member(name, 0, item.linkname, False, None)
                else:
                    yield Member(name, item.size, None, bool(item.mode & 0o111), lambda item=item: archive.extractfile(item))
