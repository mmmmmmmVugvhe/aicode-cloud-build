"""JVM declaration annotations and defaults mapped to DEX encoded annotations."""

import struct

from .classfile import Reader
from .dexfmt import parse_method_desc, uleb


class AnnotationError(ValueError):
    pass


_DECLARATIONS = (("RuntimeVisibleAnnotations", 1), ("RuntimeInvisibleAnnotations", 0))
_PARAMETERS = (("RuntimeVisibleParameterAnnotations", 1),
               ("RuntimeInvisibleParameterAnnotations", 0))
_DEFAULT_TYPE = "Ldalvik/annotation/AnnotationDefault;"


def _attribute(member, name):
    found = [attribute for attribute in member.attributes if attribute.name == name]
    if len(found) > 1:
        raise AnnotationError(f"Duplicate {name} attribute")
    return found[0] if found else None


def _entry(cp, index, tag):
    if not 0 < index < len(cp.entries):
        raise AnnotationError(f"Invalid annotation constant index: {index}")
    entry = cp.entries[index]
    if entry is None or entry[0] != tag:
        raise AnnotationError(f"Annotation constant #{index} must have tag {tag}")
    return entry[1]


def _utf8(cp, index):
    return _entry(cp, index, 1)


def _descriptor(value, *, reference=False):
    position = 0
    while position < len(value) and value[position] == "[":
        position += 1
    suffix = value[position:]
    if suffix.startswith("L") and suffix.endswith(";"):
        name = suffix[1:-1]
        valid = bool(name) and not any(char in name for char in ".;[<>")
    else:
        valid = len(suffix) == 1 and suffix in "BCDFIJSZV" and not (position and suffix == "V")
    if reference and (position or not value.startswith("L")):
        valid = False
    if not valid:
        raise AnnotationError(f"Invalid annotation type descriptor: {value}")
    return value


def _annotation(reader, cp):
    descriptor = _descriptor(_utf8(cp, reader.u2()), reference=True)
    elements = []
    names = set()
    for _ in range(reader.u2()):
        name = _utf8(cp, reader.u2())
        if not name or name in names:
            raise AnnotationError(f"Duplicate or empty annotation element: {name}")
        names.add(name)
        elements.append((name, _value(reader, cp)))
    return descriptor, tuple(elements)


def _value(reader, cp):
    tag = chr(reader.u1())
    if tag in "BCISZ":
        value = _entry(cp, reader.u2(), 3)
        bounds = {"B": (-128, 127), "C": (0, 65535), "I": (-(1 << 31), (1 << 31) - 1),
                  "S": (-32768, 32767), "Z": (0, 1)}
        low, high = bounds[tag]
        if not low <= value <= high:
            raise AnnotationError(f"Annotation {tag} value out of range: {value}")
    elif tag in "JFD":
        value = _entry(cp, reader.u2(), {"J": 5, "F": 4, "D": 6}[tag])
        if tag == "J" and value >= 1 << 63:
            value -= 1 << 64
    elif tag == "s":
        value = _utf8(cp, reader.u2())
    elif tag == "c":
        value = _descriptor(_utf8(cp, reader.u2()))
    elif tag == "e":
        value = (_descriptor(_utf8(cp, reader.u2()), reference=True), _utf8(cp, reader.u2()))
        if not value[1]:
            raise AnnotationError("Empty annotation enum constant")
    elif tag == "@":
        value = _annotation(reader, cp)
    elif tag == "[":
        value = tuple(_value(reader, cp) for _ in range(reader.u2()))
    else:
        raise AnnotationError(f"Unsupported annotation element tag: {tag!r}")
    return tag, value


def _read(attribute, parse):
    reader = Reader(attribute.data)
    result = parse(reader)
    if reader.p != reader.n:
        raise AnnotationError(f"Trailing data in {attribute.name}")
    return result


def _declarations(cf, member):
    result = []
    for name, visibility in _DECLARATIONS:
        attribute = _attribute(member, name)
        if attribute is not None:
            values = _read(attribute, lambda reader: tuple(
                _annotation(reader, cf.cp) for _ in range(reader.u2())))
            result.extend((visibility, descriptor, elements) for descriptor, elements in values)
    return tuple(result)


def _parameters(cf, method):
    count = len(parse_method_desc(method.descriptor)[1])
    slots = [[] for _ in range(count)]
    for name, visibility in _PARAMETERS:
        attribute = _attribute(method, name)
        if attribute is None:
            continue

        def parse(reader):
            size = reader.u1()
            if size > count or (size != count and method.name != "<init>"):
                raise AnnotationError(f"Parameter annotation count {size} differs from descriptor count {count}")
            parameters = [() for _ in range(count - size)]
            for _ in range(size):
                parameters.append(tuple((visibility, *_annotation(reader, cf.cp))
                                        for _ in range(reader.u2())))
            return parameters

        for target, values in zip(slots, _read(attribute, parse)):
            target.extend(values)
    return tuple(tuple(values) for values in slots)


def _unique(annotations):
    types = [annotation[1] for annotation in annotations]
    if len(types) != len(set(types)):
        raise AnnotationError("Duplicate annotation type in declaration")


def collect(cf, pool):
    try:
        class_annotations = list(_declarations(cf, cf))
        fields = [(field, _declarations(cf, field)) for field in cf.fields]
        methods = []
        parameters = []
        defaults = []
        for member in (cf, *cf.fields):
            if any(_attribute(member, name) is not None for name, _ in _PARAMETERS) or \
                    _attribute(member, "AnnotationDefault") is not None:
                raise AnnotationError("Method-only annotation attribute on class or field")
        for method in cf.methods:
            methods.append((method, _declarations(cf, method)))
            parameters.append((method, _parameters(cf, method)))
            attribute = _attribute(method, "AnnotationDefault")
            if attribute is not None:
                if not cf.access & 0x2000 or parse_method_desc(method.descriptor)[1]:
                    raise AnnotationError("AnnotationDefault requires an annotation element method")
                defaults.append((method.name, _read(attribute, lambda reader: _value(reader, cf.cp))))
        if defaults:
            nested = ("L" + cf.name + ";", tuple(defaults))
            class_annotations.append((2, _DEFAULT_TYPE, (("value", ("@", nested)),)))
        groups = [tuple(class_annotations), *(values for _, values in fields + methods),
                  *(values for _, slots in parameters for values in slots)]
        for values in groups:
            _unique(values)
            for annotation in values:
                register(pool, annotation[1:])
        return tuple(class_annotations), fields, methods, parameters
    except AnnotationError as error:
        raise AnnotationError(f"Invalid annotations in {cf.name}: {error}") from error
    except (IndexError, KeyError, ValueError, TypeError, EOFError, struct.error, RecursionError) as error:
        raise AnnotationError(f"Invalid annotations in {cf.name}: {error}") from error


def register(pool, annotation):
    descriptor, elements = annotation
    pool.add_type(descriptor)
    for name, value in elements:
        pool.add_string(name)
        _register_value(pool, value)


def _register_value(pool, element):
    tag, value = element
    if tag == "s":
        pool.add_string(value)
    elif tag == "c":
        pool.add_type(value)
    elif tag == "e":
        descriptor, name = value
        pool.add_field(descriptor, name, descriptor)
    elif tag == "@":
        register(pool, value)
    elif tag == "[":
        for item in value:
            _register_value(pool, item)


def _unsigned(tag, value):
    size = max(1, (value.bit_length() + 7) // 8)
    return bytes([tag | ((size - 1) << 5)]) + value.to_bytes(size, "little")


def _encoded_value(pool, element):
    tag, value = element
    formats = {"B": (0x00, "b"), "S": (0x02, "h"), "C": (0x03, "H"),
               "I": (0x04, "i"), "J": (0x06, "q"), "F": (0x10, "I"), "D": (0x11, "Q")}
    if tag in formats:
        dex_tag, fmt = formats[tag]
        payload = struct.pack("<" + fmt, value)
        return bytes([dex_tag | ((len(payload) - 1) << 5)]) + payload
    if tag == "Z":
        return bytes([0x1f | (value << 5)])
    if tag == "s":
        return _unsigned(0x17, pool.str_idx[value])
    if tag == "c":
        return _unsigned(0x18, pool.type_idx[value])
    if tag == "e":
        descriptor, name = value
        return _unsigned(0x1b, pool.field_idx[(descriptor, name, descriptor)])
    if tag == "@":
        return b"\x1d" + _encoded_annotation(pool, value)
    if tag == "[":
        return b"\x1c" + uleb(len(value)) + b"".join(_encoded_value(pool, item) for item in value)
    raise AnnotationError(f"Unsupported annotation value: {tag}")


def _encoded_annotation(pool, annotation):
    descriptor, elements = annotation
    elements = sorted(elements, key=lambda element: pool.str_idx[element[0]])
    return (uleb(pool.type_idx[descriptor]) + uleb(len(elements)) +
            b"".join(uleb(pool.str_idx[name]) + _encoded_value(pool, value) for name, value in elements))


def encode(pool, annotation):
    visibility, descriptor, elements = annotation
    return bytes([visibility]) + _encoded_annotation(pool, (descriptor, elements))
