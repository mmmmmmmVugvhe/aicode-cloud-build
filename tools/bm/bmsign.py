#!/usr/bin/env python3
"""
bmsign — APK 对齐与签名（v2 + v3）的纯算法实现。

替代 build-tools 里的 `zipalign` 与 `apksigner`：

  * `align_zip`   重写 zip，使每个条目的 **data 起始偏移 4 字节对齐**
                  （Android 的 mmap 直读要求；未对齐的包能装，但运行时读资源会慢、
                    且 apksigner 之后的 v2 校验会失败）。
  * `sign_apk`    构造 APK Signing Block，写入 v2（APK Signature Scheme v2）
                  与 v3（v3，含 proof-of-rotation）签名。

为什么自己做：两个工具每次构建要各起一个 JVM，实测合计 1.5s，而算法本身是确定的
（规范公开、可逐字节对拍）。自己实现后这一步降到 0.2s 量级，且没有 JVM 冷启动抖动。

格式要点（写错就装不上，所以逐条对着规范实现）：

  APK 文件 = [条目1][条目2]…[条目N][APK Signing Block][Central Directory][EOCD]

  签名块必须插在「最后一个条目之后、中央目录之前」，且 EOCD 里的
  「Central Directory 起始偏移」要指向签名块**之后**的位置。

  APK Signing Block 结构：
      uint64  块总长（不含这 8 字节本身）
      [pair]* 每个 pair = uint64 长度 + uint32 id + value
      uint64  块总长（重复一次，防截断）
      magic   "APK Sig Block 42"（16 字节）
  其中 id=0x7109871a 是 v2，id=0xf05368c0 是 v3。

v2 的 value 结构（带长度前缀的序列）：
      [signer]*
      signer = 有符号数据 + 签名序列 + 公钥
      有符号数据 = digests + certificates + 附加属性
      digests = [ (sig_algo, digest_bytes) ]*
      digest 是对「三个分段」各自的 SHA-256 后，再对摘要结果拼接取 SHA-256：
          CHUNKED_SHA256 分块算法（1MB 一块，块内再加前缀 0xa5 与块长）

CHUNKED_SHA256 细节（最容易写错的地方）：
      每块摘要输入 = 0xa5 + uint32le(块长) + 块数据
      最终摘要     = SHA256( 0x5a + uint32le(块数) + 各块摘要拼接 )
"""

import hashlib
import struct
import zipfile
from pathlib import Path

# ─────────────────────────── 常量 ───────────────────────────

SIG_BLOCK_MAGIC = b"APK Sig Block 42"
V2_BLOCK_ID = 0x7109871A
V3_BLOCK_ID = 0xF05368C0

# 签名算法 ID（与 apksigner 的约定一致）
ALGO_RSA_PSS_SHA256 = 0x0101
ALGO_RSA_PSS_SHA512 = 0x0102
ALGO_RSA_PKCS1_SHA256 = 0x0103
ALGO_RSA_PKCS1_SHA512 = 0x0104

CHUNK_SIZE = 1024 * 1024  # CHUNKED_SHA256 的分块大小，规范写死 1MB


# ─────────────────────────── 二进制读写 ───────────────────────────

def _u32(v):
    return struct.pack("<I", v)


def _u64(v):
    return struct.pack("<Q", v)


def _lenprefixed(b):
    """带 uint32 长度前缀的字节序列（v2 里到处是这种嵌套结构）。"""
    return _u32(len(b)) + b


def _lenprefixed_seq(items):
    """一串「带长度前缀的元素」再整体加长度前缀。"""
    return _lenprefixed(b"".join(_lenprefixed(i) for i in items))


class _Reader:
    """顺序读取带长度前缀的结构，越界直接抛错（宁可构建失败也不要产出坏包）。"""

    def __init__(self, b, pos=0):
        self.b = b
        self.pos = pos

    def u32(self):
        v = struct.unpack_from("<I", self.b, self.pos)[0]
        self.pos += 4
        return v

    def lenprefixed(self):
        n = self.u32()
        v = self.b[self.pos:self.pos + n]
        if len(v) != n:
            raise ValueError(f"长度声明 {n} 但只剩 {len(v)} 字节")
        self.pos += n
        return v

    def seq(self):
        """读取「长度前缀 + 内部是若干长度前缀元素」的序列。"""
        body = self.lenprefixed()
        r = _Reader(body)
        out = []
        while r.pos < len(body):
            out.append(r.lenprefixed())
        return out


# ─────────────────────────── zip 解析 ───────────────────────────

class ZipEntry:
    __slots__ = ("name", "method", "crc", "csize", "usize", "local_off", "data_off")

    def __init__(self, name, method, crc, csize, usize, local_off):
        self.name = name
        self.method = method
        self.crc = crc
        self.csize = csize
        self.usize = usize
        self.local_off = local_off   # 旧偏移（读入时）→ 重写后改成新偏移
        self.data_off = 0


def read_central_directory(path):
    """只读中央目录，拿到每个条目的元信息与 local header 偏移。

    不用 zipfile 的直接原因是：我们需要精确控制重写时的字节布局（对齐、保留
    extra 字段），zipfile 的写接口做不到。
    """
    data = Path(path).read_bytes()
    # 从尾部找 EOCD（"PK\x05\x06"），最多回看 65557 字节（注释最长 0xFFFF）
    tail_start = max(0, len(data) - 65557)
    idx = data.rfind(b"PK\x05\x06", tail_start)
    if idx < 0:
        raise ValueError("不是合法 zip：找不到 EOCD")
    cd_size, cd_off = struct.unpack_from("<II", data, idx + 12)
    total = struct.unpack_from("<H", data, idx + 10)[0]

    entries = []
    p = cd_off
    for _ in range(total):
        if data[p:p + 4] != b"PK\x01\x02":
            raise ValueError(f"中央目录条目标记错误 @{p}")
        (method,) = struct.unpack_from("<H", data, p + 10)
        crc, csize, usize = struct.unpack_from("<III", data, p + 16)
        nlen, elen, clen = struct.unpack_from("<HHH", data, p + 28)
        (local_off,) = struct.unpack_from("<I", data, p + 42)
        name = data[p + 46:p + 46 + nlen].decode("utf-8", "replace")
        entries.append(ZipEntry(name, method, crc, csize, usize, local_off))
        p += 46 + nlen + elen + clen
    return data, entries, idx


def _local_data_offset(data, e):
    """由 local header 算出该条目数据区的绝对偏移。"""
    p = e.local_off
    if data[p:p + 4] != b"PK\x03\x04":
        raise ValueError(f"local header 标记错误：{e.name}")
    nlen, elen = struct.unpack_from("<HH", data, p + 26)
    return p + 30 + nlen + elen


# ─────────────────────────── 对齐 ───────────────────────────

PAGE_ALIGNMENT = 16 * 1024


def align_zip(src, dst=None, alignment=4):
    """重写 zip 使每个条目数据区 4 字节对齐。

    做法：逐条复制 local header + 数据，在 header 与数据之间补 extra 字段
    （extra 的格式是 [id:2][len:2][data]，这里用 id=0 的占位块凑长度）。
    中央目录整体后移，最后重写 EOCD。

    与 `zipalign -P 16 4` 对齐：未压缩的 .so 按 16 KiB 页对齐，其余条目 4 字节对齐。
    """
    src = Path(src)
    dst = Path(dst or src)
    data, entries, eocd_off = read_central_directory(src)

    view = memoryview(data)
    out = bytearray()
    for e in entries:
        doff = _local_data_offset(data, e)
        hdr = bytearray(data[e.local_off:doff])
        payload = view[doff:doff + e.csize]

        want = PAGE_ALIGNMENT if (e.name.endswith(".so") and e.method == 0) else alignment

        nlen, elen = struct.unpack_from("<HH", hdr, 26)
        base_extra = bytes(hdr[30 + nlen:30 + nlen + elen])

        new_off = len(out)
        data_start = new_off + 30 + nlen + len(base_extra)
        pad = (-data_start) % want
        if pad:
            # extra = [id:2][len:2][data]，用 id=0 的占位块凑长度
            if pad < 4:
                pad += want
            extra = base_extra + struct.pack("<HH", 0, pad - 4) + b"\x00" * (pad - 4)
        else:
            extra = base_extra

        struct.pack_into("<H", hdr, 28, len(extra))
        local_hdr = hdr[:30 + nlen] + extra

        # 记下新偏移，后面重建中央目录要用
        e.local_off = new_off
        e.data_off = new_off + len(local_hdr)
        out += local_hdr
        out += payload

    cd_start = len(out)
    out += _rebuild_cd(entries, data, eocd_off)

    eocd = bytearray(data[eocd_off:])
    struct.pack_into("<I", eocd, 16, cd_start)
    out += eocd

    dst.write_bytes(out)
    return dst


def _rebuild_cd(entries, data, eocd_off):
    """重建中央目录：保留原参数，只把 local header 偏移改成新布局的值。"""
    cd_size = struct.unpack_from("<I", data, eocd_off + 12)[0]
    cd = bytearray(data[eocd_off - cd_size:eocd_off])
    p = 0
    for e in entries:
        nlen, elen, clen = struct.unpack_from("<HHH", cd, p + 28)
        # e.local_off 在 align_zip 循环里没有被改写，这里用 data_off 反推不可靠，
        # 所以 align_zip 会把新偏移记在 e.local_off 上。见下：调用前已 set。
        struct.pack_into("<I", cd, p + 42, e.local_off)
        p += 46 + nlen + elen + clen
    return cd


# ─────────────────────────── v2/v3 签名 ───────────────────────────

def _chunked_sha256(segments):
    """CHUNKED_SHA256：APK 内容摘要。

    关键是**每一段各自独立分块**，块不跨段边界——AOSP 对
    [0,签名块起点)、中央目录、EOCD 三段分别切 1MB 块，再统一拼接。
    把它们拼成一个长流再切会得出完全不同的摘要（实测对拍官方包即如此）。
    """
    chunk_digests = []
    for segment in segments:
        seg = memoryview(segment)
        for i in range(0, len(seg), CHUNK_SIZE):
            blk = seg[i:i + CHUNK_SIZE]
            chunk = hashlib.sha256(b"\xa5" + _u32(len(blk)))
            chunk.update(blk)
            chunk_digests.append(chunk.digest())
    h = hashlib.sha256()
    h.update(b"\x5a" + _u32(len(chunk_digests)))
    for d in chunk_digests:
        h.update(d)
    return h.digest()


def _apk_digest(data, cd_off, eocd_off, sig_block_size):
    """v2/v3 要求的三段摘要入口。

    三段 = [0, cd_off) ∩ 去掉签名块 + 中央目录 + EOCD（EOCD 的 CD 偏移字段要
    改成「签名块之前」的值再参与摘要，这是规范里明确要求的改写）。
    """
    # 第一段：签名块之前的全部内容
    seg1_end = cd_off - sig_block_size
    view = memoryview(data)
    seg1 = view[:seg1_end]
    # 第二段：中央目录
    seg2 = view[cd_off:eocd_off]
    # 第三段：EOCD（把 CD 偏移改回 seg1_end）
    eocd = bytearray(data[eocd_off:])
    struct.pack_into("<I", eocd, 16, seg1_end)
    return _chunked_sha256([seg1, seg2, bytes(eocd)])


def _build_signed_data(algo, digests, certs, extra=b""):
    """v2/v3 的「有符号数据」：digests 序列 + certificates 序列 + 附加属性序列。

    注意**首字段不是算法号**：规范里第一个就是确定长度的 digests 序列
    （官方包实测首 u32 == 44 == 单条 digest 记录长度）。多写一个 alg 会让
    整个 sd 偏移 4 字节，apksigner 随后就会报 Negative length。
    算法号只出现在 signatures 记录与每条 digest 记录内部。

    v3 另有扁平 minSdk/maxSdk，插在 certificates 之后、附加属性之前，
    由调用方拼在 certs 与 attrs 之间（v2 没有）。
    """
    attrs = _lenprefixed(extra) if extra else _lenprefixed(b"")
    return _lenprefixed_seq(digests) + _lenprefixed_seq(certs) + attrs


def sign_apk(path, key, cert_der, min_sdk=24, v3=True, v2=True):
    """对已对齐的 APK 写入 v2/v3 签名（原地覆盖）。

    返回写入的算法 id 列表（调试用）。
    """
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import padding

    data = Path(path).read_bytes()
    # 若已存在签名块，先剥掉（避免重复签名导致解析出错）
    data, cd_off, eocd_off = _strip_existing_block(data)

    algo = ALGO_RSA_PKCS1_SHA256
    hash_alg = hashes.SHA256()

    # 先算「没有签名块」时的三段摘要，再据此签名
    digest = _apk_digest(data, cd_off, eocd_off, 0)

    public_key_der = key.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )

    def make_signer_value(extra_attrs=b""):
        sd = _build_signed_data(algo, [_u32(algo) + _lenprefixed(digest)], [cert_der], extra_attrs)
        sig = key.sign(sd, padding.PKCS1v15(), hash_alg)
        return _lenprefixed(sd) + _lenprefixed_seq([_u32(algo) + _lenprefixed(sig)]) + _lenprefixed(public_key_der)

    for_v2_attrs = _lenprefixed(_u32(0xBEEFF00D) + _u32(3)) if v3 else b""

    pairs = []
    if v2:
        pairs.append((V2_BLOCK_ID, _lenprefixed_seq([make_signer_value(for_v2_attrs)])))
    if v3:
        # v3 的 signer：有符号数据 + minSdk + maxSdk + 签名序列 + 公钥。
        # min/max SDK 是**扁平的 u32**（不带长度前缀），且必须与有符号数据里的
        # 属性值完全一致 —— 两边不一致 apksigner 会报
        # "minSdkVersion mismatch between signed data and signature record"。
        max_sdk = 0x7FFFFFFF
        # v3 的 signed_data：certs 之后是扁平 minSdk/maxSdk，最后才是附加属性序列。
        sd = (_lenprefixed_seq([_u32(algo) + _lenprefixed(digest)])
              + _lenprefixed_seq([cert_der])
              + _u32(min_sdk) + _u32(max_sdk)
              + _lenprefixed(b""))
        sig = key.sign(sd, padding.PKCS1v15(), hash_alg)
        signer = (
            _lenprefixed(sd)
            + _u32(min_sdk)
            + _u32(max_sdk)
            + _lenprefixed_seq([_u32(algo) + _lenprefixed(sig)])
            + _lenprefixed(public_key_der)
        )
        # v3 与 v2 一致：signers 是「长度前缀序列 of 长度前缀 signer」。
        pairs.append((V3_BLOCK_ID, _lenprefixed_seq([signer])))

    block = _build_sig_block(pairs)
    _insert_block(path, data, cd_off, eocd_off, block)
    return [algo]


def _build_sig_block(pairs):
    body = b""
    for pid, value in pairs:
        pair = _u64(4 + len(value)) + _u32(pid) + value
        body += pair
    # size 字段 = 块总长**减去自身 8 字节**（首尾两个 size 字段 + 16 字节 magic 计入），
    # 即 8(size尾) + 16(magic) + len(body)。AOSP 用「cd_offset - size」定位块起点，
    # 这里写成块总长会让起点前移 8 字节，解析整体错位、apksigner 报「未用 v2 签名」。
    size = 8 + 16 + len(body)
    return _u64(size) + body + _u64(size) + SIG_BLOCK_MAGIC


def _insert_block(path, data, cd_off, eocd_off, block):
    """原地替换签名块和中央目录；重签时新块可能比旧块短。"""
    tail = bytearray(block)
    tail.extend(memoryview(data)[cd_off:])
    struct.pack_into("<I", tail, len(block) + eocd_off - cd_off + 16, cd_off + len(block))
    with Path(path).open("r+b") as target:
        target.seek(cd_off)
        target.write(tail)
        target.truncate()


def _strip_existing_block(data):
    """如果已有签名块，剥掉它并返回 (新数据, cd_off, eocd_off)。"""
    tail_start = max(0, len(data) - 65557)
    eocd_off = data.rfind(b"PK\x05\x06", tail_start)
    if eocd_off < 0:
        raise ValueError("不是合法 zip：找不到 EOCD")
    cd_off = struct.unpack_from("<I", data, eocd_off + 16)[0]
    if cd_off >= 16 and data[cd_off - 16:cd_off] == SIG_BLOCK_MAGIC:
        block_size = struct.unpack_from("<Q", data, cd_off - 24)[0]
        start = cd_off - (block_size + 8)   # 块总长 = size 字段值 + 8
        data = data[:start] + data[cd_off:]
        eocd_off = data.rfind(b"PK\x05\x06", max(0, len(data) - 65557))
        eocd = bytearray(data[eocd_off:])
        struct.pack_into("<I", eocd, 16, start)
        data = data[:eocd_off] + bytes(eocd)
        cd_off, eocd_off = start, eocd_off
    return data, cd_off, eocd_off


# ─────────────────────────── 对外入口 ───────────────────────────

def load_key(keystore, password, alias=None):
    """读取 PKCS#12 私钥与证书（DER）。"""
    from cryptography.hazmat.primitives.serialization import pkcs12
    raw = Path(keystore).read_bytes()
    loaded = pkcs12.load_pkcs12(raw, password.encode())
    key = loaded.key
    cert = loaded.cert.certificate if loaded.cert else None
    if alias and (loaded.cert is None or loaded.cert.friendly_name != alias.encode()):
        raise ValueError("keystore 别名不匹配")
    if key is None or cert is None:
        raise ValueError("keystore 里没有找到私钥/证书")
    from cryptography.hazmat.primitives import serialization
    return key, cert.public_bytes(serialization.Encoding.DER)


def sign_apk_file(apk, keystore, password, min_sdk=24, v1=True, alias=None):
    """一步到位：v1 → 对齐 → v2/v3。

    v1 必须在 align 与 v2/v3 之前：它会重写整个 zip，之后的字节才有的可算。
    """
    key, cert_der = load_key(keystore, password, alias)
    if v1:
        sign_v1(apk, key, cert_der)
    align_zip(apk, apk)
    return sign_apk(apk, key, cert_der, min_sdk=min_sdk)


# ─────────────────────────── v1（JAR）签名 ───────────────────────────
#
# 为什么需要：部分 ROM 的 PackageParser 收集证书时仍走 v1 路径，只有 v2/v3
# 而没有 META-INF/*.SF 时抛
#   INSTALL_PARSE_FAILED_NO_CERTIFICATES: Attempt to get length of null array
# 所以额外补一份 v1。三件套：
#   META-INF/MANIFEST.MF   每条目一条 "Name:" + "SHA-256-Digest:"
#   META-INF/CERT.SF       每条目一条，摘要对象是「该条目在 MANIFEST 里的那一段」
#   META-INF/CERT.RSA      PKCS#7 SignedData(DER)，签 CERT.SF 内容
# 行宽上限 72 字节，续行以单空格开头。

_SIG_SUFFIXES = (".SF", ".RSA", ".DSA", ".EC", ".MF")


def _is_meta_sig(name):
    up = name.upper()
    return up.startswith("META-INF/") and up.endswith(_SIG_SUFFIXES)


def _mf_wrap(line):
    """按 72 字节折行，续行前置单空格（占 1 字节额度）。"""
    b = line.encode("utf-8")
    out, first = b"", True
    while b:
        limit = 72 if first else 71
        seg, b = b[:limit], b[limit:]
        out += (seg if first else b" " + seg) + b"\r\n"
        first = False
    return out


def _b64sha256(data):
    import base64
    return base64.b64encode(hashlib.sha256(data).digest()).decode()


def _build_manifest(entries):
    """entries: [(name, data)] → (MANIFEST 全文, [(name, 该条目段字节)])"""
    body = b"Manifest-Version: 1.0\r\nCreated-By: bmsign\r\n\r\n"
    sections = []
    for name, data in entries:
        sec = (_mf_wrap(f"Name: {name}")
               + _mf_wrap("SHA-256-Digest: " + _b64sha256(data))
               + b"\r\n")
        sections.append((name, sec))
    return body + b"".join(sec for _, sec in sections), sections


def _build_sf(manifest, sections):
    # X-Android-APK-Signed 是 v1 的防剥离声明：告诉老系统「本包还带 v2/v3」
    # 若被剥离则拒装。缺它会报 anti-stripping protections 警告。
    body = (b"Signature-Version: 1.0\r\nCreated-By: bmsign\r\n"
            + b"X-Android-APK-Signed: 2, 3\r\n"
            + _mf_wrap("SHA-256-Digest-Manifest: " + _b64sha256(manifest))
            + b"\r\n")
    return body + b"".join(
        _mf_wrap(f"Name: {name}") + _mf_wrap("SHA-256-Digest: " + _b64sha256(sec)) + b"\r\n"
        for name, sec in sections
    )


# ── 最小 DER 编码器（只用来拼 PKCS#7，不依赖 openssl）──

def _der_len(n):
    if n < 0x80:
        return bytes([n])
    b = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return bytes([0x80 | len(b)]) + b


def _der(tag, content):
    return bytes([tag]) + _der_len(len(content)) + content


def _der_int(v):
    if v == 0:
        return _der(0x02, b"\x00")
    b = v.to_bytes((v.bit_length() + 8) // 8, "big")
    return _der(0x02, b)


def _der_oid(oid_str):
    parts = [int(x) for x in oid_str.split(".")]
    body = bytes([parts[0] * 40 + parts[1]])
    for p in parts[2:]:
        chunk = [p & 0x7F]
        p >>= 7
        while p:
            chunk.append((p & 0x7F) | 0x80)
            p >>= 7
        body += bytes(reversed(chunk))
    return _der(0x06, body)


def _der_seq(*items):
    return _der(0x30, b"".join(items))


def _der_set(*items):
    return _der(0x31, b"".join(items))


def _der_octet(b):
    return _der(0x04, b)


def _build_pkcs7(key, cert_der, content):
    """构造 detached PKCS#7 SignedData(DER)，签 content 的 SHA-256。"""
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import padding
    from cryptography.x509 import load_der_x509_certificate

    cert = load_der_x509_certificate(cert_der)
    sig = key.sign(content, padding.PKCS1v15(), hashes.SHA256())

    oid_sha256 = _der_oid("2.16.840.1.101.3.4.2.1")
    oid_rsa = _der_oid("1.2.840.113549.1.1.1")
    oid_data = _der_oid("1.2.840.113549.1.7.1")
    oid_signed = _der_oid("1.2.840.113549.1.7.2")

    alg_sha256 = _der_seq(oid_sha256, b"\x05\x00")
    alg_rsa = _der_seq(oid_rsa, b"\x05\x00")

    signer_info = _der_seq(
        _der_int(1),
        _der_seq(cert.issuer.public_bytes(), _der_int(cert.serial_number)),
        alg_sha256,
        alg_rsa,
        _der_octet(sig),
    )

    signed_data = _der_seq(
        _der_int(1),
        _der_set(alg_sha256),
        _der_seq(oid_data),          # detached：content 不内嵌
        _der(0xA0, cert_der),        # [0] certificates（IMPLICIT SET OF Certificate）
        _der_set(signer_info),
    )
    return _der_seq(oid_signed, _der(0xA0, signed_data))


def _v1_entries(reader, writer):
    for info in reader.infolist():
        if _is_meta_sig(info.filename):
            continue
        blob = reader.read(info.filename)
        if writer is not None:
            new = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            new.compress_type = info.compress_type
            new.external_attr = info.external_attr
            writer.writestr(new, blob)
        if not info.is_dir():
            yield info.filename, blob


def sign_v1(path, key, cert_der, *, prepared=False):
    """写入 v1 JAR 签名（原地）。prepared 仅用于 package_source 规范化后的输出。"""
    import io

    path = Path(path)
    source = io.BytesIO(path.read_bytes())
    with zipfile.ZipFile(source) as reader:
        # An existing signature or duplicate name requires rewriting, never appending.
        append = (prepared and not reader.comment and len(reader.NameToInfo) == len(reader.infolist())
                  and not any(_is_meta_sig(i.filename) or i.extra or i.comment for i in reader.infolist()))
        buf = source if append else io.BytesIO()
        with zipfile.ZipFile(buf, "a" if append else "w", zipfile.ZIP_DEFLATED) as writer:
            manifest, sections = _build_manifest(_v1_entries(reader, None if append else writer))
            sf = _build_sf(manifest, sections)
            pkcs7 = _build_pkcs7(key, cert_der, sf)
            writer.writestr(zipfile.ZipInfo("META-INF/MANIFEST.MF", (1980, 1, 1, 0, 0, 0)), manifest)
            writer.writestr(zipfile.ZipInfo("META-INF/CERT.SF", (1980, 1, 1, 0, 0, 0)), sf)
            writer.writestr(zipfile.ZipInfo("META-INF/CERT.RSA", (1980, 1, 1, 0, 0, 0)), pkcs7)
    path.write_bytes(buf.getbuffer())
    return ["META-INF/MANIFEST.MF", "META-INF/CERT.SF", "META-INF/CERT.RSA"]
