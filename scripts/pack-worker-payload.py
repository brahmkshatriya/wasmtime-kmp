#!/usr/bin/env python3
"""Compress a native wasmtime-kmp-worker binary with LZ4 block format and emit a C source payload."""
from __future__ import annotations

import argparse
import hashlib
import struct
from pathlib import Path


def lz4_compress_block(data: bytes) -> bytes:
    n = len(data)
    if n == 0:
        return b""
    out = bytearray()
    ht_size = 1 << 16
    ht_mask = ht_size - 1
    ht = [-1] * ht_size

    mv = memoryview(data)
    anchor = 0
    pos = 0
    limit = n - 12

    def emit_len(val: int) -> None:
        while val >= 255:
            out.append(255)
            val -= 255
        out.append(val)

    while pos < limit:
        seq = struct.unpack_from("<I", mv, pos)[0]
        h = ((seq * 2654435761) >> 16) & ht_mask
        ref = ht[h]
        ht[h] = pos
        if ref < 0 or pos - ref > 65535 or mv[ref : ref + 4] != mv[pos : pos + 4]:
            pos += 1
            continue

        # Extend match length
        match_len = 4
        max_match = n - pos - 5
        while match_len + 8 <= max_match and mv[ref + match_len : ref + match_len + 8] == mv[pos + match_len : pos + match_len + 8]:
            match_len += 8
        while match_len < max_match and data[ref + match_len] == data[pos + match_len]:
            match_len += 1

        lit_len = pos - anchor
        ml_code = match_len - 4
        token = ((15 if lit_len >= 15 else lit_len) << 4) | (15 if ml_code >= 15 else ml_code)
        out.append(token)
        if lit_len >= 15:
            emit_len(lit_len - 15)
        if lit_len > 0:
            out.extend(mv[anchor:pos])
        offset = pos - ref
        out.append(offset & 0xFF)
        out.append((offset >> 8) & 0xFF)
        if ml_code >= 15:
            emit_len(ml_code - 15)

        pos += match_len
        anchor = pos
        if pos < limit:
            prev = pos - 2
            seq2 = struct.unpack_from("<I", mv, prev)[0]
            ht[((seq2 * 2654435761) >> 16) & ht_mask] = prev

    # Last literals
    last_lit = n - anchor
    token = (15 if last_lit >= 15 else last_lit) << 4
    out.append(token)
    if last_lit >= 15:
        emit_len(last_lit - 15)
    if last_lit > 0:
        out.extend(mv[anchor:n])
    return bytes(out)


def lz4_decompress_block(src: bytes, raw_len: int) -> bytes:
    dst = bytearray()
    ip = 0
    n = len(src)
    while ip < n:
        token = src[ip]
        ip += 1
        lit_len = token >> 4
        if lit_len == 15:
            while ip < n:
                b = src[ip]
                ip += 1
                lit_len += b
                if b != 255:
                    break
        dst.extend(src[ip : ip + lit_len])
        ip += lit_len
        if ip >= n:
            break
        offset = src[ip] | (src[ip + 1] << 8)
        ip += 2
        match_len = (token & 0x0F) + 4
        if (token & 0x0F) == 15:
            while ip < n:
                b = src[ip]
                ip += 1
                match_len += b
                if b != 255:
                    break
        start = len(dst) - offset
        for i in range(match_len):
            dst.append(dst[start + i])
    if len(dst) != raw_len:
        raise SystemExit(f"LZ4 round-trip size mismatch: got {len(dst)}, expected {raw_len}")
    return bytes(dst)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("input_binary", type=Path)
    parser.add_argument("output_c", type=Path)
    parser.add_argument("--ext", default="")
    args = parser.parse_args()

    raw = args.input_binary.read_bytes()
    if not raw:
        raise SystemExit(f"Worker binary is empty: {args.input_binary}")
    sha = hashlib.sha256(raw).hexdigest()
    compressed = lz4_compress_block(raw)
    if lz4_decompress_block(compressed, len(raw)) != raw:
        raise SystemExit("LZ4 round-trip verification failed!")

    args.output_c.parent.mkdir(parents=True, exist_ok=True)
    with args.output_c.open("w", encoding="utf-8") as f:
        f.write("#include <stddef.h>\n#include <stdint.h>\n\n")
        f.write("const uint8_t wasmtime_kmp_worker_payload_lz4[] = {\n")
        for i in range(0, len(compressed), 16):
            chunk = compressed[i : i + 16]
            f.write("  " + ",".join(str(b) for b in chunk) + ",\n")
        f.write("};\n")
        f.write(f"const size_t wasmtime_kmp_worker_payload_lz4_len = {len(compressed)}ULL;\n")
        f.write(f"const size_t wasmtime_kmp_worker_payload_raw_len = {len(raw)}ULL;\n")
        f.write(f'const char wasmtime_kmp_worker_payload_sha256[] = "{sha}";\n')
        f.write(f'const char wasmtime_kmp_worker_payload_ext[] = "{args.ext}";\n')

    ratio = (len(compressed) * 100.0) / len(raw)
    print(f"Packed worker payload {args.input_binary.name}: {len(raw)//1024} KiB -> {len(compressed)//1024} KiB LZ4 ({ratio:.1f}%), sha256={sha[:16]}")


if __name__ == "__main__":
    main()
