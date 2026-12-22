"""A very small RFB 3.8 client: pictures of, and keys and clicks for, a test display on this machine."""
from __future__ import annotations

import socket
import struct
import time
import zlib


class Display:
    def __init__(self, port: int, host: str = '127.0.0.1', timeout: float = 30):
        self.connection = socket.create_connection((host, port), timeout=timeout)
        assert self.read(12).startswith(b'RFB 003'), 'not an RFB server'
        self.connection.sendall(b'RFB 003.008\n')
        kinds = self.read(self.read(1)[0]); assert 1 in kinds, 'the test display must need no password'
        self.connection.sendall(b'\1'); assert self.read(4) == bytes(4)
        self.connection.sendall(b'\1')
        self.width, self.height = struct.unpack('>HH', self.read(4)); self.read(16)
        self.read(struct.unpack('>I', self.read(4))[0])
        # 32 bits, little-endian, true colour, blue in the lowest byte; raw rectangles only.
        self.connection.sendall(b'\0\0\0\0' + struct.pack('>BBBBHHHBBB3x', 32, 24, 0, 1, 255, 255, 255, 16, 8, 0))
        self.connection.sendall(struct.pack('>BBHi', 2, 0, 1, 0))
        self.pixels = bytearray(self.width * self.height * 4)

    def read(self, count: int) -> bytes:
        data = bytearray()
        while len(data) < count:
            part = self.connection.recv(count - len(data))
            if not part: raise ConnectionError('the display closed')
            data.extend(part)
        return bytes(data)

    def picture(self) -> bytes:
        """The whole screen, 4 bytes a pixel (blue, green, red, unused)."""
        self.connection.sendall(struct.pack('>BBHHHH', 3, 0, 0, 0, self.width, self.height))
        while True:
            kind = self.read(1)[0]
            if kind == 0:
                self.read(1); seen = 0
                for _ in range(struct.unpack('>H', self.read(2))[0]):
                    x, y, width, height, encoding = struct.unpack('>HHHHi', self.read(12))
                    assert encoding == 0, f'unexpected encoding {encoding}'
                    block = self.read(width * height * 4); seen += width * height
                    for row in range(height):
                        start = ((y + row) * self.width + x) * 4
                        self.pixels[start:start + width * 4] = block[row * width * 4:(row + 1) * width * 4]
                if seen: return bytes(self.pixels)
            elif kind == 2: pass
            elif kind == 3: self.read(3); self.read(struct.unpack('>I', self.read(4))[0])
            else: raise ValueError(f'unexpected display message {kind}')

    def png(self, scale: int = 1) -> bytes:
        pixels, rows = self.picture(), bytearray()
        for y in range(0, self.height, scale):
            line = pixels[y * self.width * 4:(y + 1) * self.width * 4]
            row = bytearray(3 * len(range(0, self.width, scale)))
            row[0::3], row[1::3], row[2::3] = line[2::4 * scale], line[1::4 * scale], line[0::4 * scale]
            rows += b'\0' + row
        def chunk(name, data): return struct.pack('>I', len(data)) + name + data + struct.pack('>I', zlib.crc32(name + data))
        width, height = len(range(0, self.width, scale)), len(range(0, self.height, scale))
        return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', width, height, 8, 2, 0, 0, 0)) + chunk(b'IDAT', zlib.compress(bytes(rows), 6)) + chunk(b'IEND', b'')

    def key(self, keysym: int, down: bool) -> None:
        self.connection.sendall(struct.pack('>BBHI', 4, down, 0, keysym))

    def press(self, *keysyms: int, hold: float = 0.05) -> None:
        for keysym in keysyms: self.key(keysym, True)
        time.sleep(hold)
        for keysym in reversed(keysyms): self.key(keysym, False)
        time.sleep(0.05)

    def type(self, text: str) -> None:
        for character in text: self.press(ord(character))

    def click(self, x: int, y: int) -> None:
        for buttons in (0, 1, 0):
            self.connection.sendall(struct.pack('>BBHH', 5, buttons, x, y)); time.sleep(0.12)

    def close(self) -> None:
        self.connection.close()
