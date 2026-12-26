"""Bounded USB screen mirror decoder for TouchLink ESP32-S3 (zero external dependencies).

Wire format adapted from OpenAI openai-live-esp32 (Apache-2.0):
COBS-framed LVM1 24-byte stripe header + RGB565LE raw/RLE payload + little-endian CRC32.
"""

from __future__ import annotations

import struct
import zlib
from typing import Callable

HEADER = struct.Struct("<4sI8H")
MAX_PACKET = 1024


def uncobs(data: bytes | bytearray) -> bytearray:
    out = bytearray()
    cursor = 0
    n = len(data)
    while cursor < n:
        code = data[cursor]
        cursor += 1
        if not code or cursor + code - 1 > n:
            raise ValueError("Invalid COBS packet")
        out.extend(data[cursor : cursor + code - 1])
        cursor += code - 1
        if code != 255 and cursor < n:
            out.append(0)
    return out


class Decoder:
    def __init__(self, log: Callable[[bytes], None] = lambda data: None) -> None:
        self.log = log
        self.buffer = bytearray()
        self.discard = False
        self.pending: tuple[tuple[int, ...], bytearray] | None = None
        self.width = 0
        self.height = 0
        self.pixels = bytearray()
        self.rows: set[int] = set()
        self.revision = 0
        self.stripes = 0
        self.errors = 0
        self.wire_bytes = 0

    @property
    def ready(self) -> bool:
        return bool(self.height and len(self.rows) == self.height)

    def feed(self, data: bytes | bytearray) -> None:
        self.buffer.extend(data)
        while 0 in self.buffer:
            end = self.buffer.index(0)
            segment = self.buffer[:end]
            del self.buffer[: end + 1]
            if not self.discard and segment:
                self.segment(segment)
            self.discard = False
        if self.discard:
            self.buffer.clear()
        elif len(self.buffer) >= 5 and self.buffer[1:5] != b"LVM1":
            self.log(bytes(self.buffer))
            self.buffer.clear()
        elif len(self.buffer) > MAX_PACKET:
            self.errors += 1
            self.buffer.clear()
            self.discard = True

    def segment(self, data: bytes | bytearray) -> None:
        if data[1:5] != b"LVM1":
            self.log(bytes(data))
            return
        self.wire_bytes += len(data) + 2
        try:
            if len(data) > MAX_PACKET:
                raise ValueError("Oversized packet")
            packet = uncobs(data)
            if len(packet) < HEADER.size + 4:
                raise ValueError("Short packet")
            body, crc = packet[:-4], packet[-4:]
            if zlib.crc32(body) != int.from_bytes(crc, "little"):
                raise ValueError("CRC mismatch")
            magic, sequence, w, h, y, rows, encoding, total, offset, count = HEADER.unpack_from(body)
            if (
                magic != b"LVM1"
                or not (0 < w <= 1024 and 0 < h <= 1024 and w * h <= 512 * 1024)
                or not (0 < rows <= 16 and y + rows <= h)
                or encoding not in (0, 1)
                or not (0 < total <= w * rows * 2)
                or not (0 < count <= 768 and offset + count <= total)
                or len(body) != HEADER.size + count
            ):
                raise ValueError("Invalid dimensions or lengths")

            identity = (sequence, w, h, y, rows, encoding, total)
            if offset == 0:
                self.pending = (identity, bytearray())
            if not self.pending or self.pending[0] != identity:
                raise ValueError("Missing stripe start")
            payload = self.pending[1]
            if offset != len(payload):
                raise ValueError("Missing or duplicated chunk")
            payload.extend(body[HEADER.size :])
            if len(payload) != total:
                return
            self.pending = None

            if encoding == 1:
                if total % 4:
                    raise ValueError("Invalid RLE length")
                decoded = bytearray()
                for pos in range(0, total, 4):
                    run = int.from_bytes(payload[pos : pos + 2], "little")
                    if not run or len(decoded) + run * 2 > w * rows * 2:
                        raise ValueError("Invalid RLE run")
                    decoded.extend(payload[pos + 2 : pos + 4] * run)
                payload = decoded

            if len(payload) != w * rows * 2:
                raise ValueError("Incomplete stripe")
            if (w, h) != (self.width, self.height):
                self.width, self.height = w, h
                self.pixels = bytearray(w * h * 2)
                self.rows.clear()
            self.pixels[y * w * 2 : (y + rows) * w * 2] = payload
            self.rows.update(range(y, y + rows))
            self.stripes += 1
            self.revision += 1
        except (ValueError, struct.error):
            self.errors += 1
            self.pending = None
