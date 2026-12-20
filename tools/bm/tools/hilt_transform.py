#!/usr/bin/env python3
"""Hilt 2.56.1 variant aggregation and Android entry-point bytecode transform.

This module mirrors the observable behaviour of hilt-android-gradle-plugin
2.56.1 for a production variant:

* ``aggregate_variant`` scans compiled Hilt aggregation metadata classes
  (``@AggregatedRoot``, ``@AggregatedDeps``, ``@DefineComponentClasses``,
  ``@AliasOfPropagatedData``, ``@ProcessedRootSentinel``) and writes the
  variant's ``<Root>_ComponentTreeDeps`` and ``ProcessedRootSentinel`` Java
  sources.  It has no Gradle dependency and never copies Gradle transform
  output.
* ``transform_entry_points`` rewrites compiled ``@AndroidEntryPoint`` and
  ``@HiltAndroidApp`` classes the way ``AndroidEntryPointClassVisitor`` does:
  superclass becomes ``Hilt_<Simple>`` (``$`` -> ``_``), class Signature is
  updated, the first ``invokespecial oldSuper.<init>`` in each constructor and
  every non-``<init>`` invokespecial to oldSuper are redirected, and
  ``onReceive(Context, Intent)`` gets a prepended call to the generated
  ``Hilt_*`` base method when that base carries
  ``@OnReceiveBytecodeInjectionMarker``.

Both entry points validate inputs, compute content fingerprints, reuse a
previous output atomically when unchanged (and reuse unaffected class files
incrementally for the transform), stage outputs and publish by directory
rename.  Any validation or parsing failure raises ``HiltTransformError`` and
leaves an existing output directory untouched.
"""

from __future__ import annotations

from dataclasses import dataclass, field
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import tempfile
from typing import Iterable, Mapping, Sequence
import zipfile


HILT_VERSION = "2.56.1"
SCHEMA = 1

ANDROID_ENTRY_POINT_DESCRIPTORS = (
    "Ldagger/hilt/android/AndroidEntryPoint;",
    "Ldagger/hilt/android/HiltAndroidApp;",
)
ON_RECEIVE_MARKER = "Ldagger/hilt/android/internal/OnReceiveBytecodeInjectionMarker;"
AGGREGATED_ROOT = "Ldagger/hilt/internal/aggregatedroot/AggregatedRoot;"
AGGREGATED_DEPS = "Ldagger/hilt/processor/internal/aggregateddeps/AggregatedDeps;"
DEFINE_COMPONENT_CLASSES = "Ldagger/hilt/internal/definecomponent/DefineComponentClasses;"
ALIAS_OF_PROPAGATED_DATA = "Ldagger/hilt/internal/aliasof/AliasOfPropagatedData;"
PROCESSED_ROOT_SENTINEL = "Ldagger/hilt/internal/processedrootsentinel/ProcessedRootSentinel;"
AGGREGATED_UNINSTALL_MODULES = "Ldagger/hilt/android/internal/uninstallmodules/AggregatedUninstallModules;"
AGGREGATED_EARLY_ENTRY_POINT = "Ldagger/hilt/android/internal/earlyentrypoint/AggregatedEarlyEntryPoint;"
AGGREGATED_ELEMENT_PROXY = "Ldagger/hilt/android/internal/legacy/AggregatedElementProxy;"

PROCESSED_ROOT_SENTINEL_PACKAGE = "dagger.hilt.internal.processedrootsentinel.codegen"
COMPONENT_TREE_DEPS_ANNOTATION = "dagger.hilt.internal.componenttreedeps.ComponentTreeDeps"


class HiltTransformError(RuntimeError):
    """Raised when a Hilt input is invalid or cannot be transformed."""


@dataclass(frozen=True)
class AggregateResult:
    output_dir: Path
    fingerprint: str
    cached: bool
    component_tree_classes: tuple[str, ...]
    processed_roots: tuple[str, ...]
    sources: tuple[Path, ...]


@dataclass(frozen=True)
class TransformResult:
    output_dir: Path
    fingerprint: str
    cached: bool
    entry_points: int
    rewritten: int
    reused: int
    copied: int
    on_receive_injected: int
    outputs: tuple[Path, ...]


# ---------------------------------------------------------------------------
# Modified UTF-8 and constant pool


def _decode_mutf8(raw: bytes) -> str:
    try:
        if b"\xc0\x80" not in raw and b"\xed" not in raw:
            return raw.decode("utf-8", "surrogatepass")
        out = bytearray()
        i = 0
        while i < len(raw):
            c = raw[i]
            if c == 0xC0 and i + 1 < len(raw) and raw[i + 1] == 0x80:
                out.append(0)
                i += 2
            else:
                out.append(c)
                i += 1
        return out.decode("utf-8", "surrogatepass")
    except UnicodeDecodeError as exc:
        raise HiltTransformError("invalid modified UTF-8 in constant pool") from exc


def _encode_mutf8(text: str) -> bytes:
    try:
        raw = text.encode("utf-8", "surrogatepass")
    except UnicodeEncodeError as exc:
        raise HiltTransformError("cannot encode constant pool string") from exc
    out = bytearray()
    i = 0
    while i < len(raw):
        b = raw[i]
        if b == 0:
            out += b"\xc0\x80"
            i += 1
        elif b == 0xED and i + 2 < len(raw) and 0xA0 <= raw[i + 1] <= 0xBF:
            cp = 0x10000 + ((raw[i + 1] & 0x3F) << 10) + ((raw[i + 2] & 0x3F) << 6)
            # The input was already UTF-8 encoded surrogate bytes; keep them.
            out += raw[i:i + 3]
            i += 3
        else:
            out.append(b)
            i += 1
    return bytes(out)


class _Reader:
    __slots__ = ("data", "pos", "label")

    def __init__(self, data: bytes, label: str = "<data>"):
        self.data = data
        self.pos = 0
        self.label = label

    def _need(self, count: int) -> None:
        if count < 0 or self.pos + count > len(self.data):
            raise HiltTransformError(f"{self.label}: truncated class data at offset {self.pos}")

    def u1(self) -> int:
        self._need(1)
        value = self.data[self.pos]
        self.pos += 1
        return value

    def u2(self) -> int:
        self._need(2)
        value = struct.unpack_from(">H", self.data, self.pos)[0]
        self.pos += 2
        return value

    def s2(self) -> int:
        self._need(2)
        value = struct.unpack_from(">h", self.data, self.pos)[0]
        self.pos += 2
        return value

    def u4(self) -> int:
        self._need(4)
        value = struct.unpack_from(">I", self.data, self.pos)[0]
        self.pos += 4
        return value

    def s4(self) -> int:
        self._need(4)
        value = struct.unpack_from(">i", self.data, self.pos)[0]
        self.pos += 4
        return value

    def bytes(self, count: int) -> bytes:
        self._need(count)
        value = self.data[self.pos:self.pos + count]
        self.pos += count
        return value


_WIDE_SLOT = object()


@dataclass
class _CpEntry:
    tag: int
    raw: bytes
    info: object


class _ConstantPool:
    def __init__(self, items: list):
        self.items = items
        self._index: dict | None = None

    def entry(self, index: int) -> _CpEntry:
        if index <= 0 or index >= len(self.items):
            raise HiltTransformError(f"constant pool index out of range: #{index}")
        entry = self.items[index]
        if entry is None or entry is _WIDE_SLOT:
            raise HiltTransformError(f"constant pool index is unusable: #{index}")
        return entry

    def utf8(self, index: int) -> str:
        entry = self.entry(index)
        if entry.tag != 1:
            raise HiltTransformError(f"constant #{index} is not Utf8")
        return entry.info  # type: ignore[return-value]

    def class_name(self, index: int) -> str:
        entry = self.entry(index)
        if entry.tag != 7:
            raise HiltTransformError(f"constant #{index} is not Class")
        return self.utf8(entry.info)  # type: ignore[arg-type]

    def name_and_type(self, index: int) -> tuple[str, str]:
        entry = self.entry(index)
        if entry.tag != 12:
            raise HiltTransformError(f"constant #{index} is not NameAndType")
        name_i, desc_i = entry.info  # type: ignore[misc]
        return self.utf8(name_i), self.utf8(desc_i)

    def ref(self, index: int) -> tuple[int, str, str, str]:
        entry = self.entry(index)
        if entry.tag not in (9, 10, 11):
            raise HiltTransformError(f"constant #{index} is not a member reference")
        class_i, nat_i = entry.info  # type: ignore[misc]
        name, desc = self.name_and_type(nat_i)
        return entry.tag, self.class_name(class_i), name, desc

    def constant(self, index: int) -> object:
        entry = self.entry(index)
        if entry.tag in (1, 3, 4, 5, 6, 7, 8):
            return entry.info
        raise HiltTransformError(f"constant #{index} is not a simple constant")

    def _build_index(self) -> dict:
        if self._index is not None:
            return self._index
        result = {}
        for i, entry in enumerate(self.items):
            if i == 0 or entry is None or entry is _WIDE_SLOT:
                continue
            if entry.tag == 1:
                key = (1, entry.info)
            elif entry.tag == 3:
                key = (3, entry.info)
            elif entry.tag == 4:
                key = (4, entry.info)
            elif entry.tag == 5:
                key = (5, entry.info)
            elif entry.tag == 6:
                key = (6, entry.info)
            elif entry.tag in (7, 8, 16, 19, 20):
                key = (entry.tag, entry.info)
            elif entry.tag in (9, 10, 11, 12, 17, 18):
                key = (entry.tag, entry.info)
            elif entry.tag == 15:
                key = (15, entry.info)
            else:
                continue
            result.setdefault(key, i)
        self._index = result
        return result

    @staticmethod
    def _encode(tag: int, info: object) -> bytes:
        if tag == 1:
            raw = _encode_mutf8(info)  # type: ignore[arg-type]
            if len(raw) > 65535:
                raise HiltTransformError("Utf8 constant exceeds 65535 bytes")
            return bytes([1]) + struct.pack(">H", len(raw)) + raw
        if tag == 3:
            return bytes([3]) + struct.pack(">i", info)  # type: ignore[arg-type]
        if tag == 4:
            return bytes([4]) + struct.pack(">I", info)  # type: ignore[arg-type]
        if tag in (5, 6):
            return bytes([tag]) + struct.pack(">Q", info)  # type: ignore[arg-type]
        if tag in (7, 8, 16, 19, 20):
            return bytes([tag]) + struct.pack(">H", info)  # type: ignore[arg-type]
        if tag in (9, 10, 11, 12, 17, 18):
            a, b = info  # type: ignore[misc]
            return bytes([tag]) + struct.pack(">HH", a, b)
        if tag == 15:
            kind, ref = info  # type: ignore[misc]
            return bytes([15]) + struct.pack(">BH", kind, ref)
        raise HiltTransformError(f"unsupported constant pool tag {tag}")

    def _add(self, key: tuple, tag: int, info: object) -> int:
        index = self._build_index()
        existing = index.get(key)
        if existing is not None:
            return existing
        new_index = len(self.items)
        entry = _CpEntry(tag, self._encode(tag, info), info)
        self.items.append(entry)
        if tag in (5, 6):
            self.items.append(_WIDE_SLOT)
        index[key] = new_index
        return new_index

    def add_utf8(self, text: str) -> int:
        return self._add((1, text), 1, text)

    def add_class(self, internal_name: str) -> int:
        name_i = self.add_utf8(internal_name)
        return self._add((7, name_i), 7, name_i)

    def add_name_and_type(self, name: str, descriptor: str) -> int:
        name_i = self.add_utf8(name)
        desc_i = self.add_utf8(descriptor)
        return self._add((12, (name_i, desc_i)), 12, (name_i, desc_i))

    def add_methodref(self, owner: str, name: str, descriptor: str, *, interface: bool = False) -> int:
        class_i = self.add_class(owner)
        nat_i = self.add_name_and_type(name, descriptor)
        tag = 11 if interface else 10
        return self._add((tag, (class_i, nat_i)), tag, (class_i, nat_i))


def _read_constant_pool(reader: _Reader) -> _ConstantPool:
    count = reader.u2()
    if count < 1:
        raise HiltTransformError(f"{reader.label}: invalid constant pool count {count}")
    items: list = [None]
    while len(items) < count:
        start = reader.pos
        tag = reader.u1()
        if tag == 1:
            length = reader.u2()
            raw = reader.bytes(length)
            info: object = _decode_mutf8(raw)
        elif tag == 3:
            info = reader.s4()
        elif tag == 4:
            info = reader.u4()
        elif tag == 5:
            info = (reader.u4() << 32) | reader.u4()
        elif tag == 6:
            info = (reader.u4() << 32) | reader.u4()
        elif tag in (7, 8, 16, 19, 20):
            info = reader.u2()
        elif tag in (9, 10, 11, 12):
            info = (reader.u2(), reader.u2())
        elif tag == 15:
            info = (reader.u1(), reader.u2())
        elif tag in (17, 18):
            info = (reader.u2(), reader.u2())
        else:
            raise HiltTransformError(f"{reader.label}: unknown constant pool tag {tag} at #{len(items)}")
        items.append(_CpEntry(tag, reader.data[start:reader.pos], info))
        if tag in (5, 6):
            if len(items) >= count:
                raise HiltTransformError(f"{reader.label}: long/double exceeds constant pool")
            items.append(_WIDE_SLOT)
    return _ConstantPool(items)


# ---------------------------------------------------------------------------
# Class file model


@dataclass
class _Attr:
    name_idx: int
    name: str
    data: bytes


@dataclass
class _Member:
    access: int
    name_idx: int
    desc_idx: int
    attrs: list[_Attr]


@dataclass
class _ClassFile:
    minor: int
    major: int
    cp: _ConstantPool
    access: int
    this_class: int
    super_class: int
    interfaces: list[int]
    fields: list[_Member]
    methods: list[_Member]
    attrs: list[_Attr]
    name: str = field(init=False)

    def __post_init__(self):
        self.name = self.cp.class_name(self.this_class)


def _read_attributes(reader: _Reader, cp: _ConstantPool) -> list[_Attr]:
    count = reader.u2()
    attrs = []
    for _ in range(count):
        name_idx = reader.u2()
        name = cp.utf8(name_idx)
        length = reader.u4()
        data = reader.bytes(length)
        attrs.append(_Attr(name_idx, name, data))
    return attrs


def _read_members(reader: _Reader, cp: _ConstantPool) -> list[_Member]:
    count = reader.u2()
    members = []
    for _ in range(count):
        access = reader.u2()
        name_idx = reader.u2()
        desc_idx = reader.u2()
        cp.utf8(name_idx)
        cp.utf8(desc_idx)
        attrs = _read_attributes(reader, cp)
        members.append(_Member(access, name_idx, desc_idx, attrs))
    return members


def _parse_class(data: bytes, label: str = "<class>") -> _ClassFile:
    reader = _Reader(data, label)
    magic = reader.u4()
    if magic != 0xCAFEBABE:
        raise HiltTransformError(f"{label}: not a class file (magic=0x{magic:08x})")
    minor = reader.u2()
    major = reader.u2()
    cp = _read_constant_pool(reader)
    access = reader.u2()
    this_class = reader.u2()
    super_class = reader.u2()
    cp.class_name(this_class)
    if super_class:
        cp.class_name(super_class)
    interface_count = reader.u2()
    interfaces = [reader.u2() for _ in range(interface_count)]
    for index in interfaces:
        cp.class_name(index)
    fields = _read_members(reader, cp)
    methods = _read_members(reader, cp)
    attrs = _read_attributes(reader, cp)
    if reader.pos != len(data):
        raise HiltTransformError(f"{label}: trailing bytes after class file")
    return _ClassFile(minor, major, cp, access, this_class, super_class,
                      interfaces, fields, methods, attrs)


def _serialize_attributes(attrs: Sequence[_Attr]) -> bytes:
    out = bytearray(struct.pack(">H", len(attrs)))
    for attr in attrs:
        out += struct.pack(">HI", attr.name_idx, len(attr.data))
        out += attr.data
    return bytes(out)


def _serialize_members(members: Sequence[_Member]) -> bytes:
    out = bytearray(struct.pack(">H", len(members)))
    for member in members:
        out += struct.pack(">HHH", member.access, member.name_idx, member.desc_idx)
        out += _serialize_attributes(member.attrs)
    return bytes(out)


def _serialize_class(cf: _ClassFile) -> bytes:
    cp = cf.cp
    out = bytearray(struct.pack(">IHH", 0xCAFEBABE, cf.minor, cf.major))
    out += struct.pack(">H", len(cp.items))
    for index, entry in enumerate(cp.items):
        if index == 0 or entry is None or entry is _WIDE_SLOT:
            continue
        out += entry.raw
    out += struct.pack(">HHHH", cf.access, cf.this_class, cf.super_class, len(cf.interfaces))
    for index in cf.interfaces:
        out += struct.pack(">H", index)
    out += _serialize_members(cf.fields)
    out += _serialize_members(cf.methods)
    out += _serialize_attributes(cf.attrs)
    return bytes(out)


# ---------------------------------------------------------------------------
# Annotations


@dataclass(frozen=True)
class _Annotation:
    descriptor: str
    values: dict


def _read_element_value(reader: _Reader, cp: _ConstantPool):
    tag = chr(reader.u1())
    if tag in ("B", "C", "I", "S", "Z", "J", "F", "D"):
        value = cp.constant(reader.u2())
        return value
    if tag == "s":
        return cp.utf8(reader.u2())
    if tag == "e":
        type_name = cp.utf8(reader.u2())
        const_name = cp.utf8(reader.u2())
        return ("enum", type_name, const_name)
    if tag == "c":
        return cp.utf8(reader.u2())
    if tag == "@":
        return _read_annotation(reader, cp)
    if tag == "[":
        count = reader.u2()
        return [_read_element_value(reader, cp) for _ in range(count)]
    raise HiltTransformError(f"unknown annotation element tag {tag!r}")


def _read_annotation(reader: _Reader, cp: _ConstantPool) -> _Annotation:
    type_idx = reader.u2()
    descriptor = cp.utf8(type_idx)
    count = reader.u2()
    values = {}
    for _ in range(count):
        name = cp.utf8(reader.u2())
        values[name] = _read_element_value(reader, cp)
    return _Annotation(descriptor, values)


def _parse_annotation_attribute(data: bytes, cp: _ConstantPool, label: str) -> list[_Annotation]:
    reader = _Reader(data, label)
    count = reader.u2()
    annotations = [_read_annotation(reader, cp) for _ in range(count)]
    if reader.pos != len(data):
        raise HiltTransformError(f"{label}: trailing annotation data")
    return annotations


def _class_annotations(cf: _ClassFile, label: str = "<class>") -> list[_Annotation]:
    result = []
    for attr in cf.attrs:
        if attr.name in ("RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations"):
            result.extend(_parse_annotation_attribute(attr.data, cf.cp, f"{label}:{attr.name}"))
    return result


def _class_annotation_descriptors(cf: _ClassFile, label: str = "<class>") -> frozenset[str]:
    return frozenset(annotation.descriptor for annotation in _class_annotations(cf, label))


# ---------------------------------------------------------------------------
# Bytecode helpers


def _instruction_length(code: bytes, pc: int, label: str) -> int:
    if pc < 0 or pc >= len(code):
        raise HiltTransformError(f"{label}: instruction offset out of range: {pc}")
    op = code[pc]
    simple = {
        0x00: 1, 0x01: 1, 0x02: 1, 0x03: 1, 0x04: 1, 0x05: 1, 0x06: 1, 0x07: 1,
        0x08: 1, 0x09: 1, 0x0A: 1, 0x0B: 1, 0x0C: 1, 0x0D: 1, 0x0E: 1, 0x0F: 1,
        0x10: 2, 0x11: 3, 0x12: 2, 0x13: 3, 0x14: 3,
        0x15: 2, 0x16: 2, 0x17: 2, 0x18: 2, 0x19: 2,
        0x36: 2, 0x37: 2, 0x38: 2, 0x39: 2, 0x3A: 2,
        0x84: 3, 0xA9: 2,
        0x99: 3, 0x9A: 3, 0x9B: 3, 0x9C: 3, 0x9D: 3, 0x9E: 3,
        0x9F: 3, 0xA0: 3, 0xA1: 3, 0xA2: 3, 0xA3: 3, 0xA4: 3,
        0xA5: 3, 0xA6: 3, 0xA7: 3, 0xA8: 3,
        0xB2: 3, 0xB3: 3, 0xB4: 3, 0xB5: 3, 0xB6: 3, 0xB7: 3, 0xB8: 3,
        0xB9: 5, 0xBA: 5, 0xBB: 3, 0xBC: 2, 0xBD: 3, 0xC0: 3, 0xC1: 3,
        0xC5: 4, 0xC6: 3, 0xC7: 3, 0xC8: 5, 0xC9: 5,
    }
    if op in simple:
        return simple[op]
    if 0x1A <= op <= 0x35 or 0x3B <= op <= 0x83 or 0x85 <= op <= 0x98 or 0xAC <= op <= 0xB1 or op in (0xBE, 0xBF, 0xC2, 0xC3):
        return 1
    if op == 0xAA:  # tableswitch
        pad = (4 - ((pc + 1) % 4)) % 4
        base = pc + 1 + pad
        if base + 12 > len(code):
            raise HiltTransformError(f"{label}: truncated tableswitch at {pc}")
        default, low, high = struct.unpack_from(">iii", code, base)
        if high < low:
            raise HiltTransformError(f"{label}: invalid tableswitch bounds at {pc}")
        length = 1 + pad + 12 + 4 * (high - low + 1)
        if pc + length > len(code):
            raise HiltTransformError(f"{label}: truncated tableswitch at {pc}")
        return length
    if op == 0xAB:  # lookupswitch
        pad = (4 - ((pc + 1) % 4)) % 4
        base = pc + 1 + pad
        if base + 8 > len(code):
            raise HiltTransformError(f"{label}: truncated lookupswitch at {pc}")
        npairs = struct.unpack_from(">i", code, base + 4)[0]
        if npairs < 0:
            raise HiltTransformError(f"{label}: invalid lookupswitch at {pc}")
        length = 1 + pad + 8 + 8 * npairs
        if pc + length > len(code):
            raise HiltTransformError(f"{label}: truncated lookupswitch at {pc}")
        return length
    if op == 0xC4:  # wide
        if pc + 2 > len(code):
            raise HiltTransformError(f"{label}: truncated wide at {pc}")
        return 6 if code[pc + 1] == 0x84 else 4
    raise HiltTransformError(f"{label}: unknown bytecode opcode 0x{op:02x} at {pc}")


def _read_vti(reader: _Reader) -> tuple[int, int | None]:
    tag = reader.u1()
    if tag in (7, 8):
        return tag, reader.u2()
    if 0 <= tag <= 6:
        return tag, None
    raise HiltTransformError(f"{reader.label}: invalid verification type tag {tag}")


def _write_vti(tag: int, extra: int | None, delta: int) -> bytes:
    if tag in (7, 8):
        assert extra is not None
        value = extra + delta if tag == 8 else extra
        return bytes([tag]) + struct.pack(">H", value)
    return bytes([tag])


def _patch_stack_map_table(data: bytes, delta: int, label: str) -> bytes:
    reader = _Reader(data, label)
    count = reader.u2()
    frames = []
    first = True
    for _ in range(count):
        frame_type = reader.u1()
        if frame_type <= 63:
            frame = ["same", frame_type, None]
        elif frame_type <= 127:
            frame = ["same1", frame_type - 64, _read_vti(reader)]
        elif frame_type == 247:
            frame = ["same1", reader.u2(), _read_vti(reader)]
        elif 248 <= frame_type <= 250:
            frame = ["chop", reader.u2(), 251 - frame_type]
        elif frame_type == 251:
            frame = ["same", reader.u2(), None]
        elif 252 <= frame_type <= 254:
            offset = reader.u2()
            kinds = frame_type - 251
            frame = ["append", offset, [ _read_vti(reader) for _ in range(kinds) ]]
        elif frame_type == 255:
            offset = reader.u2()
            locals_count = reader.u2()
            locals_ = [_read_vti(reader) for _ in range(locals_count)]
            stack_count = reader.u2()
            stack = [_read_vti(reader) for _ in range(stack_count)]
            frame = ["full", offset, locals_, stack]
        else:
            raise HiltTransformError(f"{label}: invalid stack map frame type {frame_type}")
        if first:
            frame[1] += delta
            first = False
        frames.append(frame)
    if reader.pos != len(data):
        raise HiltTransformError(f"{label}: trailing stack map data")
    out = bytearray(struct.pack(">H", count))
    for frame in frames:
        kind, offset, extra = frame[0], frame[1], frame[2]
        if kind == "same":
            if 0 <= offset <= 63:
                out.append(offset)
            else:
                out.append(251)
                out += struct.pack(">H", offset)
        elif kind == "same1":
            tag, vti_extra = extra
            if 0 <= offset <= 63:
                out.append(64 + offset)
            else:
                out.append(247)
                out += struct.pack(">H", offset)
            out += _write_vti(tag, vti_extra, delta)
        elif kind == "chop":
            out.append(251 - extra)
            out += struct.pack(">H", offset)
        elif kind == "append":
            out.append(251 + len(extra))
            out += struct.pack(">H", offset)
            for tag, vti_extra in extra:
                out += _write_vti(tag, vti_extra, delta)
        elif kind == "full":
            out.append(255)
            out += struct.pack(">H", offset)
            out += struct.pack(">H", len(extra))
            for tag, vti_extra in extra:
                out += _write_vti(tag, vti_extra, delta)
            stack = frame[3]
            out += struct.pack(">H", len(stack))
            for tag, vti_extra in stack:
                out += _write_vti(tag, vti_extra, delta)
        else:
            raise HiltTransformError(f"{label}: internal stack map error")
    return bytes(out)


def _patch_line_number_table(data: bytes, delta: int, label: str) -> bytes:
    reader = _Reader(data, label)
    count = reader.u2()
    entries = [(reader.u2() + delta, reader.u2()) for _ in range(count)]
    if reader.pos != len(data):
        raise HiltTransformError(f"{label}: trailing line number data")
    out = bytearray(struct.pack(">H", count))
    for start_pc, line in entries:
        out += struct.pack(">HH", start_pc, line)
    return bytes(out)


def _patch_local_variable_table(data: bytes, delta: int, label: str) -> bytes:
    reader = _Reader(data, label)
    count = reader.u2()
    out = bytearray(struct.pack(">H", count))
    for _ in range(count):
        start_pc, length, name_idx, desc_idx, index = reader.u2(), reader.u2(), reader.u2(), reader.u2(), reader.u2()
        out += struct.pack(">HHHHH", start_pc + delta, length, name_idx, desc_idx, index)
    if reader.pos != len(data):
        raise HiltTransformError(f"{label}: trailing local variable data")
    return bytes(out)


def _transform_code(data: bytes, cp: _ConstantPool, label: str, *, old_super: str,
                    new_super: str, method_name: str, inject_on_receive: bool,
                    on_receive_ref: int | None) -> bytes:
    reader = _Reader(data, label + ":Code")
    max_stack = reader.u2()
    max_locals = reader.u2()
    code_length = reader.u4()
    code = bytearray(reader.bytes(code_length))
    exception_count = reader.u2()
    exception_table = []
    for _ in range(exception_count):
        exception_table.append([reader.u2(), reader.u2(), reader.u2(), reader.u2()])
    sub_attrs = _read_attributes(reader, cp)
    if reader.pos != len(data):
        raise HiltTransformError(f"{label}: trailing Code attribute data")

    visited_super_ctor = False
    pc = 0
    while pc < len(code):
        opcode = code[pc]
        length = _instruction_length(bytes(code), pc, label)
        if opcode == 0xB7:
            cp_index = struct.unpack_from(">H", code, pc + 1)[0]
            tag, owner, name, desc = cp.ref(cp_index)
            if owner == old_super:
                adapted = None
                if name != "<init>":
                    adapted = new_super
                elif method_name == "<init>" and not visited_super_ctor:
                    visited_super_ctor = True
                    adapted = new_super
                if adapted is not None:
                    replacement = cp.add_methodref(adapted, name, desc, interface=(tag == 11))
                    struct.pack_into(">H", code, pc + 1, replacement)
        pc += length

    delta = 0
    if inject_on_receive:
        if on_receive_ref is None:
            raise HiltTransformError(f"{label}: missing onReceive bridge reference")
        # 12 bytes preserve 4-byte alignment of tableswitch/lookupswitch padding.
        prefix = bytes([0x19, 0x00, 0x19, 0x01, 0x19, 0x02, 0xB7]) + struct.pack(">H", on_receive_ref) + b"\x00\x00\x00"
        delta = len(prefix)
        code = bytearray(prefix) + code
        max_stack = max(max_stack, 3)
        for entry in exception_table:
            for i in range(4):
                entry[i] += delta
        patched = []
        for attr in sub_attrs:
            if attr.name == "LineNumberTable":
                data = _patch_line_number_table(attr.data, delta, label)
            elif attr.name in ("LocalVariableTable", "LocalVariableTypeTable"):
                data = _patch_local_variable_table(attr.data, delta, label)
            elif attr.name == "StackMapTable":
                data = _patch_stack_map_table(attr.data, delta, label)
            else:
                data = attr.data
            patched.append(_Attr(attr.name_idx, attr.name, data))
        sub_attrs = patched

    out = bytearray()
    out += struct.pack(">HHI", max_stack, max_locals, len(code))
    out += code
    out += struct.pack(">H", len(exception_table))
    for entry in exception_table:
        out += struct.pack(">HHHH", *entry)
    out += _serialize_attributes(sub_attrs)
    return bytes(out)


def _transform_class_file(cf: _ClassFile, known_annotations: Mapping[str, frozenset[str]],
                          label: str) -> tuple[bytes, bool]:
    cp = cf.cp
    if not cf.super_class:
        raise HiltTransformError(f"{label}: entry point class has no superclass")
    old_super = cp.class_name(cf.super_class)
    package, _, simple = cf.name.rpartition("/")
    new_super = (package + "/" if package else "") + "Hilt_" + simple.replace("$", "_")
    cf.super_class = cp.add_class(new_super)

    for attr in cf.attrs:
        if attr.name == "Signature":
            if len(attr.data) != 2:
                raise HiltTransformError(f"{label}: malformed Signature attribute")
            old_index = struct.unpack(">H", attr.data)[0]
            old_signature = cp.utf8(old_index)
            new_signature = old_signature.replace(old_super, new_super, 1)
            attr.data = struct.pack(">H", cp.add_utf8(new_signature))

    injected = False
    for method in cf.methods:
        method_name = cp.utf8(method.name_idx)
        method_desc = cp.utf8(method.desc_idx)
        on_receive = method_name == "onReceive" and method_desc == "(Landroid/content/Context;Landroid/content/Intent;)V"
        inject = False
        on_receive_ref = None
        if on_receive:
            if new_super not in known_annotations:
                raise HiltTransformError(
                    f"{label}: generated base class for marker lookup is missing: {new_super}")
            if ON_RECEIVE_MARKER in known_annotations[new_super]:
                inject = True
                injected = True
                on_receive_ref = cp.add_methodref(new_super, "onReceive", method_desc)
        for attr in method.attrs:
            if attr.name == "Code":
                attr.data = _transform_code(
                    attr.data, cp, label, old_super=old_super, new_super=new_super,
                    method_name=method_name, inject_on_receive=inject, on_receive_ref=on_receive_ref)
    return _serialize_class(cf), injected


# ---------------------------------------------------------------------------
# Input enumeration and input fingerprints


def _list_input_classes(inputs: Sequence[Path]) -> list[tuple[str, bytes, str]]:
    """Return (source relative name, class bytes, label) for every .class input."""
    result = []
    for raw in inputs:
        path = Path(raw)
        if not path.exists():
            raise HiltTransformError(f"input does not exist: {path}")
        if path.is_dir():
            for current, dirs, names in os.walk(path, followlinks=False):
                dirs.sort()
                base = Path(current)
                for name in list(dirs) + names:
                    candidate = base / name
                    if candidate.is_symlink():
                        raise HiltTransformError(f"symbolic links are not supported in inputs: {candidate}")
                for name in sorted(names):
                    if not name.endswith(".class"):
                        continue
                    file = base / name
                    try:
                        data = file.read_bytes()
                    except OSError as exc:
                        raise HiltTransformError(f"cannot read class input: {file}") from exc
                    result.append((file.relative_to(path).as_posix(), data, str(file)))
        elif path.suffix == ".jar" or path.suffix == ".zip":
            try:
                with zipfile.ZipFile(path) as archive:
                    names = sorted(info.filename for info in archive.infolist()
                                   if not info.is_dir() and info.filename.endswith(".class"))
                    for name in names:
                        try:
                            data = archive.read(name)
                        except (OSError, zipfile.BadZipFile, RuntimeError) as exc:
                            raise HiltTransformError(f"cannot read class entry {name} from {path}") from exc
                        result.append((name, data, f"{path}!/{name}"))
            except (OSError, zipfile.BadZipFile) as exc:
                raise HiltTransformError(f"cannot read jar input: {path}") from exc
        elif path.is_file() and path.suffix == ".class":
            try:
                data = path.read_bytes()
            except OSError as exc:
                raise HiltTransformError(f"cannot read class input: {path}") from exc
            result.append((path.name, data, str(path)))
        else:
            raise HiltTransformError(f"unsupported input (expected class dir, jar, or .class): {path}")
    return result


def _hash_file(digest, file: Path, root: Path) -> None:
    digest.update(file.relative_to(root).as_posix().encode("utf-8") + b"\0")
    with file.open("rb") as stream:
        while block := stream.read(1024 * 1024):
            digest.update(block)


def _input_fingerprint(inputs: Sequence[Path], options: Mapping[str, object]) -> str:
    digest = hashlib.sha256()
    digest.update(json.dumps(options, sort_keys=True, separators=(",", ":")).encode("utf-8"))
    digest.update(b"\0inputs\0")
    ordered = sorted((Path(item) for item in inputs), key=lambda path: str(path.resolve()))
    for path in ordered:
        if not path.exists():
            raise HiltTransformError(f"input does not exist: {path}")
        digest.update(b"P" + str(path.resolve()).encode("utf-8") + b"\0")
        if path.is_dir():
            for current, dirs, names in os.walk(path, followlinks=False):
                dirs.sort()
                base = Path(current)
                for name in sorted(names):
                    file = base / name
                    if file.is_symlink():
                        raise HiltTransformError(f"symbolic links are not supported in inputs: {file}")
                    _hash_file(digest, file, path)
        elif path.is_file():
            _hash_file(digest, path, path.parent)
        else:
            raise HiltTransformError(f"unsupported input: {path}")
    return digest.hexdigest()


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _validate_output_path(output_dir: Path, inputs: Sequence[Path]) -> Path:
    raw = Path(os.path.abspath(os.fspath(output_dir)))
    if raw.is_symlink():
        raise HiltTransformError(f"output_dir must not be a symbolic link: {raw}")
    resolved = raw.resolve()
    if resolved.exists() and not resolved.is_dir():
        raise HiltTransformError(f"output_dir is not a directory: {resolved}")
    for item in inputs:
        source = Path(item).resolve()
        if resolved == source or source in resolved.parents or resolved in source.parents:
            raise HiltTransformError(f"output_dir overlaps an input path: {resolved} / {source}")
    return resolved


def _stage_directory(output_dir: Path) -> Path:
    output_dir.parent.mkdir(parents=True, exist_ok=True)
    return Path(tempfile.mkdtemp(prefix=f".{output_dir.name}.stage-", dir=output_dir.parent))


def _publish_directory(stage: Path, output_dir: Path) -> None:
    backup = None
    if output_dir.exists():
        backup = Path(tempfile.mkdtemp(prefix=f".{output_dir.name}.previous-", dir=output_dir.parent))
        backup.rmdir()
        os.replace(output_dir, backup)
    try:
        os.replace(stage, output_dir)
    except OSError:
        if backup is not None and backup.exists():
            os.replace(backup, output_dir)
        raise
    if backup is not None and backup.exists():
        shutil.rmtree(backup)


def _write_manifest(stage: Path, state: dict, files: Mapping[str, bytes]) -> None:
    manifest = {}
    for relative, data in files.items():
        target = stage / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        manifest[relative] = _sha256(data)
    state["outputs"] = manifest
    (stage / "state.json").write_text(
        json.dumps(state, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def _load_state(output_dir: Path, expected_kind: str, expected_fingerprint: str | None = None) -> dict | None:
    state_file = output_dir / "state.json"
    if not state_file.is_file():
        return None
    try:
        state = json.loads(state_file.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    if not isinstance(state, dict) or state.get("schema") != SCHEMA or state.get("kind") != expected_kind:
        return None
    if state.get("hilt_version") != HILT_VERSION:
        return None
    if expected_fingerprint is not None and state.get("fingerprint") != expected_fingerprint:
        return None
    outputs = state.get("outputs")
    if not isinstance(outputs, dict):
        return None
    for relative, digest in outputs.items():
        if not isinstance(relative, str) or not isinstance(digest, str):
            return None
        target = output_dir / relative
        if not target.is_file() or _sha256(target.read_bytes()) != digest:
            return None
    return state


# ---------------------------------------------------------------------------
# Aggregation (ComponentTreeDeps)


def _as_string_list(value) -> list[str]:
    if value is None:
        return []
    if isinstance(value, list):
        return [str(item) for item in value]
    return [str(value)]


def _class_name_dotted(internal: str) -> str:
    return internal.replace("/", ".")


def _descriptor_to_class_name(value: str) -> str:
    text = value
    if text.startswith("L") and text.endswith(";"):
        text = text[1:-1]
    return text.replace("/", ".").replace("$", ".")


def _split_canonical(name: str) -> tuple[str, str]:
    if "." in name:
        package, simple = name.rsplit(".", 1)
        return package, simple
    return "", name


def _render_annotation_member(name: str, values: Sequence[str], *, single_line: bool = False) -> list[str]:
    if not values:
        return []
    if single_line and len(values) == 1:
        return [f"    {name} = {values[0]}.class"]
    lines = [f"    {name} = {{"]
    for index, value in enumerate(values):
        suffix = "," if index + 1 < len(values) else ""
        lines.append(f"        {value}.class{suffix}")
    lines.append("    }")
    return lines


def _render_component_tree_source(class_name: str, members: Mapping[str, Sequence[str]]) -> tuple[str, str]:
    package, simple = _split_canonical(class_name)
    references = {COMPONENT_TREE_DEPS_ANNOTATION}
    for values in members.values():
        references.update(values)
    imports = sorted(
        name for name in references
        if _split_canonical(name)[0] != package
    )
    lines: list[str] = []
    if package:
        lines.append(f"package {package};")
        lines.append("")
    for imported in imports:
        lines.append(f"import {imported};")
    if imports:
        lines.append("")
    member_blocks = []
    for name in ("rootDeps", "defineComponentDeps", "aliasOfDeps", "aggregatedDeps",
                 "uninstallModulesDeps", "earlyEntryPointDeps"):
        values = list(members.get(name, []))
        if not values:
            continue
        rendered = _render_annotation_member(name, values, single_line=(name == "rootDeps"))
        if rendered:
            member_blocks.append(rendered)
    lines.append("@ComponentTreeDeps(")
    for block_index, block in enumerate(member_blocks):
        for line_index, line in enumerate(block):
            text = line
            if block_index + 1 < len(member_blocks) and line_index == len(block) - 1:
                if text.rstrip().endswith("}") or ".class" in text:
                    text = text + ","
            lines.append(text)
    lines.append(")")
    lines.append(f"public final class {simple} {{")
    lines.append("}")
    lines.append("")
    return class_name, "\n".join(lines)


def _render_processed_root_sentinel(root: str) -> tuple[str, str]:
    simple = "_" + root.replace(".", "_").replace("$", "_")
    class_name = f"{PROCESSED_ROOT_SENTINEL_PACKAGE}.{simple}"
    source = "\n".join([
        f"package {PROCESSED_ROOT_SENTINEL_PACKAGE};",
        "",
        "import dagger.hilt.internal.processedrootsentinel.ProcessedRootSentinel;",
        "",
        "@ProcessedRootSentinel(",
        f'    roots = "{root}"',
        ")",
        f"public final class {simple} {{",
        "}",
        "",
    ])
    return class_name, source


def _source_path(class_name: str) -> str:
    package, simple = _split_canonical(class_name)
    relative = simple.replace(".", "/") + ".java"
    prefix = package.replace(".", "/") if package else ""
    return f"component_trees/{prefix}/{relative}" if prefix else f"component_trees/{relative}"


def _collect_aggregation(inputs: Sequence[Path]):
    classes = _list_input_classes(inputs)
    parsed: dict[str, _ClassFile] = {}
    seen_sources: dict[str, str] = {}
    for relative, data, label in classes:
        cf = _parse_class(data, label)
        internal = cf.name
        if internal in seen_sources:
            raise HiltTransformError(f"duplicate class input: {internal} ({seen_sources[internal]} and {label})")
        seen_sources[internal] = label
        parsed[internal] = cf

    roots: dict[str, dict] = {}
    processed_roots: set[str] = set()
    define_components: set[str] = set()
    alias_deps: set[str] = set()
    aggregated_deps: dict[str, dict] = {}
    uninstall_deps: set[str] = set()
    early_entry_points: set[str] = set()

    for internal in sorted(parsed):
        cf = parsed[internal]
        label = internal
        fq_name = _class_name_dotted(internal)
        for annotation in _class_annotations(cf, label):
            desc = annotation.descriptor
            values = annotation.values
            if desc == AGGREGATED_ROOT:
                root = str(values.get("root", ""))
                if not root:
                    raise HiltTransformError(f"{label}: @AggregatedRoot is missing root")
                root_annotation = _descriptor_to_class_name(str(values.get("rootAnnotation", "")))
                roots[fq_name] = {
                    "fqName": fq_name,
                    "root": root,
                    "originatingRoot": str(values.get("originatingRoot", root)),
                    "rootAnnotation": root_annotation,
                }
            elif desc == PROCESSED_ROOT_SENTINEL:
                for root in _as_string_list(values.get("roots")):
                    if root:
                        processed_roots.add(root)
            elif desc == DEFINE_COMPONENT_CLASSES:
                define_components.add(fq_name)
            elif desc == ALIAS_OF_PROPAGATED_DATA:
                alias_deps.add(fq_name)
            elif desc == AGGREGATED_DEPS:
                replaces = _as_string_list(values.get("replaces"))
                test = values.get("test")
                if isinstance(test, str) and not test:
                    test = None
                aggregated_deps[fq_name] = {
                    "fqName": fq_name,
                    "replaces": replaces,
                    "test": test,
                    "module": first_or_none(_as_string_list(values.get("modules"))),
                    "entryPoint": first_or_none(_as_string_list(values.get("entryPoints"))),
                }
            elif desc == AGGREGATED_UNINSTALL_MODULES:
                uninstall_deps.add(fq_name)
            elif desc == AGGREGATED_EARLY_ENTRY_POINT:
                early_entry_points.add(fq_name)
    return {
        "roots": roots,
        "processedRoots": processed_roots,
        "defineComponents": define_components,
        "aliasOfDeps": alias_deps,
        "aggregatedDeps": aggregated_deps,
    }


def first_or_none(items: Sequence[str]):
    return items[0] if items else None


def aggregate_variant(inputs: Sequence[Path], output_dir: Path, *, force: bool = False) -> AggregateResult:
    """Aggregate Hilt production-variant metadata into ComponentTreeDeps sources."""
    inputs = tuple(Path(item) for item in inputs)
    if not inputs:
        raise HiltTransformError("at least one input directory or jar is required")
    output = _validate_output_path(output_dir, inputs)
    options = {"kind": "hilt_component_tree_deps", "hilt_version": HILT_VERSION, "schema": SCHEMA}
    fingerprint = _input_fingerprint(inputs, options)

    if not force:
        state = _load_state(output, "hilt_component_tree_deps", fingerprint)
        if state is not None:
            sources = tuple(output / relative for relative in sorted(state["outputs"]))
            return AggregateResult(
                output_dir=output,
                fingerprint=fingerprint,
                cached=True,
                component_tree_classes=tuple(state.get("component_tree_classes", [])),
                processed_roots=tuple(state.get("processed_roots", [])),
                sources=sources,
            )

    metadata = _collect_aggregation(inputs)
    aggregated_roots = metadata["roots"]
    active_roots = {
        fq_name: info for fq_name, info in aggregated_roots.items()
        if info["root"] not in metadata["processedRoots"]
    }
    if not aggregated_roots:
        active_roots = {}

    files: dict[str, bytes] = {}
    component_tree_classes: list[str] = []
    sentinel_roots: list[str] = []
    if active_roots:
        if len(active_roots) != 1:
            names = ", ".join(sorted(info["root"] for info in active_roots.values()))
            raise HiltTransformError(
                f"production variant requires exactly one AggregatedRoot, found {len(active_roots)}: {names}")
        root_info = next(iter(active_roots.values()))
        root_name = root_info["root"]
        root_package, root_simple = _split_canonical(root_name)
        root_simple = root_simple.replace("$", "_")
        tree_simple = root_simple + "_ComponentTreeDeps"
        tree_class = f"{root_package}.{tree_simple}" if root_package else tree_simple

        aggregated = sorted(
            fq_name for fq_name, info in metadata["aggregatedDeps"].items()
            if not info["replaces"]
        )
        members = {
            "rootDeps": [root_info["fqName"]],
            "defineComponentDeps": sorted(metadata["defineComponents"]),
            "aliasOfDeps": sorted(metadata["aliasOfDeps"]),
            "aggregatedDeps": aggregated,
            "uninstallModulesDeps": [],
            "earlyEntryPointDeps": [],
        }
        # Production ComponentTreeDepsIrCreator leaves uninstall/early sets empty.
        _, tree_source = _render_component_tree_source(tree_class, members)
        files[_source_path(tree_class)] = tree_source.encode("utf-8")
        component_tree_classes.append(tree_class)

        sentinel_class, sentinel_source = _render_processed_root_sentinel(root_name)
        files[_source_path(sentinel_class)] = sentinel_source.encode("utf-8")
        sentinel_roots.append(root_name)

    state = {
        "schema": SCHEMA,
        "kind": "hilt_component_tree_deps",
        "hilt_version": HILT_VERSION,
        "fingerprint": fingerprint,
        "inputs": [str(item.resolve()) for item in inputs],
        "component_tree_classes": component_tree_classes,
        "processed_roots": sentinel_roots,
        "counts": {
            "roots": len(active_roots),
            "defineComponents": len(metadata["defineComponents"]),
            "aliasOfDeps": len(metadata["aliasOfDeps"]),
            "aggregatedDeps": len(metadata["aggregatedDeps"]),
        },
    }
    stage = _stage_directory(output)
    try:
        _write_manifest(stage, state, files)
        _publish_directory(stage, output)
    finally:
        if stage.exists():
            shutil.rmtree(stage)

    sources = tuple(output / relative for relative in sorted(files))
    return AggregateResult(
        output_dir=output,
        fingerprint=fingerprint,
        cached=False,
        component_tree_classes=tuple(component_tree_classes),
        processed_roots=tuple(sentinel_roots),
        sources=sources,
    )


# ---------------------------------------------------------------------------
# Android entry point bytecode transform


def _scan_known_annotations(inputs: Sequence[Path]) -> dict[str, frozenset[str]]:
    known: dict[str, frozenset[str]] = {}
    for _, data, label in _list_input_classes(inputs):
        cf = _parse_class(data, label)
        known[cf.name] = _class_annotation_descriptors(cf, label)
    return known


def transform_entry_points(inputs: Sequence[Path], output_dir: Path, *,
                           marker_inputs: Sequence[Path] = (), force: bool = False) -> TransformResult:
    """Transform Hilt Android entry point classes into an isolated output tree."""
    inputs = tuple(Path(item) for item in inputs)
    marker_inputs = tuple(Path(item) for item in marker_inputs)
    if not inputs:
        raise HiltTransformError("at least one input directory or jar is required")
    output = _validate_output_path(output_dir, (*inputs, *marker_inputs))
    options = {"kind": "hilt_entry_point_transform", "hilt_version": HILT_VERSION, "schema": SCHEMA}
    fingerprint = _input_fingerprint((*inputs, *marker_inputs), options)

    if not force:
        state = _load_state(output, "hilt_entry_point_transform", fingerprint)
        if state is not None:
            class_count = len(state.get("classes", {}))
            return TransformResult(
                output_dir=output,
                fingerprint=fingerprint,
                cached=True,
                entry_points=int(state.get("entry_points", 0)),
                rewritten=0,
                reused=class_count,
                copied=0,
                on_receive_injected=int(state.get("on_receive_injected", 0)),
                outputs=tuple(output / relative for relative in sorted(state["outputs"])),
            )

    input_classes = _list_input_classes(inputs)
    marker_classes = _list_input_classes(marker_inputs) if marker_inputs else []
    parsed_inputs: dict[str, tuple[bytes, _ClassFile, str]] = {}
    known_annotations: dict[str, frozenset[str]] = {}
    for relative, data, label in input_classes:
        cf = _parse_class(data, label)
        if cf.name in parsed_inputs:
            raise HiltTransformError(f"duplicate class input: {cf.name} ({label})")
        parsed_inputs[cf.name] = (data, cf, label)
        known_annotations[cf.name] = _class_annotation_descriptors(cf, label)
    for _, data, label in marker_classes:
        cf = _parse_class(data, label)
        known_annotations[cf.name] = _class_annotation_descriptors(cf, label)

    previous = None
    if not force:
        previous = _load_state(output, "hilt_entry_point_transform")
    previous_classes = previous.get("classes", {}) if previous else {}
    previous_output_root = output

    files: dict[str, bytes] = {}
    class_state: dict[str, dict] = {}
    entry_points = 0
    rewritten = 0
    reused = 0
    copied = 0
    on_receive_injected = 0

    for internal in sorted(parsed_inputs):
        data, cf, label = parsed_inputs[internal]
        annotations = known_annotations[internal]
        is_entry = any(desc in ANDROID_ENTRY_POINT_DESCRIPTORS for desc in annotations)
        input_sha = _sha256(data)
        mode = {"entry": is_entry}
        if is_entry:
            package, _, simple = cf.name.rpartition("/")
            new_super = (package + "/" if package else "") + "Hilt_" + simple.replace("$", "_")
            mode["newSuper"] = new_super
            on_receive_modes = []
            for method in cf.methods:
                mname = cf.cp.utf8(method.name_idx)
                mdesc = cf.cp.utf8(method.desc_idx)
                if mname == "onReceive" and mdesc == "(Landroid/content/Context;Landroid/content/Intent;)V":
                    if new_super not in known_annotations:
                        raise HiltTransformError(
                            f"{label}: generated base class for marker lookup is missing: {new_super}")
                    on_receive_modes.append(ON_RECEIVE_MARKER in known_annotations[new_super])
            mode["onReceiveMarker"] = on_receive_modes

        relative = internal + ".class"
        previous_entry = previous_classes.get(relative)
        reusable = (
            not force and isinstance(previous_entry, dict)
            and previous_entry.get("input_sha256") == input_sha
            and previous_entry.get("mode") == mode
        )
        previous_bytes = None
        if reusable:
            previous_file = previous_output_root / "classes" / relative
            try:
                if previous_file.is_file():
                    candidate = previous_file.read_bytes()
                    if _sha256(candidate) == previous_entry.get("output_sha256"):
                        previous_bytes = candidate
                else:
                    reusable = False
            except OSError:
                reusable = False

        if reusable and previous_bytes is not None:
            files[relative] = previous_bytes
            reused += 1
            if is_entry:
                entry_points += 1
                if any(mode.get("onReceiveMarker", ())):
                    on_receive_injected += 1
            class_state[relative] = {
                "input_sha256": input_sha,
                "output_sha256": _sha256(previous_bytes),
                "mode": mode,
                "entry": is_entry,
                "on_receive_injected": bool(mode.get("onReceiveMarker", ())),
            }
            continue

        injected = False
        if is_entry:
            transformed_bytes, injected = _transform_class_file(cf, known_annotations, label)
            check = _parse_class(transformed_bytes, f"{label}:transformed")
            if check.name != internal:
                raise HiltTransformError(f"{label}: transformed class name mismatch")
            files[relative] = transformed_bytes
            rewritten += 1
            entry_points += 1
            if injected:
                on_receive_injected += 1
        else:
            files[relative] = data
            copied += 1
        class_state[relative] = {
            "input_sha256": input_sha,
            "output_sha256": _sha256(files[relative]),
            "mode": mode,
            "entry": is_entry,
            "on_receive_injected": injected,
        }

    state = {
        "schema": SCHEMA,
        "kind": "hilt_entry_point_transform",
        "hilt_version": HILT_VERSION,
        "fingerprint": fingerprint,
        "inputs": [str(item.resolve()) for item in inputs],
        "marker_inputs": [str(item.resolve()) for item in marker_inputs],
        "entry_points": entry_points,
        "on_receive_injected": on_receive_injected,
        "classes": class_state,
    }
    stage = _stage_directory(output)
    try:
        class_files = {f"classes/{relative}": data for relative, data in files.items()}
        _write_manifest(stage, state, class_files)
        _publish_directory(stage, output)
    finally:
        if stage.exists():
            shutil.rmtree(stage)

    output_relative = sorted(f"classes/{relative}" for relative in files)
    return TransformResult(
        output_dir=output,
        fingerprint=fingerprint,
        cached=False,
        entry_points=entry_points,
        rewritten=rewritten,
        reused=reused,
        copied=copied,
        on_receive_injected=on_receive_injected,
        outputs=tuple(output / relative for relative in output_relative),
    )
