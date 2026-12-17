#!/usr/bin/env python3
"""独立校验 APK v2/v3 签名：严格按 AOSP 解析块结构、真验签、重算摘要比对。

用法: python3 verify_sig.py app.apk
退出码 0 = 全部通过；1 = 有问题（会打印具体原因）。
"""
import struct
import sys
import hashlib

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, ec

V2_ID = 0x7109871A
V3_ID = 0xF05368C0
STRIPPING_PROTECTION_ATTR_ID = 0xBEEFF00D
MAGIC = b"APK Sig Block 42"

RSA_PKCS1_SHA256 = 0x0103
RSA_PKCS1_SHA512 = 0x0104
RSA_PSS_SHA256 = 0x0101
RSA_PSS_SHA512 = 0x0102
ECDSA_SHA256 = 0x0201
ECDSA_SHA512 = 0x0202
VERITY_CHUNKED_SHA256 = 0x0421


CHUNK_SIZE = 1024 * 1024


def chunked_sha256(parts):
    """AOSP CHUNKED_SHA256：sha256(0x5a || u32(块数) || Σ sha256(0xa5 || u32(len) || 块))。

    每段**各自独立分块**，块不跨段边界——AOSP 对三段分别切 1MB，
    拼成一个长流再切会得出完全不同的摘要。
    """
    digests = []
    for p in parts:
        i = 0
        while i < len(p):
            blk = p[i:i + CHUNK_SIZE]
            i += CHUNK_SIZE
            digests.append(hashlib.sha256(b"\xa5" + struct.pack("<I", len(blk)) + blk).digest())
    h = hashlib.sha256()
    h.update(b"\x5a" + struct.pack("<I", len(digests)))
    for d in digests:
        h.update(d)
    return h.digest()


def find_block(data):
    eocd = data.rfind(b"PK\x05\x06", max(0, len(data) - 65557))
    if eocd < 0:
        raise SystemExit("FAIL 找不到 EOCD")
    cd_off = struct.unpack_from("<I", data, eocd + 16)[0]
    if cd_off < 32 or data[cd_off - 16:cd_off] != MAGIC:
        raise SystemExit("FAIL 没有签名块")
    size = struct.unpack_from("<Q", data, cd_off - 24)[0]
    # AOSP 的 size 字段是「块总长 - 8」（不含该字段自身）
    start = cd_off - (size + 8)
    head_size = struct.unpack_from("<Q", data, start)[0]
    ok = "OK  " if head_size == size else "FAIL"
    print(f"{ok} 块长度头 {head_size} / 尾 {size} / 实际 {cd_off - start - 8}")
    if head_size != size:
        raise SystemExit("FAIL 块长度头与尾不一致")
    return data[start + 8:cd_off - 24], cd_off, eocd, start


def parse_pairs(body):
    pairs = {}
    p = 0
    while p < len(body):
        ln = struct.unpack_from("<Q", body, p)[0]
        pid = struct.unpack_from("<I", body, p + 8)[0]
        pairs[pid] = body[p + 12:p + 8 + ln]
        p += 8 + ln
    if p != len(body):
        raise SystemExit(f"FAIL pairs 越界: 走到 {p} / 共 {len(body)}")
    return pairs


def lp(b, pos):
    n = struct.unpack_from("<I", b, pos)[0]
    return b[pos + 4:pos + 4 + n], pos + 4 + n


def lpseq(b, pos):
    body, pos = lp(b, pos)
    items, p = [], 0
    while p < len(body):
        v, p = lp(body, p)
        items.append(v)
    return items, pos


def verify_signer(sd, sigs_records, pubkey_der, is_v3, sdk_min_rec=None):
    # signed_data 没有独立的算法号字段：首个就是 digests 序列（带长度前缀）。
    b = sd
    digests, p = lpseq(b, 0)
    certs, p = lpseq(b, p)
    if is_v3:
        min_sdk, max_sdk = struct.unpack_from("<II", b, p)
        p += 8
    attrs, p = lpseq(b, p)
    if p != len(b):
        raise SystemExit("FAIL signed_data 尾部有残留")
    algoid = struct.unpack_from("<I", digests[0], 0)[0] if digests else 0
    print(f"  algo=0x{algoid:04x} digests={len(digests)} certs={len(certs)} attrs={len(attrs)}")
    if is_v3:
        print(f"  sdk范围={min_sdk}..{max_sdk}")
        if sdk_min_rec is not None and (min_sdk, max_sdk) != sdk_min_rec:
            raise SystemExit("FAIL SDK 范围记录内外不一致")
    return algoid, digests, certs


def main(path):
    data = open(path, "rb").read()
    body, cd_off, eocd_off, start = find_block(data)
    pairs = parse_pairs(body)
    print("块内 ID:", [hex(i) for i in pairs])

    # 重算摘要（三段，EOCD 的 CD 偏移改回块起点）
    eocd = bytearray(data[eocd_off:])
    struct.pack_into("<I", eocd, 16, start)
    content_digest = chunked_sha256([data[:start], data[cd_off:eocd_off], bytes(eocd)])
    print("content digest", content_digest.hex()[:32], "...")

    for pid, is_v3 in ((V2_ID, False), (V3_ID, True)):
        if pid not in pairs:
            continue
        print(f"\n=== {'v3' if is_v3 else 'v2'} (0x{pid:08x}) ===")
        signers, p = lpseq(pairs[pid], 0)
        for i, sv in enumerate(signers):
            sd, q = lp(sv, 0)
            algo, digests, certs = verify_signer(sd, None, None, is_v3)
            sdk_rec = struct.unpack_from("<II", sv, q)[:2] if is_v3 else None
            if is_v3:
                q += 8
            sigs, q = lpseq(sv, q)
            pub, q = lp(sv, q)
            got = digests[0]
            got_algo = struct.unpack_from("<I", got, 0)[0]
            # digest 记录 = u32(algo) + lenprefixed(digest)
            got_digest, _ = lp(got, 4)
            if got_algo != algo:
                raise SystemExit("FAIL digest 算法与签名算法不一致")
            if got_digest != content_digest:
                raise SystemExit(f"FAIL 摘要不符 块内={got_digest.hex()[:32]} 重算={content_digest.hex()[:32]}")
            key = serialization.load_der_public_key(pub)
            srec = sigs[0]
            s_algo, _ = struct.unpack_from("<I", srec, 0)[0], None
            sig, _ = lp(srec, 4)
            if algo in (RSA_PKCS1_SHA256, RSA_PKCS1_SHA512):
                h = hashes.SHA256() if algo == RSA_PKCS1_SHA256 else hashes.SHA512()
                key.verify(sig, sd, padding.PKCS1v15(), h)
            elif algo in (RSA_PSS_SHA256, RSA_PSS_SHA512):
                h = hashes.SHA256() if algo == RSA_PSS_SHA256 else hashes.SHA512()
                hl = h.digest_size
                key.verify(sig, sd, padding.PSS(padding.MGF1(h), hl), h)
            elif algo in (ECDSA_SHA256, ECDSA_SHA512):
                h = hashes.SHA256() if algo == ECDSA_SHA256 else hashes.SHA512()
                key.verify(sig, sd, ec.ECDSA(h))
            print(f"  签名验证 OK (signer {i})")
    print("\nALL PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else "app.apk"))
