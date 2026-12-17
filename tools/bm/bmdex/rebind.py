"""Rebind mapped Dalvik bytecode from provisional pool indices to frozen indices."""

import copy
import struct

from . import bytecode_check
from . import dop as D


_TYPE_OPS = {
    D.CONST_CLASS, D.CHECK_CAST, D.INSTANCE_OF, D.NEW_INSTANCE, D.NEW_ARRAY,
    D.FILLED_NEW_ARRAY, D.FILLED_NEW_ARRAY_RANGE,
}
_FIELD_OPS = frozenset(range(D.IGET, D.SPUT_SHORT + 1))
_METHOD_OPS = frozenset((*range(D.INVOKE_VIRTUAL, D.INVOKE_INTERFACE + 1),
                         *range(D.INVOKE_VIRTUAL_RANGE, D.INVOKE_INTERFACE_RANGE + 1)))


def index_maps(pool):
    old = {
        "string": {index: value for value, index in pool.strings.items()},
        "type": {index: value for value, index in pool.types.items()},
        "field": {index: value for value, index in pool.fields.items()},
        "method": {index: value for value, index in pool.methods.items()},
    }
    new = {
        "string": pool.str_idx,
        "type": pool.type_idx,
        "field": pool.field_idx,
        "method": pool.method_idx,
    }
    return old, new


def _kind(opcode):
    if opcode in (D.CONST_STRING, D.CONST_STRING_JUMBO):
        return "string"
    if opcode in _TYPE_OPS:
        return "type"
    if opcode in _FIELD_OPS:
        return "field"
    if opcode in _METHOD_OPS:
        return "method"
    return None


def rebind_mapped(mapped, old_maps, new_maps):
    code = bytearray(mapped.insns)
    decoded = bytecode_check.decode_insns(code)
    if decoded is None:
        return None
    for offset, opcode, raw in decoded:
        kind = _kind(opcode)
        if kind is None:
            continue
        if len(raw) < 4:
            return None
        if opcode == D.CONST_STRING_JUMBO:
            if len(raw) < 6:
                return None
            old_index = struct.unpack_from("<I", raw, 2)[0]
        else:
            old_index = struct.unpack_from("<H", raw, 2)[0]
        entity = old_maps[kind].get(old_index)
        if entity is None:
            return None
        new_index = new_maps[kind].get(entity)
        if new_index is None:
            return None
        if opcode == D.CONST_STRING_JUMBO:
            if new_index <= 0xFFFF or new_index > 0xFFFFFFFF:
                return None
            struct.pack_into("<I", code, offset * 2 + 2, new_index)
        else:
            if new_index > 0xFFFF:
                return None
            struct.pack_into("<H", code, offset * 2 + 2, new_index)
    result = copy.copy(mapped)
    result.insns = bytes(code)
    rows = []
    for row in getattr(mapped, "exception_table", ()) or ():
        if len(row) != 7:
            return None
        start, end, handler, old_index, start_addr, end_addr, handler_addr = row
        if old_index is not None:
            entity = old_maps["type"].get(old_index)
            new_index = new_maps["type"].get(entity)
            if new_index is None or new_index > 0xFFFF:
                return None
            row = (start, end, handler, new_index, start_addr, end_addr, handler_addr)
        rows.append(row)
    result.exception_table = rows
    return result
