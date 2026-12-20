"""Lower javac record methods in parsed classes before DEX pool registration.

lower_records(class_objs) mutates matching ClassFile objects in place and returns
{"classes": changed_classes, "methods": rewritten_methods}. Repeated calls are
idempotent. Unsupported layouts and live uses of the Record base type fail
before any class is changed. Unused constant-pool entries are preserved.
"""

import struct

from . import classfile as CF
from .jvm2dex import split_instructions
from .lambda_synth import _Code


class RecordLoweringError(ValueError):
    pass


_SIGNATURES = {
    "toString": ("()Ljava/lang/String;", "Ljava/lang/String;", "areturn"),
    "hashCode": ("()I", "I", "ireturn"),
    "equals": ("(Ljava/lang/Object;)Z", "Z", "ireturn"),
}
_BOX = {
    "Z": "Boolean", "B": "Byte", "C": "Character", "S": "Short",
    "I": "Integer", "J": "Long", "F": "Float", "D": "Double",
}


class _Pool:
    def __init__(self, cp):
        self.cp = CF.ConstantPool(list(cp.entries))
        self.indices = {entry: i for i, entry in enumerate(cp.entries) if entry}

    def add(self, entry):
        found = self.indices.get(entry)
        if found is not None:
            return found
        if len(self.cp.entries) >= 65535:
            raise RecordLoweringError("record lowering exceeds constant-pool limit")
        index = len(self.cp.entries)
        self.cp.entries.append(entry)
        self.indices[entry] = index
        return index

    def utf8(self, value):
        return self.add((1, value))

    def classref(self, name):
        return self.add((7, self.utf8(name)))

    def string(self, value):
        return self.add((8, self.utf8(value)))

    def ref(self, tag, owner, name, descriptor):
        owner_index = self.classref(owner)
        nat = self.add((12, self.utf8(name), self.utf8(descriptor)))
        return self.add((tag, owner_index, nat))


class _Body(_Code):
    def __init__(self, locals_count):
        super().__init__(8, locals_count)
        self.labels = {}
        self.fixups = []

    def label(self, name):
        self.labels[name] = len(self.buf)

    def jump(self, opcode, target):
        offset = len(self.buf)
        self.op(opcode).u2(0)
        self.fixups.append((offset, target))

    def finish(self):
        for offset, target in self.fixups:
            distance = self.labels[target] - offset
            if not -32768 <= distance <= 32767:
                raise RecordLoweringError("record method exceeds branch range")
            struct.pack_into(">h", self.buf, offset + 1, distance)
        return CF.CodeAttribute(self.max_stack, self.max_locals,
                                bytes(self.buf), [], [])


def _components(obj, attribute):
    reader = CF.Reader(attribute.data)
    result = []
    for _ in range(reader.u2()):
        name = obj.cp.utf8(reader.u2())
        descriptor = obj.cp.utf8(reader.u2())
        for _ in range(reader.u2()):
            reader.u2()
            reader.bytes(reader.u4())
        field = next((field for field in obj.fields
                      if field.name == name and field.descriptor == descriptor), None)
        if field is None or field.access & 0x0008:
            raise RecordLoweringError(f"{obj.name}: missing instance record field {name}")
        result.append((name, descriptor))
    if reader.p != reader.n:
        raise RecordLoweringError(f"{obj.name}: malformed Record attribute")
    return result


def _simple_name(obj):
    for attribute in obj.attributes:
        if attribute.name != "InnerClasses":
            continue
        reader = CF.Reader(attribute.data)
        for _ in range(reader.u2()):
            inner, _, name, _ = (reader.u2() for _ in range(4))
            if inner == obj.this_class and name:
                return obj.cp.utf8(name)
    return obj.name.rsplit("/", 1)[-1]


def _object_site(obj, index):
    entry = obj.cp[index]
    if not entry or entry[0] != 18:
        return None
    handle, arguments = obj.bootstrap_methods[entry[1]]
    kind, reference = obj.cp.method_handle(handle)
    _, owner, name, _ = obj.cp.ref(reference)
    if owner != "java/lang/runtime/ObjectMethods":
        return None
    if kind != 6 or name != "bootstrap":
        raise RecordLoweringError(f"{obj.name}: unsupported ObjectMethods bootstrap")
    return arguments


def _validate_site(obj, method, instructions, index, arguments, components):
    signature = _SIGNATURES.get(method.name)
    if signature is None or method.descriptor != signature[0] or method.access & 0x0008:
        raise RecordLoweringError(f"{obj.name}: unsupported record method {method.name}")
    expected = ["aload_0"]
    if method.name == "equals":
        expected.append("aload_1")
    expected.extend(("invokedynamic", signature[2]))
    if [instruction.name for instruction in instructions] != expected:
        raise RecordLoweringError(f"{obj.name}.{method.name}: unsupported ObjectMethods body")
    call_name, descriptor = obj.cp.nat(obj.cp[index][2])
    params = "L" + obj.name + ";"
    if method.name == "equals":
        params += "Ljava/lang/Object;"
    if call_name != method.name or descriptor != "(" + params + ")" + signature[1]:
        raise RecordLoweringError(f"{obj.name}.{method.name}: inconsistent call descriptor")
    if len(arguments) != len(components) + 2:
        raise RecordLoweringError(f"{obj.name}: inconsistent record bootstrap arguments")
    if obj.cp.class_name(arguments[0]) != obj.name:
        raise RecordLoweringError(f"{obj.name}: inconsistent record bootstrap class")
    if obj.cp.string(arguments[1]) != ";".join(name for name, _ in components):
        raise RecordLoweringError(f"{obj.name}: inconsistent record component names")
    for argument, (name, descriptor) in zip(arguments[2:], components):
        kind, reference = obj.cp.method_handle(argument)
        tag, owner, field_name, field_descriptor = obj.cp.ref(reference)
        if (kind, tag, owner, field_name, field_descriptor) != \
                (1, 9, obj.name, name, descriptor):
            raise RecordLoweringError(f"{obj.name}: unsupported record component handle")


def _field(body, pool, owner, name, descriptor, receiver=0):
    body.op(0x2A + receiver, 0xB4).u2(pool.ref(9, owner, name, descriptor))


def _invoke(body, pool, opcode, owner, name, descriptor):
    body.op(opcode).u2(pool.ref(10, owner, name, descriptor))


def _to_string(obj, components, pool):
    body = _Body(1)
    builder = "java/lang/StringBuilder"
    body.op(0xBB).u2(pool.classref(builder)).op(0x59)
    _invoke(body, pool, 0xB7, builder, "<init>", "()V")

    def text(value):
        body.op(0x13).u2(pool.string(value))
        _invoke(body, pool, 0xB6, builder, "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;")

    text(_simple_name(obj) + "[")
    for i, (name, descriptor) in enumerate(components):
        text((", " if i else "") + name + "=")
        _field(body, pool, obj.name, name, descriptor)
        argument = "I" if descriptor in ("B", "S") else descriptor
        if argument.startswith(("L", "[")):
            argument = "Ljava/lang/Object;"
        _invoke(body, pool, 0xB6, builder, "append",
                "(" + argument + ")Ljava/lang/StringBuilder;")
    text("]")
    _invoke(body, pool, 0xB6, builder, "toString", "()Ljava/lang/String;")
    body.op(0xB0)
    return body.finish()


def _hash_code(obj, components, pool):
    body = _Body(1)
    body.op(0x03)
    for name, descriptor in components:
        body.op(0x10, 31, 0x68)
        _field(body, pool, obj.name, name, descriptor)
        if descriptor in _BOX:
            _invoke(body, pool, 0xB8, "java/lang/" + _BOX[descriptor],
                    "hashCode", "(" + descriptor + ")I")
        else:
            _invoke(body, pool, 0xB8, "java/util/Objects", "hashCode",
                    "(Ljava/lang/Object;)I")
        body.op(0x60)
    body.op(0xAC)
    return body.finish()


def _equals(obj, components, pool):
    body = _Body(3)
    own = pool.classref(obj.name)
    body.op(0x2A, 0x2B)
    body.jump(0xA5, "true")
    body.op(0x2B, 0xC1).u2(own)
    body.jump(0x99, "false")
    body.op(0x2B, 0xC0).u2(own).op(0x4D)
    for name, descriptor in components:
        for receiver in (0, 2):
            _field(body, pool, obj.name, name, descriptor, receiver)
            if descriptor in ("F", "D"):
                wrapper, method, result = ("Float", "floatToIntBits", "I") \
                    if descriptor == "F" else ("Double", "doubleToLongBits", "J")
                _invoke(body, pool, 0xB8, "java/lang/" + wrapper, method,
                        "(" + descriptor + ")" + result)
        if descriptor.startswith(("L", "[")):
            _invoke(body, pool, 0xB8, "java/util/Objects", "equals",
                    "(Ljava/lang/Object;Ljava/lang/Object;)Z")
            body.jump(0x99, "false")
        elif descriptor in ("J", "D"):
            body.op(0x94)
            body.jump(0x9A, "false")
        else:
            body.jump(0xA0, "false")
    body.label("true")
    body.op(0x04, 0xAC)
    body.label("false")
    body.op(0x03, 0xAC)
    return body.finish()


def _uses_record(value):
    return value == "java/lang/Record" or "Ljava/lang/Record;" in value


def _check_record_dependencies(obj):
    def check(value, location):
        if _uses_record(value):
            raise RecordLoweringError(
                f"{obj.name}: unsupported java.lang.Record dependency in {location}: {value}")

    for field in obj.fields:
        check(field.descriptor, f"field {field.name}")
    for method in obj.methods:
        check(method.descriptor, f"method {method.name}")
    if not any(entry and entry[0] == 1 and _uses_record(entry[1])
               for entry in obj.cp.entries):
        return
    record = obj.super_name == "java/lang/Record" and any(
        attr.name == "Record" for attr in obj.attributes)

    def reference(index, location, seen, constructor=False):
        if index in seen:
            return
        seen.add(index)
        entry = obj.cp[index]
        tag = entry[0]
        if tag == 7:
            check(obj.cp.class_name(index), location)
        elif tag in (9, 10, 11):
            _, owner, name, descriptor = obj.cp.ref(index)
            if not (constructor and tag == 10 and owner == "java/lang/Record"
                    and name == "<init>" and descriptor == "()V"):
                check(owner, location)
            check(descriptor, location)
        elif tag == 15:
            reference(obj.cp.method_handle(index)[1], location, seen)
        elif tag == 16:
            check(obj.cp.method_type(index), location)
        elif tag in (17, 18):
            check(obj.cp.nat(entry[2])[1], location)
            handle, arguments = obj.bootstrap_methods[entry[1]]
            for argument in (handle, *arguments):
                reference(argument, location, seen)

    for method in obj.methods:
        code = method.attr("Code")
        if code is None:
            continue
        for instruction in split_instructions(code.code):
            opcode = instruction.name
            if opcode == "ldc":
                index = instruction.args[0]
            elif opcode in ("ldc_w", "ldc2_w", "getstatic", "putstatic", "getfield",
                            "putfield", "invokevirtual", "invokespecial", "invokestatic",
                            "invokeinterface", "invokedynamic", "new", "anewarray",
                            "checkcast", "instanceof", "multianewarray"):
                index = struct.unpack_from(">H", instruction.args)[0]
            else:
                continue
            location = f"method {method.name}{method.descriptor} pc={instruction.pc} {opcode}"
            constructor = record and method.name == "<init>" and opcode == "invokespecial"
            reference(index, location, set(), constructor)


def _signature_superclass(value):
    position = 0

    def peek():
        return value[position:position + 1]

    def take(expected):
        nonlocal position
        if peek() != expected:
            raise ValueError("invalid class Signature syntax")
        position += 1

    def identifier():
        nonlocal position
        start = position
        while position < len(value) and value[position] not in ".;[/<>:":
            position += 1
        if position == start:
            raise ValueError("missing class Signature identifier")

    def arguments():
        nonlocal position
        take("<")
        count = 0
        while peek() != ">":
            if peek() == "*":
                position += 1
            else:
                if peek() in ("+", "-"):
                    position += 1
                reference()
            count += 1
        if not count:
            raise ValueError("empty class Signature type arguments")
        take(">")

    def class_type():
        take("L")
        identifier()
        while peek() == "/":
            take("/")
            identifier()
        if peek() == "<":
            arguments()
        while peek() == ".":
            take(".")
            identifier()
            if peek() == "<":
                arguments()
        take(";")

    def reference():
        nonlocal position
        if peek() == "L":
            class_type()
        elif peek() == "T":
            take("T")
            identifier()
            take(";")
        elif peek() == "[":
            take("[")
            if peek() and peek() in "BCDFIJSZ":
                position += 1
            else:
                reference()
        else:
            raise ValueError("invalid class Signature reference type")

    if peek() == "<":
        take("<")
        count = 0
        while peek() != ">":
            identifier()
            take(":")
            if peek() in ("L", "T", "["):
                reference()
            while peek() == ":":
                take(":")
                reference()
            count += 1
        if not count:
            raise ValueError("empty class Signature type parameters")
        take(">")
    start = position
    class_type()
    end = position
    while position < len(value):
        class_type()
    return start, end


def _class_attributes(obj, pool):
    signatures = [attribute for attribute in obj.attributes if attribute.name == "Signature"]
    if not signatures:
        return obj.attributes
    if len(signatures) != 1 or len(signatures[0].data) != 2:
        raise RecordLoweringError(f"{obj.name}: invalid record Signature attribute")
    attribute = signatures[0]
    try:
        index = struct.unpack(">H", attribute.data)[0]
        if not 0 < index < len(obj.cp.entries):
            raise ValueError("invalid Signature constant index")
        value = obj.cp.utf8(index)
        start, end = _signature_superclass(value)
    except (ValueError, IndexError, TypeError, RecursionError) as error:
        raise RecordLoweringError(f"{obj.name}: malformed record Signature: {error}") from error
    if value[start:end] != "Ljava/lang/Record;":
        raise RecordLoweringError(f"{obj.name}: unexpected record Signature superclass: {value[start:end]}")
    value = value[:start] + "Ljava/lang/Object;" + value[end:]
    replacement = CF.Attribute("Signature", struct.pack(">H", pool.utf8(value)))
    return [replacement if item is attribute else item for item in obj.attributes]


def _plan(obj, attribute):
    if not obj.access & 0x0010:
        raise RecordLoweringError(f"{obj.name}: record class must be final")
    components = _components(obj, attribute)
    pool = _Pool(obj.cp)
    attributes = _class_attributes(obj, pool)
    replacements = []
    for method in obj.methods:
        code = method.attr("Code")
        if code is None:
            continue
        instructions = None
        for instruction in split_instructions(code.code):
            if instruction.name != "invokedynamic":
                continue
            index = struct.unpack_from(">H", instruction.args)[0]
            arguments = _object_site(obj, index)
            if arguments is None:
                continue
            if instructions is None:
                instructions = split_instructions(code.code)
            _validate_site(obj, method, instructions, index, arguments, components)
            if code.exception_table:
                raise RecordLoweringError(f"{obj.name}.{method.name}: unexpected handlers")
            generate = {"toString": _to_string, "hashCode": _hash_code, "equals": _equals}
            lowered = generate[method.name](obj, components, pool)
            replacements.append((method, [lowered if attr is code else attr
                                          for attr in method.attributes]))
    superclass = pool.classref("java/lang/Object")
    for i, entry in enumerate(pool.cp.entries):
        if not entry or entry[0] not in (10, 11):
            continue
        _, owner, name, descriptor = pool.cp.ref(i)
        if owner == "java/lang/Record" and name == "<init>" and descriptor == "()V":
            pool.cp.entries[i] = (entry[0], superclass, entry[2])
    return obj, pool.cp, superclass, replacements, attributes


def lower_records(class_objs):
    class_objs = list(class_objs)
    for obj in class_objs:
        try:
            _check_record_dependencies(obj)
        except RecordLoweringError:
            raise
        except (ValueError, IndexError, KeyError, EOFError, struct.error, TypeError) as error:
            raise RecordLoweringError(f"{obj.name}: malformed record dependency: {error}") from error
    plans = []
    for obj in class_objs:
        attribute = next((attr for attr in obj.attributes if attr.name == "Record"), None)
        if attribute is None or obj.super_name != "java/lang/Record":
            continue
        try:
            plans.append(_plan(obj, attribute))
        except RecordLoweringError:
            raise
        except (ValueError, IndexError, KeyError, EOFError, struct.error) as error:
            raise RecordLoweringError(f"{obj.name}: malformed record: {error}") from error
    for obj, cp, superclass, replacements, attributes in plans:
        obj.cp = cp
        obj.super_class = superclass
        obj.attributes = attributes
        for method, attributes in replacements:
            method.attributes = attributes
    return {"classes": len(plans), "methods": sum(len(plan[3]) for plan in plans)}
