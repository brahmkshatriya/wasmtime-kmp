#include "wasmtime_kmp_internal.h"

typedef struct wasmtime_kmp_sha256 {
    uint32_t state[8];
} wasmtime_kmp_sha256_t;

static uint32_t sha256_rotr(uint32_t value, unsigned shift) {
    return (value >> shift) | (value << (32 - shift));
}

static void sha256_transform(wasmtime_kmp_sha256_t *sha, const uint8_t block[64]) {
    static const uint32_t k[64] = {
        0x428a2f98U,0x71374491U,0xb5c0fbcfU,0xe9b5dba5U,0x3956c25bU,0x59f111f1U,0x923f82a4U,0xab1c5ed5U,
        0xd807aa98U,0x12835b01U,0x243185beU,0x550c7dc3U,0x72be5d74U,0x80deb1feU,0x9bdc06a7U,0xc19bf174U,
        0xe49b69c1U,0xefbe4786U,0x0fc19dc6U,0x240ca1ccU,0x2de92c6fU,0x4a7484aaU,0x5cb0a9dcU,0x76f988daU,
        0x983e5152U,0xa831c66dU,0xb00327c8U,0xbf597fc7U,0xc6e00bf3U,0xd5a79147U,0x06ca6351U,0x14292967U,
        0x27b70a85U,0x2e1b2138U,0x4d2c6dfcU,0x53380d13U,0x650a7354U,0x766a0abbU,0x81c2c92eU,0x92722c85U,
        0xa2bfe8a1U,0xa81a664bU,0xc24b8b70U,0xc76c51a3U,0xd192e819U,0xd6990624U,0xf40e3585U,0x106aa070U,
        0x19a4c116U,0x1e376c08U,0x2748774cU,0x34b0bcb5U,0x391c0cb3U,0x4ed8aa4aU,0x5b9cca4fU,0x682e6ff3U,
        0x748f82eeU,0x78a5636fU,0x84c87814U,0x8cc70208U,0x90befffaU,0xa4506cebU,0xbef9a3f7U,0xc67178f2U,
    };
    uint32_t w[64];
    for (size_t i = 0; i < 16; i++) {
        size_t o = i * 4;
        w[i] = ((uint32_t) block[o] << 24) | ((uint32_t) block[o + 1] << 16)
            | ((uint32_t) block[o + 2] << 8) | block[o + 3];
    }
    for (size_t i = 16; i < 64; i++) {
        uint32_t s0 = sha256_rotr(w[i - 15], 7) ^ sha256_rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
        uint32_t s1 = sha256_rotr(w[i - 2], 17) ^ sha256_rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    uint32_t a=sha->state[0], b=sha->state[1], c=sha->state[2], d=sha->state[3];
    uint32_t e=sha->state[4], f=sha->state[5], g=sha->state[6], h=sha->state[7];
    for (size_t i = 0; i < 64; i++) {
        uint32_t s1 = sha256_rotr(e,6) ^ sha256_rotr(e,11) ^ sha256_rotr(e,25);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t t1 = h + s1 + ch + k[i] + w[i];
        uint32_t s0 = sha256_rotr(a,2) ^ sha256_rotr(a,13) ^ sha256_rotr(a,22);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t t2 = s0 + maj;
        h=g; g=f; f=e; e=d+t1; d=c; c=b; b=a; a=t1+t2;
    }
    sha->state[0]+=a; sha->state[1]+=b; sha->state[2]+=c; sha->state[3]+=d;
    sha->state[4]+=e; sha->state[5]+=f; sha->state[6]+=g; sha->state[7]+=h;
}

static void sha256_digest(const uint8_t *data, size_t size, uint8_t out[32]) {
    wasmtime_kmp_sha256_t sha = {{
        0x6a09e667U,0xbb67ae85U,0x3c6ef372U,0xa54ff53aU,
        0x510e527fU,0x9b05688cU,0x1f83d9abU,0x5be0cd19U,
    }};
    size_t offset = 0;
    while (size - offset >= 64) {
        sha256_transform(&sha, data + offset);
        offset += 64;
    }
    uint8_t tail[128] = {0};
    size_t tail_size = size - offset;
    if (tail_size > 0) memcpy(tail, data + offset, tail_size);
    tail[tail_size] = 0x80;
    size_t final_size = tail_size < 56 ? 64 : 128;
    uint64_t bits = (uint64_t) size * 8U;
    for (size_t i = 0; i < 8; i++) {
        tail[final_size - 1 - i] = (uint8_t) (bits >> (i * 8));
    }
    sha256_transform(&sha, tail);
    if (final_size == 128) sha256_transform(&sha, tail + 64);
    for (size_t i = 0; i < 8; i++) {
        out[i * 4] = (uint8_t) (sha.state[i] >> 24);
        out[i * 4 + 1] = (uint8_t) (sha.state[i] >> 16);
        out[i * 4 + 2] = (uint8_t) (sha.state[i] >> 8);
        out[i * 4 + 3] = (uint8_t) sha.state[i];
    }
}

void wkmp_sha256_hex(const uint8_t *data, size_t size, char out[65]) {
    static const char hex[] = "0123456789abcdef";
    uint8_t digest[32];
    sha256_digest(data, size, digest);
    for (size_t i = 0; i < sizeof(digest); i++) {
        out[i * 2] = hex[digest[i] >> 4];
        out[i * 2 + 1] = hex[digest[i] & 15];
    }
    out[64] = '\0';
}

