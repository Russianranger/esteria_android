#!/usr/bin/env python3
"""A scripted build-12340 player: the smallest client that proves a server can be played on.

It logs in through the authserver, enters the world with an own character (creating it once), asks
the server who it is and what a creature is called, walks a few steps, logs out properly and closes.
Every step waits for the server's own answer; nothing is assumed. It knows only the parts of the
3.3.5a protocol these steps need, and none of any server's custom packets.

This is a test client for servers the caller owns on this machine: it connects to 127.0.0.1 only.
"""
from __future__ import annotations

import collections
import hashlib
import hmac
import math
import re
import secrets
import socket
import struct
import time
import zlib

if __package__:
    from . import auth_protocol as auth
else:
    import auth_protocol as auth

BUILD = 12340
SMSG_AUTH_CHALLENGE, CMSG_AUTH_SESSION, SMSG_AUTH_RESPONSE = 0x1EC, 0x1ED, 0x1EE
CMSG_CHAR_CREATE, CMSG_CHAR_ENUM, SMSG_CHAR_CREATE, SMSG_CHAR_ENUM = 0x036, 0x037, 0x03A, 0x03B
CMSG_PLAYER_LOGIN, SMSG_CHARACTER_LOGIN_FAILED, SMSG_LOGIN_VERIFY_WORLD = 0x03D, 0x041, 0x236
CMSG_LOGOUT_REQUEST, SMSG_LOGOUT_RESPONSE, SMSG_LOGOUT_COMPLETE = 0x04B, 0x04C, 0x04D
CMSG_CREATURE_QUERY, SMSG_CREATURE_QUERY_RESPONSE = 0x060, 0x061
CMSG_MESSAGECHAT, SMSG_MESSAGECHAT = 0x095, 0x096
SMSG_UPDATE_OBJECT, SMSG_COMPRESSED_UPDATE_OBJECT = 0x0A9, 0x1F6
MSG_MOVE_START_FORWARD, MSG_MOVE_STOP, MSG_MOVE_HEARTBEAT = 0x0B5, 0x0B7, 0x0EE
CMSG_SET_ACTIVE_MOVER, SMSG_TIME_SYNC_REQ, CMSG_TIME_SYNC_RESP = 0x26A, 0x390, 0x391
AUTH_OK, CHAR_CREATE_SUCCESS, MOVEMENT_FORWARD = 0x0C, 0x2F, 0x1
RUN_SPEED = 7.0
SERVER_KEY = bytes.fromhex('cc98ae04e897eaca12ddc09342915357')
CLIENT_KEY = bytes.fromhex('c2b3723cc6aed9b5343c53ee2f4367ce')
MAX_PACKET = 4 << 20


class RobotError(RuntimeError):
    pass


def require(condition, reason):
    if not condition:
        raise RobotError(reason)


class Rc4:
    """The packet header cipher (1024 bytes dropped); headers are a few bytes, so plain Python is enough."""

    def __init__(self, key: bytes):
        state, j = list(range(256)), 0
        for i in range(256):
            j = (j + state[i] + key[i % len(key)]) & 255
            state[i], state[j] = state[j], state[i]
        self.state, self.i, self.j = state, 0, 0
        self.crypt(bytes(1024))

    def crypt(self, data: bytes) -> bytes:
        state, i, j, out = self.state, self.i, self.j, bytearray()
        for value in data:
            i = (i + 1) & 255
            j = (j + state[i]) & 255
            state[i], state[j] = state[j], state[i]
            out.append(value ^ state[(state[i] + state[j]) & 255])
        self.i, self.j = i, j
        return bytes(out)


def packed_guid(guid: int) -> bytes:
    raw = struct.pack('<Q', guid)
    return bytes([sum(1 << index for index, value in enumerate(raw) if value)]) + bytes(value for value in raw if value)


class World:
    """One world connection: sending, receiving, and answering the server's clock while waiting."""

    def __init__(self, username: str, key: bytes, *, port: int = 8085, realm: int = 1, timeout: float = 60):
        self.started, self.counts, self.system, self.unparsed = time.monotonic(), collections.Counter(), [], 0
        self.connection = socket.create_connection(('127.0.0.1', port), timeout=timeout)
        self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.incoming = self.outgoing = None
        opcode, body = self.receive(timeout)
        require(opcode == SMSG_AUTH_CHALLENGE and len(body) == 40, 'the world server opened with something else than its challenge')
        server_seed, client_seed = body[4:8], secrets.token_bytes(4)
        account = auth.upper(username).encode('ascii')
        digest = hashlib.sha1(account + bytes(4) + client_seed + server_seed + key).digest()
        addons = struct.pack('<II', 0, 0)
        self.send(CMSG_AUTH_SESSION, struct.pack('<II', BUILD, 0) + account + b'\0' + struct.pack('<I', 0) + client_seed +
                  struct.pack('<IIIQ', 0, 0, realm, 0) + digest + struct.pack('<I', len(addons)) + zlib.compress(addons))
        self.outgoing = Rc4(hmac.new(CLIENT_KEY, key, hashlib.sha1).digest())
        self.incoming = Rc4(hmac.new(SERVER_KEY, key, hashlib.sha1).digest())
        _, body = self.wait(SMSG_AUTH_RESPONSE, timeout=timeout)
        require(body[:1] == bytes([AUTH_OK]), f'the world server refused the session (code {body[0] if body else -1})')

    def close(self):
        self.connection.close()

    def send(self, opcode: int, body: bytes = b'') -> None:
        header = struct.pack('>H', len(body) + 4) + struct.pack('<I', opcode)
        self.connection.sendall((self.outgoing.crypt(header) if self.outgoing else header) + body)

    def exactly(self, count: int, deadline: float) -> bytes:
        block = bytearray()
        while len(block) < count:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError
            self.connection.settimeout(remaining)
            part = self.connection.recv(count - len(block))
            require(part, 'the world server closed the connection')
            block.extend(part)
        return bytes(block)

    def receive(self, timeout: float) -> tuple[int, bytes]:
        deadline = time.monotonic() + timeout
        crypt = self.incoming.crypt if self.incoming else bytes
        # Wait for a packet with the short deadline, but once its first byte came read it whole.
        first = crypt(self.exactly(1, deadline))
        deadline = max(deadline, time.monotonic() + 30)
        if first[0] & 0x80:
            rest = crypt(self.exactly(4, deadline)); size = (first[0] & 0x7F) << 16 | rest[0] << 8 | rest[1]; opcode = rest[2:]
        else:
            rest = crypt(self.exactly(3, deadline)); size = first[0] << 8 | rest[0]; opcode = rest[1:]
        require(2 <= size <= MAX_PACKET, 'the world server sent an impossible packet length')
        number = struct.unpack('<H', opcode)[0]
        body = self.exactly(size - 2, deadline)
        self.counts[number] += 1
        return number, body

    def wait(self, *opcodes: int, timeout: float = 30, accept=None) -> tuple[int | None, bytes]:
        """The next packet with one of these opcodes; with none, keeps the session alive for the whole time."""
        deadline = time.monotonic() + timeout
        while (remaining := deadline - time.monotonic()) > 0:
            try:
                opcode, body = self.receive(remaining)
            except TimeoutError:
                break
            if opcode == SMSG_TIME_SYNC_REQ and len(body) >= 4:
                self.send(CMSG_TIME_SYNC_RESP, body[:4] + struct.pack('<I', self.clock()))
            elif opcode == SMSG_MESSAGECHAT:
                self.remember_system_message(body)
            if opcode in opcodes and (accept is None or accept(body)):
                return opcode, body
        require(not opcodes, 'the world server did not answer in time (waited for ' + ', '.join(f'0x{value:X}' for value in opcodes) + ')')
        return None, b''

    def clock(self) -> int:
        return int((time.monotonic() - self.started) * 1000) & 0xFFFFFFFF

    def remember_system_message(self, body: bytes) -> None:
        # CHAT_MSG_SYSTEM (0): type, language, sender guid, flags, receiver guid, length, text, tag.
        if len(body) > 29 and body[0] == 0:
            length = struct.unpack_from('<I', body, 25)[0]
            if 0 < length <= len(body) - 29:
                self.system.append(body[29:29 + length].rstrip(b'\0').decode('utf-8', 'replace')); return
        self.unparsed += 1


def find_character(body: bytes, name: str) -> int | None:
    """The guid the character list gives this name; the records around it differ between servers."""
    marker = name.encode('ascii') + b'\0'
    position = body.find(marker)
    return struct.unpack_from('<Q', body, position - 8)[0] if position >= 9 else None


def character(world: World, name: str, *, race: int = 1, character_class: int = 1, create: bool) -> int:
    world.send(CMSG_CHAR_ENUM)
    _, body = world.wait(SMSG_CHAR_ENUM)
    found = find_character(body, name)
    if found is not None or not create:
        require(found is not None, 'the character is missing from the character list')
        return found
    world.send(CMSG_CHAR_CREATE, name.encode('ascii') + b'\0' + bytes([race, character_class, 0, 0, 0, 0, 0, 0, 0]))
    _, body = world.wait(SMSG_CHAR_CREATE)
    require(body[:1] == bytes([CHAR_CREATE_SUCCESS]), f'the server refused the new character (code {body[0] if body else -1})')
    world.send(CMSG_CHAR_ENUM)
    _, body = world.wait(SMSG_CHAR_ENUM)
    found = find_character(body, name)
    require(found is not None, 'the new character is missing from the character list')
    return found


def enter(world: World, guid: int, *, timeout: float = 120) -> dict:
    world.send(CMSG_PLAYER_LOGIN, struct.pack('<Q', guid))
    opcode, body = world.wait(SMSG_LOGIN_VERIFY_WORLD, SMSG_CHARACTER_LOGIN_FAILED, timeout=timeout)
    require(opcode == SMSG_LOGIN_VERIFY_WORLD and len(body) == 20, 'the server refused to load the character')
    map_id, x, y, z, o = struct.unpack('<Iffff', body)
    require(all(map(math.isfinite, (x, y, z, o))), 'the server sent an impossible position')
    world.send(CMSG_SET_ACTIVE_MOVER, struct.pack('<Q', guid))
    world.wait(SMSG_UPDATE_OBJECT, SMSG_COMPRESSED_UPDATE_OBJECT, timeout=timeout)
    world.wait(timeout=4)  # the objects around the character
    return dict(map=map_id, x=x, y=y, z=z, o=o)


def move(world: World, guid: int, place: dict, seconds: float = 1.6) -> dict:
    """Run straight ahead as a client does: start, heartbeats, stop."""
    position = dict(place)

    def report(opcode, flags):
        world.send(opcode, packed_guid(guid) + struct.pack('<IHIffffI', flags, 0, world.clock(), position['x'], position['y'], position['z'],
                                                           position['o'], 0))
    began = previous = time.monotonic()
    report(MSG_MOVE_START_FORWARD, MOVEMENT_FORWARD)
    while (now := time.monotonic()) - began < seconds:
        world.wait(timeout=0.4)
        step = (time.monotonic() - previous) * RUN_SPEED; previous = time.monotonic()
        position['x'] += math.cos(position['o']) * step; position['y'] += math.sin(position['o']) * step
        report(MSG_MOVE_HEARTBEAT, MOVEMENT_FORWARD)
    report(MSG_MOVE_STOP, 0)
    world.wait(timeout=1)
    return position


def creature_name(world: World, entry: int) -> str | None:
    world.send(CMSG_CREATURE_QUERY, struct.pack('<IQ', entry, 0))
    _, body = world.wait(SMSG_CREATURE_QUERY_RESPONSE, accept=lambda answer: struct.unpack_from('<I', answer)[0] & 0x7FFFFFFF == entry)
    return None if struct.unpack_from('<I', body)[0] & 0x80000000 else body[4:body.index(b'\0', 4)].decode('utf-8', 'replace')


def server_info(world: World) -> list[str]:
    """What `.server info` answers: every account may ask it, and it names the running revision."""
    before = len(world.system)
    world.send(CMSG_MESSAGECHAT, struct.pack('<II', 1, 7) + b'.server info\0')
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline and not any('players' in line.lower() or 'uptime' in line.lower() for line in world.system[before:]):
        world.wait(timeout=0.5)
    return [re.sub(r'\|c[0-9a-fA-F]{8}|\|r', '', line)[:300] for line in world.system[before:]][:24]


def leave(world: World) -> None:
    world.send(CMSG_LOGOUT_REQUEST)
    _, body = world.wait(SMSG_LOGOUT_RESPONSE)
    require(len(body) >= 4 and struct.unpack_from('<I', body)[0] == 0, 'the server refused the logout')
    world.wait(SMSG_LOGOUT_COMPLETE, timeout=40)


def play(intent: dict, name: str, *, create: bool, creatures=(68, 1423), walk: bool = True, race: int = 1, character_class: int = 1, stay: float = 0) -> dict:
    """One complete visit; returns what the server said and where the character stood. A server that throws the
    player out while it stays ends the visit with an error."""
    with socket.create_connection(('127.0.0.1', 3724), timeout=30) as logon:
        realms, key = auth.login(logon, intent)
    require(any(row['id'] == 1 and row['address'] == '127.0.0.1:8085' for row in realms), 'the realm list has no local realm 1')
    world = World(intent['username'], key)
    try:
        guid = character(world, name, race=race, character_class=character_class, create=create)
        place = enter(world, guid)
        info = server_info(world)
        named = {str(entry): creature_name(world, entry) for entry in creatures}
        if stay: world.wait(timeout=stay)
        last = move(world, guid, place) if walk else place
        leave(world)
        objects = world.counts[SMSG_UPDATE_OBJECT] + world.counts[SMSG_COMPRESSED_UPDATE_OBJECT]
        return dict(realms=len(realms), realmName=next(row['name'] for row in realms if row['id'] == 1), entered=place, left=last, creatures=named,
                    serverInfo=info, systemMessages=len(world.system), objectUpdates=objects, packets=sum(world.counts.values()))
    finally:
        world.close()


def distance(first: dict, second: dict) -> float:
    return math.dist((first['x'], first['y']), (second['x'], second['y']))
