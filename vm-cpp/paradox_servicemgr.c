/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * paradox_servicemgr — Zero-dependency (-nostdlib, ET_EXEC, zero relocations)
 * guest Android Binder Handle 0 ServiceManager & /dev/binder ioctl client.
 *
 * Exercises the EXACT 64-bit Linux Android /dev/binder kernel ABI:
 *   - openat("/dev/binder", O_RDWR)
 *   - mmap(NULL, 128KB, PROT_READ, MAP_PRIVATE, fd, 0)
 *   - ioctl(BINDER_VERSION) == 8
 *   - ioctl(BINDER_SET_MAX_THREADS)
 *   - ioctl(BINDER_SET_CONTEXT_MGR, 0)  [claims Handle 0]
 *   - ioctl(BINDER_WRITE_READ) with BC_ENTER_LOOPER / BC_TRANSACTION /
 *     BC_REPLY / BC_FREE_BUFFER and BR_TRANSACTION / BR_REPLY / BR_TRANSACTION_COMPLETE
 */

#include "paradox_protocol.h"
#include <stddef.h>
#include <stdint.h>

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

static int sm_streq(const char* a, const char* b) {
    while (*a && *b) {
        if (*a != *b) return 0;
        ++a;
        ++b;
    }
    return *a == *b;
}

static int sm_starts_with(const char* s, const char* pre) {
    while (*pre) {
        if (*s++ != *pre++) return 0;
    }
    return 1;
}

#if defined(__aarch64__)

#define SYS_IOCTL      29L
#define SYS_OPENAT     56L
#define SYS_CLOSE      57L
#define SYS_WRITE      64L
#define SYS_EXIT_GROUP 94L
#define SYS_GETPID    172L
#define SYS_GETUID    174L
#define SYS_MMAP      222L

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

#define SYS_WRITE       1L
#define SYS_CLOSE       3L
#define SYS_MMAP        9L
#define SYS_IOCTL      16L
#define SYS_GETPID     39L
#define SYS_GETUID    102L
#define SYS_EXIT_GROUP 231L
#define SYS_OPENAT    257L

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

#define SYS_WRITE       4L
#define SYS_CLOSE       6L
#define SYS_GETPID     20L
#define SYS_IOCTL      54L
#define SYS_MMAP      192L /* mmap2 */
#define SYS_GETUID    199L /* getuid32 */
#define SYS_EXIT_GROUP 248L
#define SYS_OPENAT    322L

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
#error "paradox_servicemgr requires ARM64, ARM32, or x86_64"
#endif

#define SM_AT_FDCWD     (-100L)
#define SM_O_RDWR       2L
#define SM_O_CLOEXEC    02000000L
#define SM_PROT_READ    1L
#define SM_MAP_PRIVATE  2L
#define SM_MMAP_SIZE    (128u * 1024u)

static void write_str(int fd, const char* s) {
    sys6(SYS_WRITE, fd, (long)s, (long)strlen(s), 0, 0, 0);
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

static int open_binder_device(int32_t* out_version) {
    int fd = (int)sys6(SYS_OPENAT, SM_AT_FDCWD, (long)"/dev/binder", SM_O_RDWR | SM_O_CLOEXEC, 0, 0, 0);
    if (fd < 0) return -1;

    int32_t ver = 0;
    if (sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_VERSION, (long)&ver, 0, 0, 0) != 0) {
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return -2;
    }
    if (out_version) *out_version = ver;
    if (ver != PARADOX_BINDER_PROTOCOL_VERSION) {
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return -3;
    }

    uint32_t max_threads = 4;
    sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_SET_MAX_THREADS, (long)&max_threads, 0, 0, 0);

    long map = sys6(SYS_MMAP, 0, (long)SM_MMAP_SIZE, SM_PROT_READ, SM_MAP_PRIVATE, fd, 0);
    if (map < 0 && map > -4096) {
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return -4;
    }
    return fd;
}

// ============================================================================
// Server mode: Binder Handle 0 (android.os.IServiceManager)
// ============================================================================
#define MAX_SERVICES 64

struct SmService {
    uint32_t handle;
    uint32_t pid;
    uint32_t uid;
    char name[64];
};

static struct SmService g_services[MAX_SERVICES];
static uint32_t g_service_count = 0;
static uint32_t g_next_handle = 100;

static uint32_t sm_parse_u32(const char* s) {
    uint32_t v = 0;
    while (*s >= '0' && *s <= '9') {
        v = v * 10u + (uint32_t)(*s - '0');
        ++s;
    }
    return v;
}

static void sm_register(const char* raw_name, uint32_t pid, uint32_t uid, uint32_t* out_handle) {
    char clean_name[64];
    uint32_t explicit_handle = 0;
    size_t nlen = 0;
    while (raw_name[nlen] && raw_name[nlen] != '=' && nlen + 1 < sizeof(clean_name)) {
        clean_name[nlen] = raw_name[nlen];
        ++nlen;
    }
    clean_name[nlen] = '\0';
    if (raw_name[nlen] == '=') {
        explicit_handle = sm_parse_u32(raw_name + nlen + 1);
    }

    for (uint32_t i = 0; i < g_service_count; ++i) {
        if (sm_streq(g_services[i].name, clean_name)) {
            g_services[i].pid = pid;
            g_services[i].uid = uid;
            if (explicit_handle > 0) g_services[i].handle = explicit_handle;
            *out_handle = g_services[i].handle;
            return;
        }
    }
    if (g_service_count < MAX_SERVICES) {
        struct SmService* s = &g_services[g_service_count++];
        s->handle = explicit_handle > 0 ? explicit_handle : g_next_handle++;
        s->pid = pid;
        s->uid = uid;
        memcpy(s->name, clean_name, nlen + 1);
        *out_handle = s->handle;
        return;
    }
    *out_handle = 0;
}

static struct SmService* sm_find(const char* name) {
    for (uint32_t i = 0; i < g_service_count; ++i) {
        if (sm_streq(g_services[i].name, name)) return &g_services[i];
    }
    return NULL;
}

static void send_binder_reply(int fd, const void* data, size_t len) {
    uint8_t wbuf[sizeof(uint32_t) + sizeof(ParadoxBinderTransactionData)];
    uint32_t cmd = PARADOX_BC_REPLY;
    ParadoxBinderTransactionData tr;
    memset(&tr, 0, sizeof(tr));
    tr.data_size = (uint64_t)len;
    tr.data.ptr.buffer = (uint64_t)(uintptr_t)data;
    memcpy(wbuf, &cmd, sizeof(cmd));
    memcpy(wbuf + sizeof(cmd), &tr, sizeof(tr));

    uint8_t rbuf[64];
    ParadoxBinderWriteRead bwr;
    memset(&bwr, 0, sizeof(bwr));
    bwr.write_buffer = (uint64_t)(uintptr_t)wbuf;
    bwr.write_size = sizeof(wbuf);
    bwr.read_buffer = (uint64_t)(uintptr_t)rbuf;
    bwr.read_size = sizeof(rbuf);
    sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_WRITE_READ, (long)&bwr, 0, 0, 0);
}

static int run_server(void) {
    int32_t ver = 0;
    int fd = open_binder_device(&ver);
    if (fd < 0) {
        write_str(2, "paradox_servicemgr: open(/dev/binder) failed\n");
        return 2;
    }

    if (sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_SET_CONTEXT_MGR, 0, 0, 0, 0) != 0) {
        write_str(2, "paradox_servicemgr: BINDER_SET_CONTEXT_MGR failed\n");
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return 3;
    }

    // Seed built-in Handle 0 & system entries
    uint32_t self_pid = (uint32_t)sys6(SYS_GETPID, 0, 0, 0, 0, 0, 0);
    uint32_t self_uid = (uint32_t)sys6(SYS_GETUID, 0, 0, 0, 0, 0, 0);
    g_services[0].handle = 0;
    g_services[0].pid = self_pid;
    g_services[0].uid = self_uid;
    memcpy(g_services[0].name, "android.os.IServiceManager", 27);
    g_service_count = 1;

    uint32_t h_dummy = 0;
    sm_register("paradox.property_service", self_pid, self_uid, &h_dummy);
    sm_register("paradox.surface_bridge", self_pid, self_uid, &h_dummy);

    // Enter Binder looper
    uint32_t enter_cmd = PARADOX_BC_ENTER_LOOPER;
    ParadoxBinderWriteRead enter_bwr;
    memset(&enter_bwr, 0, sizeof(enter_bwr));
    enter_bwr.write_buffer = (uint64_t)(uintptr_t)&enter_cmd;
    enter_bwr.write_size = sizeof(enter_cmd);
    sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_WRITE_READ, (long)&enter_bwr, 0, 0, 0);

    write_str(1, "paradox_servicemgr: Handle 0 active (BINDER_VERSION=8)\n");

    uint8_t rbuf[512];
    char reply_buf[2048];
    for (;;) {
        ParadoxBinderWriteRead bwr;
        memset(&bwr, 0, sizeof(bwr));
        bwr.read_buffer = (uint64_t)(uintptr_t)rbuf;
        bwr.read_size = sizeof(rbuf);

        long rc = sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_WRITE_READ, (long)&bwr, 0, 0, 0);
        if (rc < 0) break;

        size_t pos = 0;
        while (pos + sizeof(uint32_t) <= (size_t)bwr.read_consumed) {
            uint32_t cmd = 0;
            memcpy(&cmd, rbuf + pos, sizeof(cmd));
            pos += sizeof(cmd);

            if (cmd == PARADOX_BR_NOOP || cmd == PARADOX_BR_TRANSACTION_COMPLETE || cmd == PARADOX_BR_OK) {
                continue;
            }
            if (cmd == PARADOX_BR_TRANSACTION && pos + sizeof(ParadoxBinderTransactionData) <= (size_t)bwr.read_consumed) {
                ParadoxBinderTransactionData tr;
                memcpy(&tr, rbuf + pos, sizeof(tr));
                pos += sizeof(tr);

                char req_str[128];
                memset(req_str, 0, sizeof(req_str));
                if (tr.data_size > 0 && tr.data.ptr.buffer != 0) {
                    size_t copy_n = (size_t)tr.data_size;
                    if (copy_n >= sizeof(req_str)) copy_n = sizeof(req_str) - 1;
                    memcpy(req_str, (const void*)(uintptr_t)tr.data.ptr.buffer, copy_n);
                    req_str[copy_n] = '\0';
                }

                memset(reply_buf, 0, sizeof(reply_buf));
                char* end = reply_buf + sizeof(reply_buf) - 2;
                char* p = reply_buf;

                if (tr.code == PARADOX_SM_PING) {
                    p = append_str(p, end, "PONG:SERVICEMANAGER_V8");
                } else if (tr.code == PARADOX_SM_ADD_SERVICE) {
                    uint32_t h = 0;
                    sm_register(req_str, (uint32_t)tr.sender_pid, tr.sender_euid, &h);
                    char clean_echo[64];
                    size_t elen = 0;
                    while (req_str[elen] && req_str[elen] != '=' && elen + 1 < sizeof(clean_echo)) {
                        clean_echo[elen] = req_str[elen];
                        ++elen;
                    }
                    clean_echo[elen] = '\0';
                    p = append_str(p, end, "ADDED:");
                    p = append_u32(p, end, h);
                    p = append_str(p, end, ":");
                    p = append_str(p, end, clean_echo);
                } else if (tr.code == PARADOX_SM_CHECK_SERVICE || tr.code == PARADOX_SM_GET_SERVICE) {
                    struct SmService* s = sm_find(req_str);
                    if (s) {
                        p = append_str(p, end, "FOUND:");
                        p = append_u32(p, end, s->handle);
                        p = append_str(p, end, ":");
                        p = append_str(p, end, s->name);
                        p = append_str(p, end, ":pid=");
                        p = append_u32(p, end, s->pid);
                        p = append_str(p, end, ":uid=");
                        p = append_u32(p, end, s->uid);
                    } else {
                        p = append_str(p, end, "NOT_FOUND:");
                        p = append_str(p, end, req_str);
                    }
                } else if (tr.code == PARADOX_SM_LIST_SERVICES) {
                    for (uint32_t i = 0; i < g_service_count; ++i) {
                        p = append_u32(p, end, g_services[i].handle);
                        p = append_str(p, end, ":");
                        p = append_str(p, end, g_services[i].name);
                        p = append_str(p, end, ":pid=");
                        p = append_u32(p, end, g_services[i].pid);
                        p = append_str(p, end, ":uid=");
                        p = append_u32(p, end, g_services[i].uid);
                        p = append_str(p, end, "\n");
                    }
                } else {
                    p = append_str(p, end, "ERR:UNKNOWN_CODE");
                }

                if ((tr.flags & PARADOX_TF_ONE_WAY) == 0) {
                    send_binder_reply(fd, reply_buf, (size_t)(p - reply_buf));
                }

                // Inform driver we finished consuming tr.data.ptr.buffer
                if (tr.data.ptr.buffer != 0) {
                    uint8_t fbuf[sizeof(uint32_t) + sizeof(uint64_t)];
                    uint32_t fcmd = PARADOX_BC_FREE_BUFFER;
                    uint64_t fptr = tr.data.ptr.buffer;
                    memcpy(fbuf, &fcmd, sizeof(fcmd));
                    memcpy(fbuf + sizeof(fcmd), &fptr, sizeof(fptr));
                    ParadoxBinderWriteRead fbwr;
                    memset(&fbwr, 0, sizeof(fbwr));
                    fbwr.write_buffer = (uint64_t)(uintptr_t)fbuf;
                    fbwr.write_size = sizeof(fbuf);
                    sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_WRITE_READ, (long)&fbwr, 0, 0, 0);
                }
            }
        }
    }

    sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
    return 0;
}

// ============================================================================
// Client mode: Sends real BC_TRANSACTION parcels to Handle 0 via /dev/binder
// ============================================================================
static int binder_transact_handle0(int fd, uint32_t code, const char* req, char* out_reply, size_t out_cap) {
    uint8_t wbuf[sizeof(uint32_t) + sizeof(ParadoxBinderTransactionData)];
    uint32_t cmd = PARADOX_BC_TRANSACTION;
    ParadoxBinderTransactionData tr;
    memset(&tr, 0, sizeof(tr));
    tr.target.handle = 0; // Handle 0 = android.os.IServiceManager
    tr.code = code;
    tr.flags = 0;
    if (req && req[0]) {
        tr.data_size = (uint64_t)strlen(req);
        tr.data.ptr.buffer = (uint64_t)(uintptr_t)req;
    }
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
        if (rcmd == PARADOX_BR_NOOP || rcmd == PARADOX_BR_TRANSACTION_COMPLETE || rcmd == PARADOX_BR_OK) {
            continue;
        }
        if (rcmd == PARADOX_BR_DEAD_REPLY || rcmd == PARADOX_BR_FAILED_REPLY) {
            return 0;
        }
        if (rcmd == PARADOX_BR_REPLY && pos + sizeof(ParadoxBinderTransactionData) <= (size_t)bwr.read_consumed) {
            ParadoxBinderTransactionData rep;
            memcpy(&rep, rbuf + pos, sizeof(rep));
            pos += sizeof(rep);
            size_t n = (size_t)rep.data_size;
            if (n >= out_cap) n = out_cap - 1;
            if (n > 0 && rep.data.ptr.buffer != 0) {
                memcpy(out_reply, (const void*)(uintptr_t)rep.data.ptr.buffer, n);
            }
            out_reply[n] = '\0';
            return 1;
        }
    }
    return 0;
}

int paradox_sm_main(int argc, char** argv) {
    if (argc < 2 || sm_streq(argv[1], "--serve")) {
        return run_server();
    }

    int32_t ver = 0;
    int fd = open_binder_device(&ver);
    if (fd < 0) {
        write_str(2, "paradox_servicemgr: failed to open /dev/binder (BINDER_VERSION=8 required)\n");
        return 2;
    }

    char reply[2048];
    memset(reply, 0, sizeof(reply));
    int rc = 0;

    if (sm_streq(argv[1], "--ping")) {
        if (binder_transact_handle0(fd, PARADOX_SM_PING, "", reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else {
            write_str(2, "ERR: Handle 0 servicemanager unreachable\n");
            rc = 3;
        }
    } else if (sm_streq(argv[1], "--list")) {
        if (binder_transact_handle0(fd, PARADOX_SM_LIST_SERVICES, "", reply, sizeof(reply))) {
            write_str(1, reply);
        } else {
            write_str(2, "ERR: LIST_SERVICES failed\n");
            rc = 3;
        }
    } else if (sm_streq(argv[1], "--check") && argc >= 3) {
        if (binder_transact_handle0(fd, PARADOX_SM_CHECK_SERVICE, argv[2], reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else {
            write_str(2, "ERR: CHECK_SERVICE failed\n");
            rc = 3;
        }
    } else if (sm_streq(argv[1], "--add") && argc >= 3) {
        if (binder_transact_handle0(fd, PARADOX_SM_ADD_SERVICE, argv[2], reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else {
            write_str(2, "ERR: ADD_SERVICE failed\n");
            rc = 3;
        }
    } else if (sm_streq(argv[1], "--selftest")) {
        char ping_rep[128], add_rep[128], chk_rep[128];
        memset(ping_rep, 0, sizeof(ping_rep));
        memset(add_rep, 0, sizeof(add_rep));
        memset(chk_rep, 0, sizeof(chk_rep));

        int ok_ping = binder_transact_handle0(fd, PARADOX_SM_PING, "", ping_rep, sizeof(ping_rep))
                      && sm_starts_with(ping_rep, "PONG:");
        int ok_add  = binder_transact_handle0(fd, PARADOX_SM_ADD_SERVICE, "paradox.milestone2.probe", add_rep, sizeof(add_rep))
                      && sm_starts_with(add_rep, "ADDED:");
        int ok_chk  = binder_transact_handle0(fd, PARADOX_SM_CHECK_SERVICE, "paradox.milestone2.probe", chk_rep, sizeof(chk_rep))
                      && sm_starts_with(chk_rep, "FOUND:");

        char out[512];
        char* p = out;
        char* end = out + sizeof(out) - 2;
        if (ok_ping && ok_add && ok_chk) {
            p = append_str(p, end, "BINDER_V8_OK version=");
            p = append_u32(p, end, (uint32_t)ver);
            p = append_str(p, end, " ping=");
            p = append_str(p, end, ping_rep);
            p = append_str(p, end, " check=");
            p = append_str(p, end, chk_rep);
            append_str(p, end, "\n");
            write_str(1, out);
            rc = 0;
        } else {
            write_str(2, "BINDER_V8_FAIL\n");
            rc = 4;
        }
    } else {
        write_str(2, "Usage: paradox_servicemgr <--serve|--ping|--list|--check NAME|--add NAME|--selftest>\n");
        rc = 1;
    }

    sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
    return rc;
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
    "  bl paradox_sm_main\n"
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
    "  call paradox_sm_main\n"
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
    "  bl paradox_sm_main\n"
    "  mov r7, #248\n"
    "  svc #0\n"
);
#endif
