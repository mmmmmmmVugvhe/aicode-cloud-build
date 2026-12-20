"""DEX 容器写出：header / id 段 / data 段 / map_list。

写出顺序与内存布局一致，单遍 append：
  header → string_ids → type_ids → proto_ids → field_ids → method_ids
  → class_defs → data（各数据项的 offset 在写出时即确定）
  → map_list → file_size 回填

唯一需要回填的是 header 里的 file_size / data_size / map_off，因为它们在
自身之前无法得知。这与「所有索引预计算」并不矛盾：索引已定，长度由内容决定。
"""

import hashlib
import struct

from .dexfmt import (
    NO_INDEX, ENDIAN_CONSTANT, HEADER_ITEM_SIZE, uleb, uleb_sp, uleb_size,
    mutf8, _align4,
)

TYPE_HEADER_ITEM = 0x0000
TYPE_STRING_ID_ITEM = 0x0001
TYPE_TYPE_ID_ITEM = 0x0002
TYPE_PROTO_ID_ITEM = 0x0003
TYPE_FIELD_ID_ITEM = 0x0004
TYPE_METHOD_ID_ITEM = 0x0005
TYPE_CLASS_DEF_ITEM = 0x0006
TYPE_MAP_LIST = 0x1000
TYPE_TYPE_LIST = 0x1001
TYPE_CLASS_DATA_ITEM = 0x2000
TYPE_CODE_ITEM = 0x2001
TYPE_STRING_DATA_ITEM = 0x2002
TYPE_DEBUG_INFO_ITEM = 0x2003
TYPE_ANNOTATION_ITEM = 0x2004
TYPE_ENCODED_ARRAY_ITEM = 0x2005
TYPE_ANNOTATIONS_DIRECTORY = 0x2006
TYPE_SOURCE_FILE = 0x2009


class DexWriter:
    def __init__(self, pool):
        self.pool = pool
        self.buf = bytearray()

    # ── 底层 ──
    def u1(self, v):
        self.buf.append(v & 0xFF)

    def u2(self, v):
        self.buf += struct.pack("<H", v & 0xFFFF)

    def u4(self, v):
        self.buf += struct.pack("<I", v & 0xFFFFFFFF)

    def raw(self, b):
        self.buf += b

    def align(self, a=4):
        pad = (-len(self.buf)) % a
        if pad:
            self.buf += b"\x00" * pad

    def uleb(self, v):
        return uleb_sp(v, self.buf)

    def ulebp1(self, v):
        return uleb_sp(v + 1, self.buf)

    # ── 各段 ──
    def write_header_placeholder(self):
        self.buf += b"\x00" * HEADER_ITEM_SIZE

    def write_string_ids(self, str_offsets):
        for off in str_offsets:
            self.u4(off)

    def write_type_ids(self):
        for desc in self.pool.type_list:
            self.u4(self.pool.str_idx[desc])

    def write_proto_ids(self, shorty_offsets, ret_type_idx, params_off):
        # 需要三部分并行，参数由外部传
        raise NotImplementedError

    def finalize_header(self, fields):
        """fields 是 dict，含 header 全部字段。"""
        hdr = bytearray()
        hdr += b"dex\n039\x00"
        hdr += struct.pack("<I", fields["checksum"])
        hdr += fields["signature"]
        hdr += struct.pack(
            "<IIIIIIIIIIIIIIIII",
            fields["file_size"], HEADER_ITEM_SIZE, ENDIAN_CONSTANT,
            fields["link_size"], fields["link_off"],
            fields["map_off"],
            fields["string_ids_size"], fields["string_ids_off"],
            fields["type_ids_size"], fields["type_ids_off"],
            fields["proto_ids_size"], fields["proto_ids_off"],
            fields["field_ids_size"], fields["field_ids_off"],
            fields["method_ids_size"], fields["method_ids_off"],
            fields["class_defs_size"], fields["class_defs_off"],
        )
        hdr += struct.pack("<II", fields["data_size"], fields["data_off"])
        assert len(hdr) == HEADER_ITEM_SIZE, len(hdr)
        self.buf[0:HEADER_ITEM_SIZE] = hdr

    def finish(self):
        body = bytes(self.buf)
        sig = hashlib.sha1(body[32:]).digest()
        self.buf[12:32] = sig
        checksum = _adler32(body[12:])
        struct.pack_into("<I", self.buf, 8, checksum)
        return bytes(self.buf)


def _adler32(data):
    a = 1
    b = 0
    MOD = 65521
    for i in range(0, len(data), 5552):
        chunk = data[i:i + 5552]
        for c in chunk:
            a += c
            b += a
        a %= MOD
        b %= MOD
    return (b << 16) | a
