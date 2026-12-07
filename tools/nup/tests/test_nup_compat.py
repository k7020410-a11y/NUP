from __future__ import annotations

import hashlib
import os
import struct
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))

from nup import format as F
from nup.pack import pack
from nup.read import NupReader


def build_raw_fixture(path: Path, *, name: bytes = b"hello", misaligned_blob: bool = False) -> tuple[int, int]:
    """Build a minimal valid one-file NUP, including a deliberately short TOC."""
    data = b"payload from peanuts-native style raw extent"
    # TOC: head + one package + one dir + one file + one child + string pool.
    pool_off = F._toc_head_s.size + F.PKG_SIZE + F.DIR_SIZE + F.FILE_SIZE + 4
    toc_size = pool_off + len(name)
    toc = bytearray(toc_size)
    F._toc_head_s.pack_into(toc, 0, F.TOC_MAGIC, 1, 1, 1, pool_off, len(name), 0)
    F._pkg_s.pack_into(toc, 48, 0x0100000000000001, 0, F.NO_DIR, F.NO_DIR,
                       0x10000, F.KIND_BASE, 0, 0, 0, 0, 0)
    F._dir_s.pack_into(toc, 48 + F.PKG_SIZE, 0, 0, 0, 1, 0)
    blob_offset = (F.HEADER_SIZE + toc_size + 15) & ~15
    F._file_s.pack_into(toc, 48 + F.PKG_SIZE + F.DIR_SIZE, 0, len(name), len(data),
                        blob_offset, len(data), hashlib.sha256(data).digest(),
                        F.CODEC_RAW, 0, 0)
    struct.pack_into("<I", toc, 48 + F.PKG_SIZE + F.DIR_SIZE + F.FILE_SIZE, 1)
    toc[pool_off:] = name
    toc_hash = hashlib.sha256(toc).digest()
    file_size = blob_offset + len(data)
    header = F.pack_super(F.MAGIC, F.HEADER_SIZE, 1, F.HEADER_SIZE, toc_size,
                          toc_hash, blob_offset if not misaligned_blob else blob_offset - 1,
                          file_size, 1, 0, b"\0" * 16)
    path.write_bytes(header + toc + b"\0" * (blob_offset - F.HEADER_SIZE - toc_size) + data)
    return toc_size, blob_offset


class NupCompatibilityTests(unittest.TestCase):
    def test_non_aligned_toc_is_read_and_extracted(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "peanuts-native-style.nup"
            toc_size, blob_offset = build_raw_fixture(path, name=b"hello")
            self.assertNotEqual(toc_size % 16, 0)
            self.assertEqual(blob_offset % 16, 0)
            raw = path.read_bytes()
            self.assertEqual(raw[0x80 + toc_size:blob_offset], b"\0" * (blob_offset - 0x80 - toc_size))
            self.assertEqual(hashlib.sha256(raw[0x80:0x80 + toc_size]).digest(), raw[0x18:0x38])
            with NupReader(str(path)) as reader:
                self.assertEqual(reader.read_file(0), b"payload from peanuts-native style raw extent")

    def test_other_non_aligned_toc_size(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "legacy.nup"
            toc_size, _ = build_raw_fixture(path, name=b"odd-name")
            self.assertNotEqual(toc_size % 16, 0)
            with NupReader(str(path)) as reader:
                self.assertEqual(reader.files[0][0], b"odd-name")

    def test_misaligned_blob_offset_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "bad.nup"
            build_raw_fixture(path, misaligned_blob=True)
            with self.assertRaisesRegex(F.NupError, "blob_offset"):
                NupReader(str(path))

    def test_pack_writer_emits_external_zero_padding(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            source = Path(td) / "content"
            source.mkdir()
            (source / "romfs").mkdir()
            (source / "romfs" / "x.bin").write_bytes(b"x" * 37)
            output = Path(td) / "packed.nup"
            pack(str(output), str(source), base_title_id=0x0100000000000001)
            raw = output.read_bytes()
            header = F.parse_super(raw[:F.HEADER_SIZE])
            self.assertEqual(header["blob_offset"] % 16, 0)
            self.assertEqual(header["blob_offset"], F.HEADER_SIZE + header["toc_size"] +
                             ((-F.HEADER_SIZE - header["toc_size"]) % 16))
            self.assertEqual(raw[F.HEADER_SIZE + header["toc_size"]:header["blob_offset"]],
                             b"\0" * (header["blob_offset"] - F.HEADER_SIZE - header["toc_size"]))
            with NupReader(str(output)) as reader:
                self.assertEqual(reader.read_file(0), b"x" * 37)


if __name__ == "__main__":
    unittest.main()
