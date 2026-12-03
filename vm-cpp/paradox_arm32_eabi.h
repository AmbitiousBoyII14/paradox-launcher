/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * Minimal zero-dependency ARM EABI runtime builtins for freestanding (-nostdlib)
 * ARM32 (armeabi-v7a) ET_EXEC guest binaries (guest_fb, servicemgr, system_server).
 */
#ifndef PARADOX_ARM32_EABI_H
#define PARADOX_ARM32_EABI_H

#if defined(__arm__)

#include <stddef.h>
#include <stdint.h>

static inline void px_arm_udivmod32(uint32_t n, uint32_t d, uint32_t* q_out, uint32_t* r_out) {
    if (d == 0u) {
        if (q_out) *q_out = 0u;
        if (r_out) *r_out = 0u;
        return;
    }
    uint32_t q = 0u;
    uint32_t r = 0u;
    for (int i = 31; i >= 0; --i) {
        r = (r << 1) | ((n >> i) & 1u);
        if (r >= d) {
            r -= d;
            q |= (1u << i);
        }
    }
    if (q_out) *q_out = q;
    if (r_out) *r_out = r;
}

uint32_t __aeabi_uidiv(uint32_t n, uint32_t d) {
    uint32_t q = 0u, r = 0u;
    px_arm_udivmod32(n, d, &q, &r);
    return q;
}

/* AAPCS returns {quot in r0, rem in r1} == uint64_t (low=r0, high=r1) on little-endian ARM */
uint64_t __aeabi_uidivmod(uint32_t n, uint32_t d) {
    uint32_t q = 0u, r = 0u;
    px_arm_udivmod32(n, d, &q, &r);
    return ((uint64_t)r << 32) | (uint64_t)q;
}

int32_t __aeabi_idiv(int32_t n, int32_t d) {
    uint32_t un = (n < 0) ? (0u - (uint32_t)n) : (uint32_t)n;
    uint32_t ud = (d < 0) ? (0u - (uint32_t)d) : (uint32_t)d;
    uint32_t q = 0u, r = 0u;
    px_arm_udivmod32(un, ud, &q, &r);
    return ((n < 0) ^ (d < 0)) ? -(int32_t)q : (int32_t)q;
}

uint64_t __aeabi_idivmod(int32_t n, int32_t d) {
    uint32_t un = (n < 0) ? (0u - (uint32_t)n) : (uint32_t)n;
    uint32_t ud = (d < 0) ? (0u - (uint32_t)d) : (uint32_t)d;
    uint32_t q = 0u, r = 0u;
    px_arm_udivmod32(un, ud, &q, &r);
    int32_t sq = ((n < 0) ^ (d < 0)) ? -(int32_t)q : (int32_t)q;
    int32_t sr = (n < 0) ? -(int32_t)r : (int32_t)r;
    return ((uint64_t)(uint32_t)sr << 32) | (uint64_t)(uint32_t)sq;
}

void __aeabi_memcpy(void* dst, const void* src, size_t n) {
    uint8_t* d = (uint8_t*)dst;
    const uint8_t* s = (const uint8_t*)src;
    while (n--) *d++ = *s++;
}
void __aeabi_memcpy4(void* dst, const void* src, size_t n) { __aeabi_memcpy(dst, src, n); }
void __aeabi_memcpy8(void* dst, const void* src, size_t n) { __aeabi_memcpy(dst, src, n); }

void __aeabi_memmove(void* dst, const void* src, size_t n) {
    uint8_t* d = (uint8_t*)dst;
    const uint8_t* s = (const uint8_t*)src;
    if (d < s) {
        while (n--) *d++ = *s++;
    } else {
        d += n;
        s += n;
        while (n--) *--d = *--s;
    }
}
void __aeabi_memmove4(void* dst, const void* src, size_t n) { __aeabi_memmove(dst, src, n); }
void __aeabi_memmove8(void* dst, const void* src, size_t n) { __aeabi_memmove(dst, src, n); }

/* Note: ARM EABI __aeabi_memset takes (dest, n, c) — size BEFORE byte! */
void __aeabi_memset(void* dst, size_t n, int c) {
    uint8_t* d = (uint8_t*)dst;
    while (n--) *d++ = (uint8_t)c;
}
void __aeabi_memset4(void* dst, size_t n, int c) { __aeabi_memset(dst, n, c); }
void __aeabi_memset8(void* dst, size_t n, int c) { __aeabi_memset(dst, n, c); }

void __aeabi_memclr(void* dst, size_t n) { __aeabi_memset(dst, n, 0); }
void __aeabi_memclr4(void* dst, size_t n) { __aeabi_memset(dst, n, 0); }
void __aeabi_memclr8(void* dst, size_t n) { __aeabi_memset(dst, n, 0); }

#endif /* defined(__arm__) */
#endif /* PARADOX_ARM32_EABI_H */
