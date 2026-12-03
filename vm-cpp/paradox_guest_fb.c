/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * paradox_guest_fb — Zero-dependency (-nostdlib, no PT_INTERP) ARM64 & x86_64
 * guest framebuffer compositor running INSIDE the rootless ptrace VM container.
 *
 * Proves all 5 rootless Android-on-Android Milestone 1 layers simultaneously:
 *   1. Loaded anonymously via libparadox_loader.so (W^X safe)
 *   2. Virtualized uid=0 & stat("/") st_uid=0 via libparadox_vmd.so
 *   3. AF_UNIX socket virtualization:
 *        - binds /dev/socket/paradox_input (touch events from host SurfaceView)
 *        - connects /dev/socket/vbinder.sock (registers com.paradox.compositor)
 *   4. Shared-memory framebuffer mmap via /dev/paradox_fb (RGBA8888)
 *   5. Live interactive guest UI rendered completely from inside the VM!
 */

#include "paradox_protocol.h"
#include <stddef.h>
#include <stdint.h>

// Freestanding memset/memcpy required by Clang/GCC at -O2 under -nostdlib
void* memset(void* dst, int c, size_t n) {
    uint8_t* p = (uint8_t*)dst;
    for (size_t i = 0; i < n; ++i) p[i] = (uint8_t)c;
    return dst;
}

void* memcpy(void* dst, const void* src, size_t n) {
    uint8_t* d = (uint8_t*)dst;
    const uint8_t* s = (const uint8_t*)src;
    for (size_t i = 0; i < n; ++i) d[i] = s[i];
    return dst;
}

size_t strlen(const char* s) {
    size_t n = 0;
    while (s && s[n]) ++n;
    return n;
}

static size_t px_strlen(const char* s) {
    return strlen(s);
}

static int px_streq(const char* a, const char* b) {
    while (*a && *b) {
        if (*a != *b) return 0;
        ++a;
        ++b;
    }
    return *a == *b;
}

// ============================================================================
// Portable raw Linux syscall layer (ARM64 + x86_64, zero libc dependency)
// ============================================================================
#if defined(__aarch64__)

#define SYS_IOCTL         29L
#define SYS_UNLINKAT      35L
#define SYS_OPENAT        56L
#define SYS_CLOSE         57L
#define SYS_READ          63L
#define SYS_WRITE         64L
#define SYS_NEWFSTATAT    79L
#define SYS_EXIT_GROUP    94L
#define SYS_NANOSLEEP    101L
#define SYS_KILL         129L
#define SYS_UNAME        160L
#define SYS_GETPID       172L
#define SYS_GETUID       174L
#define SYS_SOCKET       198L
#define SYS_BIND         200L
#define SYS_CONNECT      203L
#define SYS_SENDTO       206L
#define SYS_RECVFROM     207L
#define SYS_MMAP         222L
#define STAT_UID_OFFSET   24u

static inline long sys6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    register long x5 __asm__("x5") = a5;
    __asm__ volatile("svc #0"
                     : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
                     : "memory");
    return x0;
}

#elif defined(__x86_64__)

#define SYS_READ           0L
#define SYS_WRITE          1L
#define SYS_CLOSE          3L
#define SYS_MMAP           9L
#define SYS_IOCTL         16L
#define SYS_NANOSLEEP     35L
#define SYS_GETPID        39L
#define SYS_SOCKET        41L
#define SYS_CONNECT       42L
#define SYS_SENDTO        44L
#define SYS_RECVFROM      45L
#define SYS_BIND          49L
#define SYS_KILL          62L
#define SYS_UNAME         63L
#define SYS_GETUID       102L
#define SYS_EXIT_GROUP   231L
#define SYS_OPENAT       257L
#define SYS_NEWFSTATAT   262L
#define SYS_UNLINKAT     263L
#define STAT_UID_OFFSET   28u

static inline long sys6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    long ret;
    register long r10 __asm__("r10") = a3;
    register long r8  __asm__("r8")  = a4;
    register long r9  __asm__("r9")  = a5;
    __asm__ volatile("syscall"
                     : "=a"(ret)
                     : "a"(nr), "D"(a0), "S"(a1), "d"(a2), "r"(r10), "r"(r8), "r"(r9)
                     : "rcx", "r11", "memory");
    return ret;
}

#elif defined(__arm__)

#include "paradox_arm32_eabi.h"

#define SYS_READ           3L
#define SYS_WRITE          4L
#define SYS_CLOSE          6L
#define SYS_GETPID        20L
#define SYS_KILL          37L
#define SYS_IOCTL         54L
#define SYS_UNAME        122L
#define SYS_NANOSLEEP    162L
#define SYS_MMAP         192L /* mmap2 (page-offset; offset=0 in all calls) */
#define SYS_GETUID       199L /* getuid32 */
#define SYS_EXIT_GROUP   248L
#define SYS_SOCKET       281L
#define SYS_BIND         282L
#define SYS_CONNECT      283L
#define SYS_SENDTO       290L
#define SYS_RECVFROM     292L
#define SYS_OPENAT       322L
#define SYS_NEWFSTATAT   327L /* fstatat64 */
#define SYS_UNLINKAT     328L
#define STAT_UID_OFFSET   24u

static inline long sys6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    register long r7 __asm__("r7") = nr;
    register long r0 __asm__("r0") = a0;
    register long r1 __asm__("r1") = a1;
    register long r2 __asm__("r2") = a2;
    register long r3 __asm__("r3") = a3;
    register long r4 __asm__("r4") = a4;
    register long r5 __asm__("r5") = a5;
    __asm__ volatile("svc #0"
                     : "+r"(r0)
                     : "r"(r7), "r"(r1), "r"(r2), "r"(r3), "r"(r4), "r"(r5)
                     : "memory");
    return r0;
}

#else
#error "paradox_guest_fb requires ARM64, ARM32, or x86_64"
#endif

#define PX_AT_FDCWD       (-100L)
#define PX_O_RDONLY       0L
#define PX_O_RDWR         2L
#define PX_PROT_READ      1L
#define PX_PROT_WRITE     2L
#define PX_MAP_SHARED     1L
#define PX_AF_UNIX        1L
#define PX_SOCK_STREAM    1L
#define PX_SOCK_DGRAM     2L
#define PX_SOCK_NONBLOCK  04000L
#define PX_MSG_NOSIGNAL   0x4000L

struct px_timespec {
    long tv_sec;
    long tv_nsec;
};

struct px_sockaddr_un {
    uint16_t sun_family;
    char sun_path[108];
};

struct px_utsname {
    char sysname[65];
    char nodename[65];
    char release[65];
    char version[65];
    char machine[65];
    char domainname[65];
};

static void write_str(int fd, const char* s) {
    sys6(SYS_WRITE, fd, (long)s, (long)px_strlen(s), 0, 0, 0);
}

static char* append_str(char* dst, char* end, const char* s) {
    while (dst < end && s && *s) *dst++ = *s++;
    if (dst <= end) *dst = '\0';
    return dst;
}

static char* append_u32(char* dst, char* end, uint32_t v) {
    char tmp[16];
    int n = 0;
    if (v == 0) {
        tmp[n++] = '0';
    } else {
        while (v > 0 && n < 15) {
            tmp[n++] = (char)('0' + (v % 10u));
            v /= 10u;
        }
    }
    while (n > 0 && dst < end) *dst++ = tmp[--n];
    if (dst <= end) *dst = '\0';
    return dst;
}

static int send_all(int fd, const void* buf, size_t len) {
    const uint8_t* p = (const uint8_t*)buf;
    size_t done = 0;
    while (done < len) {
        long n = sys6(SYS_SENDTO, fd, (long)(p + done), (long)(len - done), PX_MSG_NOSIGNAL, 0, 0);
        if (n <= 0) return 0;
        done += (size_t)n;
    }
    return 1;
}

static int recv_all(int fd, void* buf, size_t len) {
    uint8_t* p = (uint8_t*)buf;
    size_t done = 0;
    int spins = 0;
    while (done < len) {
        long n = sys6(SYS_RECVFROM, fd, (long)(p + done), (long)(len - done), 0, 0, 0);
        if (n > 0) {
            done += (size_t)n;
            continue;
        }
        if (n == -11 && spins++ < 50) { // -EAGAIN
            struct px_timespec ts = {0, 2000000L};
            sys6(SYS_NANOSLEEP, (long)&ts, 0, 0, 0, 0, 0);
            continue;
        }
        return 0;
    }
    return 1;
}

// ============================================================================
// Compact 5x7 ASCII font (chars 32..95: space, punctuation, 0-9, A-Z)
// Lowercase is mapped to uppercase so every label renders cleanly in ~350 bytes
// ============================================================================
static const uint8_t kFont5x7[64][5] = {
    {0x00,0x00,0x00,0x00,0x00}, // ' ' 32
    {0x00,0x00,0x5F,0x00,0x00}, // '!'
    {0x00,0x07,0x00,0x07,0x00}, // '"'
    {0x14,0x7F,0x14,0x7F,0x14}, // '#'
    {0x24,0x2A,0x7F,0x2A,0x12}, // '$'
    {0x23,0x13,0x08,0x64,0x62}, // '%'
    {0x36,0x49,0x55,0x22,0x50}, // '&'
    {0x00,0x05,0x03,0x00,0x00}, // '\''
    {0x00,0x1C,0x22,0x41,0x00}, // '('
    {0x00,0x41,0x22,0x1C,0x00}, // ')'
    {0x14,0x08,0x3E,0x08,0x14}, // '*'
    {0x08,0x08,0x3E,0x08,0x08}, // '+'
    {0x00,0x50,0x30,0x00,0x00}, // ','
    {0x08,0x08,0x08,0x08,0x08}, // '-'
    {0x00,0x60,0x60,0x00,0x00}, // '.'
    {0x20,0x10,0x08,0x04,0x02}, // '/'
    {0x3E,0x51,0x49,0x45,0x3E}, // '0' 48
    {0x00,0x42,0x7F,0x40,0x00}, // '1'
    {0x42,0x61,0x51,0x49,0x46}, // '2'
    {0x21,0x41,0x45,0x4B,0x31}, // '3'
    {0x18,0x14,0x12,0x7F,0x10}, // '4'
    {0x27,0x45,0x45,0x45,0x39}, // '5'
    {0x3C,0x4A,0x49,0x49,0x30}, // '6'
    {0x01,0x71,0x09,0x05,0x03}, // '7'
    {0x36,0x49,0x49,0x49,0x36}, // '8'
    {0x06,0x49,0x49,0x29,0x1E}, // '9'
    {0x00,0x36,0x36,0x00,0x00}, // ':'
    {0x00,0x56,0x36,0x00,0x00}, // ';'
    {0x08,0x14,0x22,0x41,0x00}, // '<'
    {0x14,0x14,0x14,0x14,0x14}, // '='
    {0x00,0x41,0x22,0x14,0x08}, // '>'
    {0x02,0x01,0x51,0x09,0x06}, // '?'
    {0x32,0x49,0x79,0x41,0x3E}, // '@' 64
    {0x7E,0x11,0x11,0x11,0x7E}, // 'A'
    {0x7F,0x49,0x49,0x49,0x36}, // 'B'
    {0x3E,0x41,0x41,0x41,0x22}, // 'C'
    {0x7F,0x41,0x41,0x22,0x1C}, // 'D'
    {0x7F,0x49,0x49,0x49,0x41}, // 'E'
    {0x7F,0x09,0x09,0x09,0x01}, // 'F'
    {0x3E,0x41,0x49,0x49,0x7A}, // 'G'
    {0x7F,0x08,0x08,0x08,0x7F}, // 'H'
    {0x00,0x41,0x7F,0x41,0x00}, // 'I'
    {0x20,0x40,0x41,0x3F,0x01}, // 'J'
    {0x7F,0x08,0x14,0x22,0x41}, // 'K'
    {0x7F,0x40,0x40,0x40,0x40}, // 'L'
    {0x7F,0x02,0x0C,0x02,0x7F}, // 'M'
    {0x7F,0x04,0x08,0x10,0x7F}, // 'N'
    {0x3E,0x41,0x41,0x41,0x3E}, // 'O'
    {0x7F,0x09,0x09,0x09,0x06}, // 'P'
    {0x3E,0x41,0x51,0x21,0x5E}, // 'Q'
    {0x7F,0x09,0x19,0x29,0x46}, // 'R'
    {0x46,0x49,0x49,0x49,0x31}, // 'S'
    {0x01,0x01,0x7F,0x01,0x01}, // 'T'
    {0x3F,0x40,0x40,0x40,0x3F}, // 'U'
    {0x1F,0x20,0x40,0x20,0x1F}, // 'V'
    {0x3F,0x40,0x38,0x40,0x3F}, // 'W'
    {0x63,0x14,0x08,0x14,0x63}, // 'X'
    {0x07,0x08,0x70,0x08,0x07}, // 'Y'
    {0x61,0x51,0x49,0x45,0x43}, // 'Z'
    {0x00,0x7F,0x41,0x41,0x00}, // '['
    {0x02,0x04,0x08,0x10,0x20}, // '\\'
    {0x00,0x41,0x41,0x7F,0x00}, // ']'
    {0x04,0x02,0x01,0x02,0x04}, // '^'
    {0x40,0x40,0x40,0x40,0x40}, // '_' 95
};

static inline uint32_t rgba(uint8_t r, uint8_t g, uint8_t b) {
    return 0xFF000000u | ((uint32_t)b << 16) | ((uint32_t)g << 8) | (uint32_t)r;
}

static void fill_rect(uint32_t* px, int w, int h, int x, int y, int rw, int rh, uint32_t color) {
    if (x < 0) { rw += x; x = 0; }
    if (y < 0) { rh += y; y = 0; }
    if (x + rw > w) rw = w - x;
    if (y + rh > h) rh = h - y;
    if (rw <= 0 || rh <= 0) return;
    for (int row = y; row < y + rh; ++row) {
        uint32_t* dst = px + (size_t)row * (size_t)w + x;
        for (int col = 0; col < rw; ++col) dst[col] = color;
    }
}

static void stroke_rect(uint32_t* px, int w, int h, int x, int y, int rw, int rh, int t, uint32_t c) {
    fill_rect(px, w, h, x, y, rw, t, c);
    fill_rect(px, w, h, x, y + rh - t, rw, t, c);
    fill_rect(px, w, h, x, y, t, rh, c);
    fill_rect(px, w, h, x + rw - t, y, t, rh, c);
}

static const uint8_t kPipeGlyph[5] = {0x00, 0x00, 0x7F, 0x00, 0x00};

static void draw_text(uint32_t* px, int w, int h, int x, int y, int scale, uint32_t color, const char* s) {
    int cx = x;
    while (s && *s) {
        char ch = *s++;
        if (ch == '\n') {
            cx = x;
            y += 9 * scale;
            continue;
        }
        const uint8_t* glyph;
        if (ch == '|') {
            glyph = kPipeGlyph;
        } else {
            if (ch >= 'a' && ch <= 'z') ch = (char)(ch - 'a' + 'A');
            if (ch < 32 || ch > 95) ch = '?';
            glyph = kFont5x7[(int)(ch - 32)];
        }
        for (int col = 0; col < 5; ++col) {
            uint8_t bits = glyph[col];
            for (int row = 0; row < 7; ++row) {
                if (bits & (1u << row)) {
                    fill_rect(px, w, h, cx + col * scale, y + row * scale, scale, scale, color);
                }
            }
        }
        cx += 6 * scale;
        if (cx + 6 * scale > w - 8) break;
    }
}

static int32_t probe_binder_version(void) {
    int fd = (int)sys6(SYS_OPENAT, PX_AT_FDCWD, (long)"/dev/binder", PX_O_RDWR, 0, 0, 0);
    if (fd < 0) return 0;
    int32_t ver = 0;
    long rc = sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_VERSION, (long)&ver, 0, 0, 0);
    sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
    return (rc == 0) ? ver : 0;
}

static int connect_vbinder(void) {
    int fd = (int)sys6(SYS_SOCKET, PX_AF_UNIX, PX_SOCK_STREAM, 0, 0, 0, 0);
    if (fd < 0) return -1;
    struct px_sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = PX_AF_UNIX;
    const char* p = "/dev/socket/vbinder.sock";
    memcpy(addr.sun_path, p, px_strlen(p) + 1);
    if (sys6(SYS_CONNECT, fd, (long)&addr, (long)sizeof(addr), 0, 0, 0) != 0) {
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return -1;
    }
    return fd;
}

static uint32_t vbinder_register_compositor(int fd, uint32_t pid, uint32_t uid, int once_mode) {
    const char* svc = once_mode ? "com.paradox.compositor.selftest" : "com.paradox.compositor";
    uint32_t nlen = (uint32_t)px_strlen(svc);
    ParadoxVbinderHeader req;
    memset(&req, 0, sizeof(req));
    req.magic = PARADOX_VBINDER_MAGIC;
    req.opcode = VBINDER_OP_ADD_SERVICE;
    req.txn_id = 1;
    req.sender_pid = pid;
    req.sender_uid = uid;
    req.name_len = nlen;
    if (!send_all(fd, &req, sizeof(req)) || !send_all(fd, svc, nlen)) return 0;
    ParadoxVbinderHeader rep;
    if (!recv_all(fd, &rep, sizeof(rep))) return 0;
    uint8_t sink[160];
    if (rep.name_len > 0 && rep.name_len <= sizeof(sink)) recv_all(fd, sink, rep.name_len);
    if (rep.payload_len > 0 && rep.payload_len <= sizeof(sink)) recv_all(fd, sink, rep.payload_len);
    return (rep.status == 0) ? rep.handle : 0;
}

static void read_os_release_pretty(char* out, size_t cap) {
    out[0] = '\0';
    int fd = (int)sys6(SYS_OPENAT, PX_AT_FDCWD, (long)"/etc/os-release", PX_O_RDONLY, 0, 0, 0);
    if (fd < 0) {
        append_str(out, out + cap - 1, "MINIMAL ROOTFS");
        return;
    }
    char buf[512];
    long n = sys6(SYS_READ, fd, (long)buf, (long)(sizeof(buf) - 1), 0, 0, 0);
    sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
    if (n <= 0) {
        append_str(out, out + cap - 1, "LINUX GUEST");
        return;
    }
    buf[n] = '\0';
    // Look for PRETTY_NAME=
    const char* key = "PRETTY_NAME=";
    for (long i = 0; i + 12 < n; ++i) {
        int match = 1;
        for (int k = 0; k < 12; ++k) {
            if (buf[i + k] != key[k]) { match = 0; break; }
        }
        if (match) {
            size_t j = 0;
            for (long p = i + 12; p < n && buf[p] != '\n' && buf[p] != '\r' && j + 1 < cap; ++p) {
                if (buf[p] != '"') out[j++] = buf[p];
            }
            out[j] = '\0';
            return;
        }
    }
    append_str(out, out + cap - 1, "ALPINE LINUX");
}

static uint32_t read_root_stat_uid(void) {
    uint8_t stbuf[256];
    memset(stbuf, 0, sizeof(stbuf));
    if (sys6(SYS_NEWFSTATAT, PX_AT_FDCWD, (long)"/", (long)stbuf, 0, 0, 0) != 0) {
        return 99999u;
    }
    uint32_t uid = 0;
    memcpy(&uid, stbuf + STAT_UID_OFFSET, sizeof(uid));
    return uid;
}

static uint32_t sf_parse_u32(const char* s) {
    uint32_t v = 0;
    while (*s >= '0' && *s <= '9') {
        v = v * 10u + (uint32_t)(*s - '0');
        ++s;
    }
    return v;
}

static int sf_starts_with(const char* s, const char* pre) {
    while (*pre) {
        if (*s++ != *pre++) return 0;
    }
    return 1;
}

static int sf_open_binder(int32_t* out_ver) {
    long fd = sys6(SYS_OPENAT, PX_AT_FDCWD, (long)"/dev/binder", PX_O_RDWR, 0, 0, 0);
    if (fd < 0) return -1;
    int32_t ver = 0;
    if (sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_VERSION, (long)&ver, 0, 0, 0) != 0) {
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return -1;
    }
    if (out_ver) *out_ver = ver;
    long mapped = sys6(SYS_MMAP, 0, 65536L, PX_PROT_READ, 2L /* MAP_PRIVATE */, fd, 0);
    if (mapped < 0 && mapped > -4096) {
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return -1;
    }
    return (int)fd;
}

static int sf_binder_call(int fd, uint32_t handle, uint32_t code, const char* req, char* out, size_t cap) {
    if (fd < 0) return 0;
    uint8_t wbuf[sizeof(uint32_t) + sizeof(ParadoxBinderTransactionData)];
    uint32_t cmd = PARADOX_BC_TRANSACTION;
    ParadoxBinderTransactionData tr;
    memset(&tr, 0, sizeof(tr));
    tr.target.handle = handle;
    tr.code = code;
    tr.data_size = req ? (uint64_t)px_strlen(req) : 0u;
    tr.data.ptr.buffer = req ? (uint64_t)(uintptr_t)req : 0u;
    memcpy(wbuf, &cmd, sizeof(cmd));
    memcpy(wbuf + sizeof(cmd), &tr, sizeof(tr));

    uint8_t rbuf[512];
    ParadoxBinderWriteRead bwr;
    memset(&bwr, 0, sizeof(bwr));
    bwr.write_buffer = (uint64_t)(uintptr_t)wbuf;
    bwr.write_size = sizeof(wbuf);
    bwr.read_buffer = (uint64_t)(uintptr_t)rbuf;
    bwr.read_size = sizeof(rbuf);
    if (sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_WRITE_READ, (long)&bwr, 0, 0, 0) != 0) {
        return 0;
    }
    size_t pos = 0;
    while (pos + sizeof(uint32_t) <= (size_t)bwr.read_consumed) {
        uint32_t rcmd = 0;
        memcpy(&rcmd, rbuf + pos, sizeof(rcmd));
        pos += sizeof(rcmd);
        if (rcmd == PARADOX_BR_NOOP || rcmd == PARADOX_BR_TRANSACTION_COMPLETE || rcmd == PARADOX_BR_OK) continue;
        if (rcmd == PARADOX_BR_DEAD_REPLY || rcmd == PARADOX_BR_FAILED_REPLY) return 0;
        if (rcmd == PARADOX_BR_REPLY && pos + sizeof(ParadoxBinderTransactionData) <= (size_t)bwr.read_consumed) {
            ParadoxBinderTransactionData rep;
            memcpy(&rep, rbuf + pos, sizeof(rep));
            pos += sizeof(rep);
            size_t n = (size_t)rep.data_size;
            if (n >= cap) n = cap - 1;
            if (n > 0 && rep.data.ptr.buffer != 0) {
                memcpy(out, (const void*)(uintptr_t)rep.data.ptr.buffer, n);
            }
            out[n] = '\0';
            return 1;
        }
    }
    return 0;
}

static uint32_t sf_resolve_service(int fd, const char* name) {
    char rep[192];
    memset(rep, 0, sizeof(rep));
    if (sf_binder_call(fd, 0, PARADOX_SM_GET_SERVICE, name, rep, sizeof(rep)) &&
        sf_starts_with(rep, "FOUND:")) {
        return sf_parse_u32(rep + 6);
    }
    return 0;
}

static void fill_console_from_text(char log_lines[6][64], int start_row, const char* src) {
    int li = start_row;
    size_t pos = 0;
    while (li < 6 && src[pos]) {
        size_t k = 0;
        while (src[pos] && src[pos] != '\n' && k < 58) {
            log_lines[li][k++] = src[pos++];
        }
        log_lines[li][k] = '\0';
        if (src[pos] == '\n') ++pos;
        ++li;
    }
}

static void populate_sys_lines(
    char log_lines[6][64],
    int binder_fd,
    uint32_t* sys_handle_io,
    uint32_t guest_pid,
    uint32_t guest_uid,
    uint32_t root_st_uid,
    const char* os_pretty,
    uint32_t vb_handle
) {
    memset(log_lines, 0, 6 * 64);
    if (*sys_handle_io == 0 && binder_fd >= 0) {
        *sys_handle_io = sf_resolve_service(binder_fd, "activity");
    }
    char dump[512];
    memset(dump, 0, sizeof(dump));
    if (*sys_handle_io > 0 && sf_binder_call(binder_fd, *sys_handle_io, PARADOX_DUMPSYS, "", dump, sizeof(dump))) {
        fill_console_from_text(log_lines, 0, dump);
        return;
    }
    char* p = log_lines[0];
    p = append_str(p, log_lines[0] + 60, "SURFACEFLINGER PID=");
    p = append_u32(p, log_lines[0] + 60, guest_pid);
    p = append_str(p, log_lines[0] + 60, " UID=");
    append_u32(p, log_lines[0] + 60, guest_uid);

    p = log_lines[1];
    p = append_str(p, log_lines[1] + 60, "STAT / ST_UID=");
    p = append_u32(p, log_lines[1] + 60, root_st_uid);
    p = append_str(p, log_lines[1] + 60, " VB_H=");
    append_u32(p, log_lines[1] + 60, vb_handle);

    p = log_lines[2];
    p = append_str(p, log_lines[2] + 60, "GUEST: ");
    append_str(p, log_lines[2] + 60, os_pretty);
    append_str(log_lines[3], log_lines[3] + 60, "EGL/GLES 3.0 GPU BRIDGE: LIVE");
    append_str(log_lines[4], log_lines[4] + 60, "TAP TILES: SYS_SRV / ZYGOTE / GPU / AM");
}

int paradox_guest_main(int argc, char** argv) {
    int once_mode = 0;
    for (int i = 1; i < argc; ++i) {
        if (px_streq(argv[i], "--once")) once_mode = 1;
    }

    const uint32_t guest_pid = (uint32_t)sys6(SYS_GETPID, 0, 0, 0, 0, 0, 0);
    const uint32_t guest_uid = (uint32_t)sys6(SYS_GETUID, 0, 0, 0, 0, 0, 0);
    const uint32_t root_st_uid = read_root_stat_uid();

    struct px_utsname uts;
    memset(&uts, 0, sizeof(uts));
    sys6(SYS_UNAME, (long)&uts, 0, 0, 0, 0, 0);

    char os_pretty[64];
    read_os_release_pretty(os_pretty, sizeof(os_pretty));

    // Open virtual framebuffer /dev/paradox_fb (virtualized by paradox_vmd to fb0.shm)
    int fb_fd = (int)sys6(SYS_OPENAT, PX_AT_FDCWD, (long)"/dev/paradox_fb", PX_O_RDWR, 0, 0, 0);
    if (fb_fd < 0) {
        write_str(2, "paradox_guest_fb: open(/dev/paradox_fb) failed\n");
        return 2;
    }

    ParadoxFbHeader probe_hdr;
    if (sys6(SYS_READ, fb_fd, (long)&probe_hdr, (long)sizeof(probe_hdr), 0, 0, 0) != (long)sizeof(probe_hdr) ||
        probe_hdr.magic != PARADOX_FB_MAGIC || probe_hdr.width == 0 || probe_hdr.height == 0) {
        write_str(2, "paradox_guest_fb: invalid framebuffer header\n");
        sys6(SYS_CLOSE, fb_fd, 0, 0, 0, 0, 0);
        return 3;
    }

    const size_t fb_size = PARADOX_FB_HEADER_SIZE + (size_t)probe_hdr.stride * (size_t)probe_hdr.height;
    long mapped = sys6(SYS_MMAP, 0, (long)fb_size, PX_PROT_READ | PX_PROT_WRITE, PX_MAP_SHARED, fb_fd, 0);
    sys6(SYS_CLOSE, fb_fd, 0, 0, 0, 0, 0);
    if (mapped < 0 && mapped > -4096) {
        write_str(2, "paradox_guest_fb: mmap(/dev/paradox_fb) failed\n");
        return 4;
    }

    ParadoxFbHeader* hdr = (ParadoxFbHeader*)mapped;
    uint32_t* px = (uint32_t*)((uint8_t*)mapped + PARADOX_FB_HEADER_SIZE);
    const int W = (int)hdr->width;
    const int H = (int)hdr->height;
    hdr->guest_pid = guest_pid;
    hdr->guest_uid = guest_uid;
    hdr->flags = 1u;

    // Open Milestone 5 Guest ART Window Surface (/dev/paradox_surface -> run/app_surface.shm)
    ParadoxSurfaceHeader* surf = (ParadoxSurfaceHeader*)0;
    uint32_t* surf_px = (uint32_t*)0;
    {
        int sfd = (int)sys6(SYS_OPENAT, PX_AT_FDCWD, (long)"/dev/paradox_surface", PX_O_RDWR, 0, 0, 0);
        if (sfd >= 0) {
            long smap = sys6(SYS_MMAP, 0, (long)PARADOX_SURFACE_FILE_SZ,
                             PX_PROT_READ | PX_PROT_WRITE, PX_MAP_SHARED, sfd, 0);
            sys6(SYS_CLOSE, sfd, 0, 0, 0, 0, 0);
            if (!(smap < 0 && smap > -4096)) {
                ParadoxSurfaceHeader* sh = (ParadoxSurfaceHeader*)smap;
                if (sh->magic == PARADOX_SURFACE_MAGIC &&
                    sh->width == PARADOX_SURFACE_W &&
                    sh->height == PARADOX_SURFACE_H) {
                    surf = sh;
                    surf_px = (uint32_t*)((uint8_t*)smap + PARADOX_SURFACE_PIX_OFF);
                    hdr->flags |= 16u;
                }
            }
        }
    }

    // Bind virtual input socket via AF_UNIX ptrace virtualization
    const char* input_sock_guest = once_mode ? "/dev/socket/paradox_input_test" : "/dev/socket/paradox_input";
    sys6(SYS_UNLINKAT, PX_AT_FDCWD, (long)input_sock_guest, 0, 0, 0, 0);
    int in_fd = (int)sys6(SYS_SOCKET, PX_AF_UNIX, PX_SOCK_DGRAM | PX_SOCK_NONBLOCK, 0, 0, 0, 0);
    if (in_fd >= 0) {
        struct px_sockaddr_un in_addr;
        memset(&in_addr, 0, sizeof(in_addr));
        in_addr.sun_family = PX_AF_UNIX;
        memcpy(in_addr.sun_path, input_sock_guest, px_strlen(input_sock_guest) + 1);
        sys6(SYS_BIND, in_fd, (long)&in_addr, (long)sizeof(in_addr), 0, 0, 0);
    }

    // Non-blocking AF_UNIX datagram socket to stream OpenGL ES 3.0 GPU commands to host bridge
    int gpu_fd = (int)sys6(SYS_SOCKET, PX_AF_UNIX, PX_SOCK_DGRAM | PX_SOCK_NONBLOCK, 0, 0, 0, 0);
    struct px_sockaddr_un gpu_addr;
    memset(&gpu_addr, 0, sizeof(gpu_addr));
    gpu_addr.sun_family = PX_AF_UNIX;
    memcpy(gpu_addr.sun_path, "/dev/socket/paradox_gpu", 24);

    // Connect to userspace vbinder daemon + real /dev/binder kernel ABI v8
    int vb_fd = connect_vbinder();
    uint32_t vb_handle = (vb_fd >= 0) ? vbinder_register_compositor(vb_fd, guest_pid, guest_uid, once_mode) : 0;

    int32_t binder_ver = 0;
    int binder_fd = once_mode ? -1 : sf_open_binder(&binder_ver);
    if (once_mode) {
        binder_ver = probe_binder_version();
    }
    if (binder_ver == PARADOX_BINDER_PROTOCOL_VERSION) {
        hdr->flags |= 2u;
    }

    // Register SurfaceFlinger with Handle 0 servicemanager & resolve system_server
    uint32_t sys_handle = 0;
    if (!once_mode && binder_fd >= 0) {
        char sf_rep[128];
        memset(sf_rep, 0, sizeof(sf_rep));
        if (sf_binder_call(binder_fd, 0, PARADOX_SM_ADD_SERVICE, "SurfaceFlinger", sf_rep, sizeof(sf_rep))) {
            hdr->flags |= 4u;
        }
        sys_handle = sf_resolve_service(binder_fd, "activity");
    }

    // Interactive UI state (Milestone 5 SurfaceFlinger + Live ART Window Compositor + 6-Tile Home)
    int active_tile = 0; // 0=CALC, 1=BENCH, 2=SYSINFO, 3=NOTES, 4=ZYGOTE64, 5=GLES3
    int gpu_3d_enabled = 1;
    int touch_x = -1, touch_y = -1;
    int dragging_cube = 0;
    int last_drag_x = 0, last_drag_y = 0;
    float rot_x = 0.45f, rot_y = 0.0f;
    char log_lines[6][64];
    populate_sys_lines(log_lines, binder_fd, &sys_handle, guest_pid, guest_uid, root_st_uid, os_pretty, vb_handle);

    const uint32_t c_bg      = rgba(13, 17, 23);
    const uint32_t c_bar     = rgba(22, 27, 34);
    const uint32_t c_card    = rgba(28, 35, 45);
    const uint32_t c_card_hi = rgba(38, 62, 92);
    const uint32_t c_border  = rgba(56, 72, 92);
    const uint32_t c_accent  = rgba(88, 166, 255);
    const uint32_t c_green   = rgba(63, 185, 80);
    const uint32_t c_amber   = rgba(210, 153, 34);
    const uint32_t c_purple  = rgba(163, 113, 247);
    const uint32_t c_text    = rgba(235, 240, 245);
    const uint32_t c_muted   = rgba(145, 160, 178);

    const int pad = 14;
    const int tile_w = (W - pad * 4) / 3; // 3 columns x 2 rows = 6 interactive tiles
    const int tile_h = 98;
    const int grid_y0 = 104;

    // Hardware OpenGL ES 3.0 3D Viewport coordinates (passed to host libparadox_fbbridge.so)
    const int gpu_box_y = grid_y0 + tile_h * 2 + pad * 2; // 328
    const int gpu_box_h = 216;
    const int vp_x = pad + 4;
    const int vp_y = gpu_box_y + 30;
    const int vp_w = W - pad * 2 - 8;
    const int vp_h = gpu_box_h - 34;

    uint32_t frame = 0;
    for (;;) {
        // Check whether a live graphical Guest ART window owns /dev/paradox_surface
        int art_win_active = 0;
        if (surf && __atomic_load_n(&surf->active, __ATOMIC_ACQUIRE) == 1u) {
            uint32_t opid = surf->owner_pid;
            if (opid > 1u && sys6(SYS_KILL, (long)opid, 0, 0, 0, 0, 0) == -3L) {
                // Guest ART process exited without clearing active bit — recover cleanly
                __atomic_store_n(&surf->active, 0u, __ATOMIC_RELEASE);
                surf->shutdown_req = 0u;
            } else {
                art_win_active = 1;
            }
        }

        // Poll incoming touch events from host SurfaceView
        if (in_fd >= 0) {
            ParadoxInputEvent ev;
            while (sys6(SYS_RECVFROM, in_fd, (long)&ev, (long)sizeof(ev), 0, 0, 0) == (long)sizeof(ev)) {
                if (ev.magic != PARADOX_INPUT_MAGIC) continue;
                if (ev.type == PARADOX_INPUT_KEY_CHAR) {
                    if (art_win_active && surf) {
                        uint32_t wi = surf->ev_write_idx;
                        ParadoxSurfaceEvent* se = &surf->events[wi & (PARADOX_SURFACE_EV_SLOTS - 1u)];
                        se->type = PARADOX_SEV_KEY_CHAR;
                        se->x = (int32_t)ev.code;
                        se->y = 0;
                        se->seq = wi + 1u;
                        __atomic_store_n(&surf->ev_write_idx, wi + 1u, __ATOMIC_RELEASE);
                    }
                    continue;
                }
                touch_x = ev.x;
                touch_y = ev.y;

                // If a Guest ART GUI Window is active, route touches directly to it!
                if (art_win_active && surf) {
                    if (ev.type == PARADOX_INPUT_TOUCH_DOWN && ev.y >= H - 46) {
                        if (ev.x < W / 3) {
                            // < BACK -> forward KEY_BACK to active ART app
                            uint32_t wi = surf->ev_write_idx;
                            ParadoxSurfaceEvent* se = &surf->events[wi & (PARADOX_SURFACE_EV_SLOTS - 1u)];
                            se->type = PARADOX_SEV_KEY_BACK;
                            se->x = ev.x;
                            se->y = 0;
                            se->seq = wi + 1u;
                            __atomic_store_n(&surf->ev_write_idx, wi + 1u, __ATOMIC_RELEASE);
                        } else if (ev.x < (W * 2) / 3) {
                            // O HOME -> cleanly close ART window and return to Paradox OS Home
                            __atomic_store_n(&surf->shutdown_req, 1u, __ATOMIC_RELEASE);
                            __atomic_store_n(&surf->active, 0u, __ATOMIC_RELEASE);
                            art_win_active = 0;
                            populate_sys_lines(log_lines, binder_fd, &sys_handle, guest_pid, guest_uid, root_st_uid, os_pretty, vb_handle);
                        } else {
                            // [] TASKS -> return to Home and display active tasks
                            __atomic_store_n(&surf->shutdown_req, 1u, __ATOMIC_RELEASE);
                            __atomic_store_n(&surf->active, 0u, __ATOMIC_RELEASE);
                            art_win_active = 0;
                            memset(log_lines, 0, sizeof(log_lines));
                            append_str(log_lines[0], log_lines[0] + 60, "RECENTS // ACTIVE TASKS (AM PS):");
                            if (sys_handle == 0 && binder_fd >= 0) sys_handle = sf_resolve_service(binder_fd, "activity");
                            char ps[512];
                            memset(ps, 0, sizeof(ps));
                            if (sys_handle > 0 && sf_binder_call(binder_fd, sys_handle, PARADOX_AM_PS, "", ps, sizeof(ps))) {
                                fill_console_from_text(log_lines, 1, ps);
                            }
                        }
                        continue;
                    }
                    if (ev.y >= 64 && ev.y < H - 46) {
                        uint32_t wi = surf->ev_write_idx;
                        ParadoxSurfaceEvent* se = &surf->events[wi & (PARADOX_SURFACE_EV_SLOTS - 1u)];
                        se->type = ev.type;
                        se->x = ev.x;
                        se->y = ev.y - 64;
                        se->seq = wi + 1u;
                        __atomic_store_n(&surf->ev_write_idx, wi + 1u, __ATOMIC_RELEASE);
                    }
                    continue;
                }

                if (ev.type == PARADOX_INPUT_TOUCH_UP) {
                    dragging_cube = 0;
                    continue;
                }
                if (ev.type == PARADOX_INPUT_TOUCH_MOVE && dragging_cube) {
                    int dx = ev.x - last_drag_x;
                    int dy = ev.y - last_drag_y;
                    rot_y += (float)dx * 0.015f;
                    rot_x += (float)dy * 0.015f;
                    last_drag_x = ev.x;
                    last_drag_y = ev.y;
                    continue;
                }
                if (ev.type == PARADOX_INPUT_TOUCH_DOWN) {
                    // Check interactive 3D viewport drag region
                    if (ev.x >= pad && ev.x <= W - pad && ev.y >= gpu_box_y && ev.y <= gpu_box_y + gpu_box_h) {
                        dragging_cube = 1;
                        last_drag_x = ev.x;
                        last_drag_y = ev.y;
                        continue;
                    }
                    // Check bottom Android Navigation Bar (< BACK/3D | O HOME | [] RECENTS)
                    if (ev.y >= H - 46) {
                        memset(log_lines, 0, sizeof(log_lines));
                        if (sys_handle == 0 && binder_fd >= 0) sys_handle = sf_resolve_service(binder_fd, "activity");
                        if (ev.x < W / 3) {
                            gpu_3d_enabled = !gpu_3d_enabled;
                            append_str(log_lines[0], log_lines[0] + 60,
                                       gpu_3d_enabled ? "HOST EGL/GLES 3.0 3D CUBE: ENABLED"
                                                      : "HOST EGL/GLES 3.0 3D CUBE: PAUSED");
                            char* p = append_str(log_lines[1], log_lines[1] + 60, "VIEWPORT: ");
                            p = append_u32(p, log_lines[1] + 60, (uint32_t)vp_w);
                            p = append_str(p, log_lines[1] + 60, "X");
                            append_u32(p, log_lines[1] + 60, (uint32_t)vp_h);
                            p = append_str(log_lines[2], log_lines[2] + 60, "KERNEL: ");
                            append_str(p, log_lines[2] + 60, uts.release);
                        } else if (ev.x < (W * 2) / 3) {
                            active_tile = 0;
                            populate_sys_lines(log_lines, binder_fd, &sys_handle, guest_pid, guest_uid, root_st_uid, os_pretty, vb_handle);
                        } else {
                            char ps[512];
                            memset(ps, 0, sizeof(ps));
                            append_str(log_lines[0], log_lines[0] + 60, "RECENTS // WINDOWS + NET + TASKS:");
                            if (sys_handle > 0 && sf_binder_call(binder_fd, sys_handle, PARADOX_NET_STATUS, "", ps, sizeof(ps))) {
                                fill_console_from_text(log_lines, 1, ps);
                            }
                            memset(ps, 0, sizeof(ps));
                            if (sys_handle > 0 && sf_binder_call(binder_fd, sys_handle, PARADOX_WM_LIST, "", ps, sizeof(ps))) {
                                fill_console_from_text(log_lines, 2, ps);
                            }
                            memset(ps, 0, sizeof(ps));
                            if (sys_handle > 0 && sf_binder_call(binder_fd, sys_handle, PARADOX_AM_PS, "", ps, sizeof(ps))) {
                                fill_console_from_text(log_lines, 4, ps);
                            }
                        }
                        continue;
                    }
                    // 6 Interactive Milestone 7 Home Launcher Tiles (3 cols x 2 rows)
                    const char* launch_keys[6] = {"demo", "paint", "term", "calc", "notes", "sysinfo"};
                    const char* launch_labels[6] = {
                        "LAUNCHING REAL ANDROID ACTIVITY (COM.PARADOX.DEMO)...",
                        "LOADING EXTERNAL PAINT APK VIA PATHCLASSLOADER...",
                        "LAUNCHING GRAPHICAL GUEST TERMINAL (/BIN/SH)...",
                        "LAUNCHING CALCULATOR IN ART (DALVIKVM64)...",
                        "LAUNCHING INTERACTIVE NOTES (KEYBOARD ENABLED)...",
                        "LAUNCHING GUEST DEVICE INSPECTOR WINDOW..."
                    };
                    for (int i = 0; i < 6; ++i) {
                        int tx = pad + (i % 3) * (tile_w + pad);
                        int ty = grid_y0 + (i / 3) * (tile_h + pad);
                        if (ev.x >= tx && ev.x <= tx + tile_w && ev.y >= ty && ev.y <= ty + tile_h) {
                            active_tile = i;
                            memset(log_lines, 0, sizeof(log_lines));
                            append_str(log_lines[0], log_lines[0] + 60, launch_labels[i]);
                            append_str(log_lines[1], log_lines[1] + 60, "SURFACE: /DEV/PARADOX_SURFACE 540X850 RGBA");
                            append_str(log_lines[2], log_lines[2] + 60, "KEYBOARD + TOUCH FORWARDING ACTIVE (M6)");
                            if (surf) {
                                memset(surf->launch_req, 0, sizeof(surf->launch_req));
                                memcpy(surf->launch_req, launch_keys[i], px_strlen(launch_keys[i]) + 1);
                                uint32_t lseq = surf->launch_seq + 1u;
                                __atomic_store_n(&surf->launch_seq, lseq, __ATOMIC_RELEASE);
                            }
                        }
                    }
                }
            }
        }

        // Render frame directly into shared-memory RGBA8888 framebuffer
        if (art_win_active && surf && surf_px && W == (int)PARADOX_SURFACE_W && H >= 64 + (int)PARADOX_SURFACE_H + 46) {
            // Top Status Bar showing active Graphical ART Window
            fill_rect(px, W, H, 0, 0, W, 64, c_bar);
            fill_rect(px, W, H, 0, 62, W, 2, c_green);
            char wtitle[64];
            char* tp = append_str(wtitle, wtitle + 60, "ART WINDOW // ");
            append_str(tp, wtitle + 60, surf->title[0] ? surf->title : "GUEST APP");
            draw_text(px, W, H, 16, 14, 2, c_text, wtitle);
            fill_rect(px, W, H, W - 28, 18, 12, 12, c_green);

            char sub_bar[96];
            char* sp = append_str(sub_bar, sub_bar + 92, "DALVIKVM64 | UID=0 | PID:");
            sp = append_u32(sp, sub_bar + 92, surf->owner_pid);
            sp = append_str(sp, sub_bar + 92, " | SF:");
            append_u32(sp, sub_bar + 92, surf->frame_seq);
            draw_text(px, W, H, 16, 40, 1, c_green, sub_bar);

            // Composite live 540x850 RGBA8888 Guest ART Window zero-copy into fb0 rows 64..913!
            memcpy(px + 64 * W, surf_px, (size_t)PARADOX_SURFACE_W * (size_t)PARADOX_SURFACE_H * 4u);

            // Bottom Android Navigation Bar (< BACK | O HOME | [] TASKS)
            fill_rect(px, W, H, 0, H - 46, W, 46, c_bar);
            fill_rect(px, W, H, 0, H - 46, W, 2, c_green);
            draw_text(px, W, H, 54, H - 28, 2, c_text, "< BACK");
            draw_text(px, W, H, W / 2 - 44, H - 28, 2, c_green, "O HOME");
            draw_text(px, W, H, W - 166, H - 28, 2, c_text, "[] TASKS");
        } else {
            fill_rect(px, W, H, 0, 0, W, H, c_bg);

            // Top status bar
            fill_rect(px, W, H, 0, 0, W, 64, c_bar);
            fill_rect(px, W, H, 0, 62, W, 2, c_accent);
            draw_text(px, W, H, 16, 14, 2, c_text, "PARADOX OS 14 // SURFACEFLINGER");

            uint32_t pulse_col = ((frame / 10u) % 2u == 0u) ? c_green : c_accent;
            fill_rect(px, W, H, W - 28, 18, 12, 12, pulse_col);

            char sub_bar[96];
            char* sp = append_str(sub_bar, sub_bar + 92, guest_uid == 0 ? "UID=0" : "USER");
            sp = append_str(sp, sub_bar + 92, binder_ver == PARADOX_BINDER_PROTOCOL_VERSION ? " | BINDER:V8" : " | BINDER:OFF");
            sp = append_str(sp, sub_bar + 92, surf ? " | WM:ON" : " | WM:OFF");
            sp = append_str(sp, sub_bar + 92, gpu_3d_enabled ? " | GLES3" : "");
            sp = append_str(sp, sub_bar + 92, " | F:");
            append_u32(sp, sub_bar + 92, frame);
            draw_text(px, W, H, 16, 40, 1, guest_uid == 0 ? c_green : c_amber, sub_bar);

            // Subheader
            draw_text(px, W, H, 14, 76, 2, c_accent, "PARADOX OS 14 M7 HOME (TAP APP)");

            // 6 Interactive Milestone 7 Home Launcher Tiles (3 cols x 2 rows)
            const char* titles[6] = {"DEMO APK", "PAINT", "TERM", "CALC", "NOTES", "SYSINFO"};
            const char* subs[6]   = {"ACTIVITY UI", "EXT APK UI", "ROOT SHELL", "SCIENTIFIC", "KEYB NOTES", "VM INSPECT"};
            const uint32_t accents[6] = {rgba(0, 198, 232), c_purple, c_green, c_accent, c_amber, rgba(0, 198, 232)};
            for (int i = 0; i < 6; ++i) {
                int tx = pad + (i % 3) * (tile_w + pad);
                int ty = grid_y0 + (i / 3) * (tile_h + pad);
                int sel = (active_tile == i);
                fill_rect(px, W, H, tx, ty, tile_w, tile_h, sel ? c_card_hi : c_card);
                stroke_rect(px, W, H, tx, ty, tile_w, tile_h, 2, sel ? accents[i] : c_border);
                fill_rect(px, W, H, tx + 2, ty + 2, tile_w - 4, 6, accents[i]);
                draw_text(px, W, H, tx + 12, ty + 26, 2, c_text, titles[i]);
                draw_text(px, W, H, tx + 12, ty + 62, 1, sel ? accents[i] : c_muted, subs[i]);
            }

            // Hardware OpenGL ES 3.0 GPU Viewport Frame
            fill_rect(px, W, H, pad, gpu_box_y, W - pad * 2, gpu_box_h, c_bar);
            stroke_rect(px, W, H, pad, gpu_box_y, W - pad * 2, gpu_box_h, 2, dragging_cube ? c_accent : (gpu_3d_enabled ? c_green : c_border));
            draw_text(px, W, H, pad + 12, gpu_box_y + 10, 1, gpu_3d_enabled ? c_green : c_muted,
                      dragging_cube ? "HOST GPU BRIDGE // INTERACTIVE DRAG ROTATE"
                                    : (gpu_3d_enabled ? "HOST GPU BRIDGE // GLES 3.0 3D (DRAG TO SPIN)"
                                                      : "HOST GPU BRIDGE // PAUSED (TAP GLES 3.0 TILE)"));
            if (!gpu_3d_enabled) {
                draw_text(px, W, H, pad + 90, gpu_box_y + 108, 2, c_muted, "3D OVERLAY PAUSED");
            }

            // Live Guest System Console Box
            int cy = gpu_box_y + gpu_box_h + 12;
            int ch = H - cy - 54;
            if (ch < 130) ch = 130;
            fill_rect(px, W, H, pad, cy, W - pad * 2, ch, c_bar);
            stroke_rect(px, W, H, pad, cy, W - pad * 2, ch, 2, c_border);
            draw_text(px, W, H, pad + 12, cy + 12, 2, c_green, "SYSTEM_SERVER / WINDOW MANAGER:");
            for (int i = 0; i < 6; ++i) {
                draw_text(px, W, H, pad + 12, cy + 44 + i * 24, 1, c_text, log_lines[i]);
            }

            // Bottom Android Navigation Bar (< 3D | O HOME | [] RECENTS)
            fill_rect(px, W, H, 0, H - 46, W, 46, c_bar);
            fill_rect(px, W, H, 0, H - 46, W, 2, c_border);
            draw_text(px, W, H, 44, H - 28, 2, c_muted, "< 3D CUBE");
            draw_text(px, W, H, W / 2 - 44, H - 28, 2, c_accent, "O HOME");
            draw_text(px, W, H, W - 166, H - 28, 2, c_muted, "[] TASKS");

            // Touch crosshair ring
            if (touch_x >= 0 && touch_y >= 0) {
                stroke_rect(px, W, H, touch_x - 16, touch_y - 16, 32, 32, 3, c_green);
                fill_rect(px, W, H, touch_x - 3, touch_y - 3, 6, 6, c_text);
            }
        }

        // Smooth auto-spin when not dragging
        if (!dragging_cube) {
            rot_x += 0.024f;
            rot_y += 0.038f;
        }

        // Stream live OpenGL ES 3.0 command packet over /dev/socket/paradox_gpu to host GPU bridge!
        // Pause 3D overlay automatically while a full-window Guest ART GUI app is visible.
        if (!once_mode && gpu_fd >= 0) {
            int show_3d = (gpu_3d_enabled && !art_win_active) ? 1 : 0;
            ParadoxGpuCmd gcmd;
            memset(&gcmd, 0, sizeof(gcmd));
            gcmd.magic = PARADOX_GPU_MAGIC;
            gcmd.flags = show_3d ? (PARADOX_GPU_FLAG_ENABLE | PARADOX_GPU_FLAG_CUBE3D) : 0u;
            gcmd.vp_x = vp_x;
            gcmd.vp_y = vp_y;
            gcmd.vp_w = vp_w;
            gcmd.vp_h = vp_h;
            gcmd.angle_x = rot_x;
            gcmd.angle_y = rot_y;
            gcmd.time_sec = (float)frame * 0.033f;
            gcmd.accent_rgba = c_accent;
            gcmd.frame_seq = frame + 1u;
            sys6(SYS_SENDTO, gpu_fd, (long)&gcmd, (long)sizeof(gcmd), 0, (long)&gpu_addr, (long)sizeof(gpu_addr));
            if (show_3d) hdr->flags |= 8u;
            else hdr->flags &= ~8u;
        }

        // Publish frame sequence atomically to host EGL/GLES3 SurfaceView presenter
        ++frame;
        __atomic_store_n(&hdr->frame_seq, frame + 1u, __ATOMIC_RELEASE);

        if (once_mode) {
            char out[224];
            char* op = append_str(out, out + sizeof(out) - 2, "GUEST_FB_OK uid=");
            op = append_u32(op, out + sizeof(out) - 2, guest_uid);
            op = append_str(op, out + sizeof(out) - 2, " st_uid=");
            op = append_u32(op, out + sizeof(out) - 2, root_st_uid);
            op = append_str(op, out + sizeof(out) - 2, " vbinder_handle=");
            op = append_u32(op, out + sizeof(out) - 2, vb_handle);
            op = append_str(op, out + sizeof(out) - 2, " binder_v=");
            op = append_u32(op, out + sizeof(out) - 2, (uint32_t)(binder_ver > 0 ? binder_ver : 0));
            op = append_str(op, out + sizeof(out) - 2, " frame=");
            op = append_u32(op, out + sizeof(out) - 2, frame);
            append_str(op, out + sizeof(out) - 1, "\n");
            write_str(1, out);
            break;
        }

        struct px_timespec ts = {0, 33000000L}; // ~30 FPS guest SurfaceFlinger + GPU command stream
        sys6(SYS_NANOSLEEP, (long)&ts, 0, 0, 0, 0, 0);
    }

    if (binder_fd >= 0) sys6(SYS_CLOSE, binder_fd, 0, 0, 0, 0, 0);
    if (gpu_fd >= 0) sys6(SYS_CLOSE, gpu_fd, 0, 0, 0, 0, 0);
    if (vb_fd >= 0) sys6(SYS_CLOSE, vb_fd, 0, 0, 0, 0, 0);
    if (in_fd >= 0) sys6(SYS_CLOSE, in_fd, 0, 0, 0, 0, 0);
    return 0;
}

#if defined(__aarch64__)
__asm__(
    ".global _start\n"
    ".type _start, %function\n"
    "_start:\n"
    "  ldr x0, [sp]\n"
    "  add x1, sp, #8\n"
    "  mov x2, sp\n"
    "  and x2, x2, #-16\n"
    "  mov sp, x2\n"
    "  bl paradox_guest_main\n"
    "  mov x8, #94\n"
    "  svc #0\n"
);
#elif defined(__x86_64__)
__asm__(
    ".global _start\n"
    ".type _start, @function\n"
    "_start:\n"
    "  mov (%rsp), %rdi\n"
    "  lea 8(%rsp), %rsi\n"
    "  and $-16, %rsp\n"
    "  call paradox_guest_main\n"
    "  mov %eax, %edi\n"
    "  mov $231, %eax\n"
    "  syscall\n"
);
#elif defined(__arm__)
__asm__(
    ".global _start\n"
    ".type _start, %function\n"
    "_start:\n"
    "  ldr r0, [sp]\n"
    "  add r1, sp, #4\n"
    "  bic sp, sp, #7\n"
    "  bl paradox_guest_main\n"
    "  mov r7, #248\n"
    "  svc #0\n"
);
#endif
