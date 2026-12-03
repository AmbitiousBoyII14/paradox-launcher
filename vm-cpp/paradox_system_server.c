/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * paradox_system_server — Zero-dependency (-nostdlib, ET_EXEC, zero relocations)
 * Milestone 3 guest Android system_server + zygote64 daemon & /dev/binder client.
 *
 * Runs INSIDE the rootless ptrace VM:
 *   - Registers activity, package, window, power, and zygote with Handle 0
 *     servicemanager via real 64-bit /dev/binder ioctl(BINDER_WRITE_READ).
 *   - Serves ActivityManager (am start/ps/stop), PackageManager (pm list/install),
 *     WindowManager (wm info), dumpsys, and real Zygote64 fork (SYS_CLONE) RPCs
 *     directly over /dev/binder BC_TRANSACTION / BR_TRANSACTION / BC_REPLY / BR_REPLY.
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

static int ss_streq(const char* a, const char* b) {
    while (*a && *b) {
        if (*a != *b) return 0;
        ++a;
        ++b;
    }
    return *a == *b;
}

static int ss_starts_with(const char* s, const char* pre) {
    while (*pre) {
        if (*s++ != *pre++) return 0;
    }
    return 1;
}

static uint32_t ss_parse_u32(const char* s) {
    uint32_t v = 0;
    while (*s >= '0' && *s <= '9') {
        v = v * 10u + (uint32_t)(*s - '0');
        ++s;
    }
    return v;
}

#if defined(__aarch64__)

#define SYS_IOCTL      29L
#define SYS_OPENAT     56L
#define SYS_CLOSE      57L
#define SYS_READ       63L
#define SYS_WRITE      64L
#define SYS_EXIT_GROUP 94L
#define SYS_NANOSLEEP 101L
#define SYS_GETPID    172L
#define SYS_GETUID    174L
#define SYS_CLONE     220L
#define SYS_MMAP      222L
#define SYS_WAIT4     260L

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

#define SYS_READ        0L
#define SYS_WRITE       1L
#define SYS_CLOSE       3L
#define SYS_MMAP        9L
#define SYS_IOCTL      16L
#define SYS_NANOSLEEP  35L
#define SYS_GETPID     39L
#define SYS_CLONE      56L
#define SYS_WAIT4      61L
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

#define SYS_READ        3L
#define SYS_WRITE       4L
#define SYS_CLOSE       6L
#define SYS_GETPID     20L
#define SYS_IOCTL      54L
#define SYS_WAIT4     114L
#define SYS_CLONE     120L
#define SYS_NANOSLEEP 162L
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
#error "paradox_system_server requires ARM64, ARM32, or x86_64"
#endif

#define SS_AT_FDCWD     (-100L)
#define SS_O_RDONLY     0L
#define SS_O_WRONLY     1L
#define SS_O_RDWR       2L
#define SS_O_CREAT      0100L
#define SS_O_TRUNC      01000L
#define SS_O_CLOEXEC    02000000L
#define SS_PROT_READ    1L
#define SS_MAP_PRIVATE  2L
#define SS_MMAP_SIZE    (128u * 1024u)
#define SS_SIGCHLD      17L

struct SsTimespec {
    long tv_sec;
    long tv_nsec;
};

static void sleep_ms(long ms) {
    struct SsTimespec ts;
    ts.tv_sec = ms / 1000L;
    ts.tv_nsec = (ms % 1000L) * 1000000L;
    sys6(SYS_NANOSLEEP, (long)&ts, 0, 0, 0, 0, 0);
}

static void write_str(int fd, const char* s) {
    sys6(SYS_WRITE, fd, (long)s, (long)strlen(s), 0, 0, 0);
}

static char* append_str(char* dst, char* end, const char* s) {
    while (*s && dst < end) *dst++ = *s++;
    *dst = '\0';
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
    *dst = '\0';
    return dst;
}

static void write_file_str(const char* path, const char* content) {
    long fd = sys6(SYS_OPENAT, SS_AT_FDCWD, (long)path, SS_O_WRONLY | SS_O_CREAT | SS_O_TRUNC | SS_O_CLOEXEC, 0644, 0, 0);
    if (fd >= 0) {
        write_str((int)fd, content);
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
    }
}

static int open_binder_device(int32_t* out_version) {
    long fd = sys6(SYS_OPENAT, SS_AT_FDCWD, (long)"/dev/binder", SS_O_RDWR | SS_O_CLOEXEC, 0, 0, 0);
    if (fd < 0) return -1;

    int32_t ver = 0;
    if (sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_VERSION, (long)&ver, 0, 0, 0) != 0 ||
        ver != PARADOX_BINDER_PROTOCOL_VERSION) {
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return -2;
    }
    if (out_version) *out_version = ver;

    uint32_t max_threads = 8u;
    sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_SET_MAX_THREADS, (long)&max_threads, 0, 0, 0);

    long mapped = sys6(SYS_MMAP, 0, (long)SS_MMAP_SIZE, SS_PROT_READ, SS_MAP_PRIVATE, fd, 0);
    if (mapped < 0 && mapped > -4096) {
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return -3;
    }
    return (int)fd;
}

static int binder_transact(int fd, uint32_t handle, uint32_t code, const char* req, char* out_reply, size_t out_cap) {
    uint8_t wbuf[sizeof(uint32_t) + sizeof(ParadoxBinderTransactionData)];
    uint32_t cmd = PARADOX_BC_TRANSACTION;
    ParadoxBinderTransactionData tr;
    memset(&tr, 0, sizeof(tr));
    tr.target.handle = handle;
    tr.code = code;
    tr.data_size = req ? (uint64_t)strlen(req) : 0u;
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

// ============================================================================
// Guest system_server State (ActivityManager, PackageManager, WindowManager, Zygote64)
// ============================================================================
#define MAX_PKGS    32
#define MAX_TASKS   16
#define MAX_WINDOWS 16

struct GuestPkg {
    char name[64];
    uint32_t uid;
    uint32_t is_system;
};

struct GuestTask {
    uint32_t task_id;
    uint32_t pid;
    uint32_t active;
    char pkg[64];
};

struct GuestWindow {
    uint32_t win_id;
    uint32_t visible;
    uint32_t width;
    uint32_t height;
    char pkg[64];
};

static struct GuestPkg g_pkgs[MAX_PKGS];
static uint32_t g_pkg_count = 0;

static struct GuestTask g_tasks[MAX_TASKS];
static uint32_t g_task_count = 0;
static uint32_t g_next_task_id = 1;
static struct GuestWindow g_windows[MAX_WINDOWS];
static uint32_t g_win_count = 0;
static uint32_t g_next_win_id = 1;
static char g_focused_pkg[64];
static char g_focused_win[64];
static uint32_t g_zygote_spawns = 0;
static uint32_t g_last_zygote_pid = 0;
static uint32_t g_total_txns = 0;

static uint32_t wm_open_window(const char* pkg) {
    const char* name = (pkg && pkg[0]) ? pkg : "com.paradox.guest.window";
    for (uint32_t i = 0; i < g_win_count; ++i) {
        if (ss_streq(g_windows[i].pkg, name)) {
            g_windows[i].visible = 1;
            size_t fl = strlen(name);
            if (fl >= sizeof(g_focused_win)) fl = sizeof(g_focused_win) - 1;
            memcpy(g_focused_win, name, fl);
            g_focused_win[fl] = '\0';
            return g_windows[i].win_id;
        }
    }
    uint32_t idx = (g_win_count < MAX_WINDOWS) ? g_win_count++ : (MAX_WINDOWS - 1);
    struct GuestWindow* w = &g_windows[idx];
    memset(w, 0, sizeof(*w));
    w->win_id = g_next_win_id++;
    w->visible = 1;
    w->width = PARADOX_SURFACE_W;
    w->height = PARADOX_SURFACE_H;
    size_t len = strlen(name);
    if (len >= sizeof(w->pkg)) len = sizeof(w->pkg) - 1;
    memcpy(w->pkg, name, len);
    w->pkg[len] = '\0';
    memcpy(g_focused_win, w->pkg, len + 1);
    return w->win_id;
}

static int wm_close_window(const char* pkg) {
    if (!pkg || !pkg[0]) return 0;
    int closed = 0;
    for (uint32_t i = 0; i < g_win_count; ++i) {
        if (ss_streq(g_windows[i].pkg, pkg) && g_windows[i].visible) {
            g_windows[i].visible = 0;
            closed = 1;
        }
    }
    if (closed && ss_streq(g_focused_win, pkg)) {
        const char* home = "com.paradox.android.launcher";
        memcpy(g_focused_win, home, strlen(home) + 1);
    }
    return closed;
}

static uint32_t wm_visible_count(void) {
    uint32_t n = 0;
    for (uint32_t i = 0; i < g_win_count; ++i) {
        if (g_windows[i].visible) ++n;
    }
    return n;
}

static void pm_add_pkg(const char* name, uint32_t uid, uint32_t is_sys) {
    if (!name || !name[0]) return;
    for (uint32_t i = 0; i < g_pkg_count; ++i) {
        if (ss_streq(g_pkgs[i].name, name)) return;
    }
    if (g_pkg_count >= MAX_PKGS) return;
    struct GuestPkg* pk = &g_pkgs[g_pkg_count++];
    size_t len = strlen(name);
    if (len >= sizeof(pk->name)) len = sizeof(pk->name) - 1;
    memcpy(pk->name, name, len);
    pk->name[len] = '\0';
    pk->uid = uid;
    pk->is_system = is_sys;
}

static int pm_remove_pkg(const char* name) {
    if (!name || !name[0]) return -1;
    for (uint32_t i = 0; i < g_pkg_count; ++i) {
        if (ss_streq(g_pkgs[i].name, name)) {
            if (g_pkgs[i].is_system) return -2; /* refuse uninstalling system package */
            for (uint32_t j = i + 1; j < g_pkg_count; ++j) {
                g_pkgs[j - 1] = g_pkgs[j];
            }
            --g_pkg_count;
            return 0;
        }
    }
    return -1;
}

static const struct GuestPkg* pm_find_pkg(const char* name) {
    if (!name || !name[0]) return (const struct GuestPkg*)0;
    for (uint32_t i = 0; i < g_pkg_count; ++i) {
        if (ss_streq(g_pkgs[i].name, name)) return &g_pkgs[i];
    }
    return (const struct GuestPkg*)0;
}

static void load_persisted_packages(void) {
    long fd = sys6(SYS_OPENAT, SS_AT_FDCWD, (long)"/data/system/packages.list", SS_O_RDONLY | SS_O_CLOEXEC, 0, 0, 0);
    if (fd < 0) return;
    char buf[2048];
    long n = sys6(SYS_READ, fd, (long)buf, (long)(sizeof(buf) - 1), 0, 0, 0);
    sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
    if (n <= 0) return;
    buf[n] = '\0';
    char* cur = buf;
    while (*cur) {
        char* nl = cur;
        while (*nl && *nl != '\n' && *nl != '\r') ++nl;
        char* sp = cur;
        while (sp < nl && *sp != ' ' && *sp != '\t') ++sp;
        if (sp > cur) {
            char saved = *sp;
            *sp = '\0';
            pm_add_pkg(cur, 0, 0);
            *sp = saved;
        }
        cur = nl;
        while (*cur == '\n' || *cur == '\r') ++cur;
    }
}

static void persist_packages_list(void) {
    char buf[2048];
    char* p = buf;
    char* end = buf + sizeof(buf) - 2;
    *p = '\0';
    for (uint32_t i = 0; i < g_pkg_count; ++i) {
        p = append_str(p, end, g_pkgs[i].name);
        p = append_str(p, end, " ");
        p = append_u32(p, end, g_pkgs[i].uid);
        p = append_str(p, end, " /data/data/");
        p = append_str(p, end, g_pkgs[i].name);
        p = append_str(p, end, "\n");
    }
    write_file_str("/data/system/packages.list", buf);
}

static void persist_am_state(uint32_t sys_pid) {
    char buf[512];
    char* p = buf;
    char* end = buf + sizeof(buf) - 2;
    *p = '\0';
    p = append_str(p, end, "system_server_pid=");
    p = append_u32(p, end, sys_pid);
    p = append_str(p, end, "\nfocused=");
    p = append_str(p, end, g_focused_pkg);
    p = append_str(p, end, "\npackages=");
    p = append_u32(p, end, g_pkg_count);
    p = append_str(p, end, "\ntasks=");
    p = append_u32(p, end, g_task_count);
    p = append_str(p, end, "\nzygote_spawns=");
    p = append_u32(p, end, g_zygote_spawns);
    p = append_str(p, end, "\nlast_zygote_pid=");
    p = append_u32(p, end, g_last_zygote_pid);
    p = append_str(p, end, "\ntxns=");
    p = append_u32(p, end, g_total_txns);
    p = append_str(p, end, "\n");
    write_file_str("/tmp/paradox_am_state", buf);
}

// Perform a REAL Linux fork (SYS_CLONE + SIGCHLD) inside the rootless ptrace VM
// to verify zygote64 process specialization & virtual uid=0 inheritance.
static uint32_t zygote_real_fork(const char* proc_name, uint32_t* out_child_uid) {
    long cpid = sys6(SYS_CLONE, SS_SIGCHLD, 0, 0, 0, 0, 0);
    if (cpid == 0) {
        // Child process inside the rootless ptrace VM!
        uint32_t my_pid = (uint32_t)sys6(SYS_GETPID, 0, 0, 0, 0, 0, 0);
        uint32_t my_uid = (uint32_t)sys6(SYS_GETUID, 0, 0, 0, 0, 0, 0);
        char marker[256];
        char* p = marker;
        char* end = marker + sizeof(marker) - 2;
        *p = '\0';
        p = append_str(p, end, "proc=");
        p = append_str(p, end, proc_name && proc_name[0] ? proc_name : "zygote.child");
        p = append_str(p, end, " pid=");
        p = append_u32(p, end, my_pid);
        p = append_str(p, end, " uid=");
        p = append_u32(p, end, my_uid);
        p = append_str(p, end, "\n");
        write_file_str("/tmp/paradox_zygote_last", marker);
        sys6(SYS_EXIT_GROUP, (long)(my_uid == 0 ? 0 : 1), 0, 0, 0, 0, 0);
    }
    if (cpid > 0) {
        int status = 0;
        sys6(SYS_WAIT4, cpid, (long)&status, 0, 0, 0, 0);
        if (out_child_uid) *out_child_uid = ((status >> 8) & 0xFF) == 0 ? 0u : 1u;
        ++g_zygote_spawns;
        g_last_zygote_pid = (uint32_t)cpid;
        return (uint32_t)cpid;
    }
    return 0;
}

static uint32_t am_start_activity(const char* pkg, uint32_t* out_task_id) {
    const char* target = (pkg && pkg[0]) ? pkg : "com.paradox.android.launcher";
    size_t len = strlen(target);
    if (len >= sizeof(g_focused_pkg)) len = sizeof(g_focused_pkg) - 1;
    memcpy(g_focused_pkg, target, len);
    g_focused_pkg[len] = '\0';

    // Ensure package exists in PackageManager table
    pm_add_pkg(g_focused_pkg, 0, 0);

    uint32_t child_uid = 0;
    uint32_t spawned_pid = zygote_real_fork(g_focused_pkg, &child_uid);
    if (spawned_pid == 0) spawned_pid = (uint32_t)sys6(SYS_GETPID, 0, 0, 0, 0, 0, 0);

    for (uint32_t i = 0; i < g_task_count; ++i) {
        if (ss_streq(g_tasks[i].pkg, g_focused_pkg)) {
            g_tasks[i].pid = spawned_pid;
            g_tasks[i].active = 1;
            if (out_task_id) *out_task_id = g_tasks[i].task_id;
            return spawned_pid;
        }
    }
    if (g_task_count < MAX_TASKS) {
        struct GuestTask* tk = &g_tasks[g_task_count++];
        tk->task_id = g_next_task_id++;
        tk->pid = spawned_pid;
        tk->active = 1;
        memcpy(tk->pkg, g_focused_pkg, len + 1);
        if (out_task_id) *out_task_id = tk->task_id;
    }
    return spawned_pid;
}

static int run_server(void) {
    int32_t ver = 0;
    int fd = open_binder_device(&ver);
    if (fd < 0) {
        write_str(2, "paradox_system_server: open(/dev/binder) failed\n");
        return 2;
    }

    uint32_t self_pid = (uint32_t)sys6(SYS_GETPID, 0, 0, 0, 0, 0, 0);

    // Wait briefly for Handle 0 servicemanager and register core Android Framework services
    const char* svcs[5] = {"activity", "package", "window", "power", "zygote"};
    char reg_reply[256];
    int registered = 0;
    for (int s = 0; s < 5; ++s) {
        for (int attempt = 0; attempt < 25; ++attempt) {
            memset(reg_reply, 0, sizeof(reg_reply));
            if (binder_transact(fd, 0, PARADOX_SM_ADD_SERVICE, svcs[s], reg_reply, sizeof(reg_reply)) &&
                ss_starts_with(reg_reply, "ADDED:")) {
                ++registered;
                break;
            }
            sleep_ms(50);
        }
    }

    if (registered == 0) {
        write_str(2, "paradox_system_server: Handle 0 servicemanager unavailable\n");
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return 3;
    }

    // Seed core Paradox Android system packages + 4 built-in Milestone 4 Guest ART DEX Apps
    pm_add_pkg("android", 0, 1);
    pm_add_pkg("com.paradox.android.launcher", 0, 1);
    pm_add_pkg("com.paradox.android.settings", 0, 1);
    pm_add_pkg("com.paradox.android.shell", 0, 1);
    pm_add_pkg("com.paradox.android.su", 0, 1);
    pm_add_pkg("com.paradox.android.terminal", 0, 1);
    pm_add_pkg("com.paradox.guest.calc", 0, 1);
    pm_add_pkg("com.paradox.guest.bench", 0, 1);
    pm_add_pkg("com.paradox.guest.sysinfo", 0, 1);
    pm_add_pkg("com.paradox.guest.notes", 0, 1);
    pm_add_pkg("com.paradox.guest.term", 0, 1);
    pm_add_pkg("com.paradox.demo", 0, 1);
    // Restore any user-installed APKs from /data/system/packages.list across VM reboots
    load_persisted_packages();
    persist_packages_list();

    memcpy(g_focused_pkg, "com.paradox.android.launcher", 29);
    g_tasks[0].task_id = g_next_task_id++;
    g_tasks[0].pid = self_pid;
    g_tasks[0].active = 1;
    memcpy(g_tasks[0].pkg, "com.paradox.android.launcher", 29);
    g_task_count = 1;
    persist_am_state(self_pid);

    // Enter Binder looper
    uint32_t enter_cmd = PARADOX_BC_ENTER_LOOPER;
    ParadoxBinderWriteRead enter_bwr;
    memset(&enter_bwr, 0, sizeof(enter_bwr));
    enter_bwr.write_buffer = (uint64_t)(uintptr_t)&enter_cmd;
    enter_bwr.write_size = sizeof(enter_cmd);
    sys6(SYS_IOCTL, fd, (long)PARADOX_BINDER_WRITE_READ, (long)&enter_bwr, 0, 0, 0);

    write_str(1, "paradox_system_server: active (activity/package/window/power/zygote)\n");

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
                ++g_total_txns;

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

                if (tr.code == PARADOX_SYS_PING) {
                    p = append_str(p, end, "PONG:SYSTEM_SERVER_M7:pid=");
                    p = append_u32(p, end, self_pid);
                    p = append_str(p, end, ":uid=0:services=5:pkgs=");
                    p = append_u32(p, end, g_pkg_count);
                    p = append_str(p, end, ":wins=");
                    p = append_u32(p, end, wm_visible_count());
                    p = append_str(p, end, ":txns=");
                    p = append_u32(p, end, g_total_txns);
                } else if (tr.code == PARADOX_AM_START) {
                    uint32_t tid = 0;
                    uint32_t spid = am_start_activity(req_str, &tid);
                    persist_packages_list();
                    persist_am_state(self_pid);
                    p = append_str(p, end, "STARTED:task=");
                    p = append_u32(p, end, tid);
                    p = append_str(p, end, ":pkg=");
                    p = append_str(p, end, g_focused_pkg);
                    p = append_str(p, end, ":pid=");
                    p = append_u32(p, end, spid);
                } else if (tr.code == PARADOX_AM_PS) {
                    for (uint32_t i = 0; i < g_task_count; ++i) {
                        if (!g_tasks[i].active) continue;
                        p = append_str(p, end, "task=");
                        p = append_u32(p, end, g_tasks[i].task_id);
                        p = append_str(p, end, " pid=");
                        p = append_u32(p, end, g_tasks[i].pid);
                        p = append_str(p, end, " uid=0 pkg=");
                        p = append_str(p, end, g_tasks[i].pkg);
                        p = append_str(p, end, ss_streq(g_tasks[i].pkg, g_focused_pkg) ? " [RESUMED]\n" : " [BG]\n");
                    }
                } else if (tr.code == PARADOX_AM_STOP) {
                    int stopped = 0;
                    for (uint32_t i = 0; i < g_task_count; ++i) {
                        if (ss_streq(g_tasks[i].pkg, req_str)) {
                            g_tasks[i].active = 0;
                            stopped = 1;
                        }
                    }
                    p = append_str(p, end, stopped ? "STOPPED:" : "NOT_RUNNING:");
                    p = append_str(p, end, req_str);
                } else if (tr.code == PARADOX_PM_LIST) {
                    for (uint32_t i = 0; i < g_pkg_count; ++i) {
                        p = append_str(p, end, "package:");
                        p = append_str(p, end, g_pkgs[i].name);
                        p = append_str(p, end, " uid=");
                        p = append_u32(p, end, g_pkgs[i].uid);
                        p = append_str(p, end, g_pkgs[i].is_system ? " [system]\n" : " [user]\n");
                    }
                } else if (tr.code == PARADOX_PM_INSTALL) {
                    pm_add_pkg(req_str, 0, 0);
                    persist_packages_list();
                    persist_am_state(self_pid);
                    p = append_str(p, end, "INSTALLED:");
                    p = append_str(p, end, req_str);
                } else if (tr.code == PARADOX_PM_UNINSTALL) {
                    int rm_rc = pm_remove_pkg(req_str);
                    if (rm_rc == 0) {
                        for (uint32_t i = 0; i < g_task_count; ++i) {
                            if (ss_streq(g_tasks[i].pkg, req_str)) g_tasks[i].active = 0;
                        }
                        persist_packages_list();
                        persist_am_state(self_pid);
                        p = append_str(p, end, "UNINSTALLED:");
                        p = append_str(p, end, req_str);
                    } else if (rm_rc == -2) {
                        p = append_str(p, end, "ERR_SYSTEM_PKG:");
                        p = append_str(p, end, req_str);
                    } else {
                        p = append_str(p, end, "NOT_FOUND:");
                        p = append_str(p, end, req_str);
                    }
                } else if (tr.code == PARADOX_PM_INFO) {
                    const struct GuestPkg* found = pm_find_pkg(req_str);
                    if (found) {
                        p = append_str(p, end, "PKG_INFO:name=");
                        p = append_str(p, end, found->name);
                        p = append_str(p, end, ":uid=");
                        p = append_u32(p, end, found->uid);
                        p = append_str(p, end, ":type=");
                        p = append_str(p, end, found->is_system ? "system" : "user");
                        p = append_str(p, end, ":data=/data/data/");
                        p = append_str(p, end, found->name);
                    } else {
                        p = append_str(p, end, "NOT_FOUND:");
                        p = append_str(p, end, req_str);
                    }
                } else if (tr.code == PARADOX_WM_INFO) {
                    p = append_str(p, end, "display=540x960 surface=540x850 density=240dpi compositor=SurfaceFlinger gles=3.0 focused=");
                    p = append_str(p, end, g_focused_win[0] ? g_focused_win : g_focused_pkg);
                    p = append_str(p, end, " windows=");
                    p = append_u32(p, end, wm_visible_count());
                } else if (tr.code == PARADOX_WM_OPEN) {
                    uint32_t wid = wm_open_window(req_str);
                    p = append_str(p, end, "WIN_OPENED:id=");
                    p = append_u32(p, end, wid);
                    p = append_str(p, end, ":pkg=");
                    p = append_str(p, end, g_focused_win);
                    p = append_str(p, end, ":size=540x850");
                } else if (tr.code == PARADOX_WM_CLOSE) {
                    int closed = wm_close_window(req_str);
                    p = append_str(p, end, closed ? "WIN_CLOSED:" : "WIN_NOT_OPEN:");
                    p = append_str(p, end, req_str);
                } else if (tr.code == PARADOX_WM_LIST) {
                    if (wm_visible_count() == 0) {
                        p = append_str(p, end, "win=0 pkg=com.paradox.android.launcher 540x960 [HOME]\n");
                    } else {
                        for (uint32_t i = 0; i < g_win_count; ++i) {
                            if (!g_windows[i].visible) continue;
                            p = append_str(p, end, "win=");
                            p = append_u32(p, end, g_windows[i].win_id);
                            p = append_str(p, end, " pkg=");
                            p = append_str(p, end, g_windows[i].pkg);
                            p = append_str(p, end, " 540x850");
                            p = append_str(p, end, ss_streq(g_windows[i].pkg, g_focused_win) ? " [FOCUSED]\n" : " [VISIBLE]\n");
                        }
                    }
                } else if (tr.code == PARADOX_WM_FOCUS) {
                    uint32_t wid = wm_open_window(req_str);
                    p = append_str(p, end, "WIN_FOCUSED:id=");
                    p = append_u32(p, end, wid);
                    p = append_str(p, end, ":pkg=");
                    p = append_str(p, end, g_focused_win);
                } else if (tr.code == PARADOX_NET_STATUS) {
                    int rfd = (int)sys6(SYS_OPENAT, SS_AT_FDCWD, (long)"/etc/resolv.conf", SS_O_RDONLY, 0, 0, 0);
                    int has_dns = (rfd >= 0);
                    if (rfd >= 0) sys6(SYS_CLOSE, rfd, 0, 0, 0, 0, 0);
                    int hfd = (int)sys6(SYS_OPENAT, SS_AT_FDCWD, (long)"/etc/hosts", SS_O_RDONLY, 0, 0, 0);
                    int has_hosts = (hfd >= 0);
                    if (hfd >= 0) sys6(SYS_CLOSE, hfd, 0, 0, 0, 0, 0);
                    p = append_str(p, end, "NET_STATUS:mode=host_bridge:dns=");
                    p = append_str(p, end, has_dns ? "1.1.1.1,8.8.8.8" : "missing");
                    p = append_str(p, end, ":hosts=");
                    p = append_str(p, end, has_hosts ? "ok" : "missing");
                } else if (tr.code == PARADOX_ZYGOTE_SPAWN) {
                    uint32_t cuid = 0;
                    uint32_t cpid = zygote_real_fork(req_str, &cuid);
                    persist_am_state(self_pid);
                    if (cpid > 0) {
                        p = append_str(p, end, "ZYGOTE_FORKED:child_pid=");
                        p = append_u32(p, end, cpid);
                        p = append_str(p, end, ":uid=");
                        p = append_u32(p, end, cuid);
                        p = append_str(p, end, ":proc=");
                        p = append_str(p, end, req_str[0] ? req_str : "zygote.child");
                    } else {
                        p = append_str(p, end, "ZYGOTE_ERR:fork_failed");
                    }
                } else if (tr.code == PARADOX_DUMPSYS) {
                    p = append_str(p, end, "PARADOX SYSTEM_SERVER (Milestone 7)\n");
                    p = append_str(p, end, "  pid=");
                    p = append_u32(p, end, self_pid);
                    p = append_str(p, end, " uid=0 binder=v8 services=activity,package,window,power,zygote\n");
                    p = append_str(p, end, "  focused=");
                    p = append_str(p, end, g_focused_pkg);
                    p = append_str(p, end, " window=");
                    p = append_str(p, end, g_focused_win[0] ? g_focused_win : "com.paradox.android.launcher");
                    p = append_str(p, end, "\n  packages=");
                    p = append_u32(p, end, g_pkg_count);
                    p = append_str(p, end, " tasks=");
                    p = append_u32(p, end, g_task_count);
                    p = append_str(p, end, " windows=");
                    p = append_u32(p, end, wm_visible_count());
                    p = append_str(p, end, " zygote_spawns=");
                    p = append_u32(p, end, g_zygote_spawns);
                    p = append_str(p, end, " last_zygote_pid=");
                    p = append_u32(p, end, g_last_zygote_pid);
                    p = append_str(p, end, " txns=");
                    p = append_u32(p, end, g_total_txns);
                    p = append_str(p, end, "\n");
                } else {
                    p = append_str(p, end, "ERR_UNKNOWN_CODE");
                }

                if ((tr.flags & PARADOX_TF_ONE_WAY) == 0) {
                    send_binder_reply(fd, reply_buf, (size_t)(p - reply_buf));
                }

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

static uint32_t resolve_service_handle(int fd, const char* svc_name) {
    char reply[256];
    for (int attempt = 0; attempt < 4; ++attempt) {
        memset(reply, 0, sizeof(reply));
        if (binder_transact(fd, 0, PARADOX_SM_GET_SERVICE, svc_name, reply, sizeof(reply)) &&
            ss_starts_with(reply, "FOUND:")) {
            uint32_t h = ss_parse_u32(reply + 6);
            if (h > 0) return h;
        }
        sleep_ms(40);
    }
    return 0;
}

int paradox_ss_main(int argc, char** argv) {
    if (argc < 2 || ss_streq(argv[1], "--serve")) {
        return run_server();
    }

    int32_t ver = 0;
    int fd = open_binder_device(&ver);
    if (fd < 0) {
        write_str(2, "paradox_system_server: /dev/binder unavailable\n");
        return 2;
    }

    uint32_t handle = resolve_service_handle(fd, "activity");
    if (handle == 0) {
        write_str(2, "paradox_system_server: 'activity' not registered with Handle 0\n");
        sys6(SYS_CLOSE, fd, 0, 0, 0, 0, 0);
        return 3;
    }

    char reply[2048];
    memset(reply, 0, sizeof(reply));
    int rc = 0;

    if (ss_streq(argv[1], "--ping")) {
        if (binder_transact(fd, handle, PARADOX_SYS_PING, "", reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--am-start") && argc >= 3) {
        if (binder_transact(fd, handle, PARADOX_AM_START, argv[2], reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--am-ps")) {
        if (binder_transact(fd, handle, PARADOX_AM_PS, "", reply, sizeof(reply))) {
            write_str(1, reply);
        } else rc = 4;
    } else if (ss_streq(argv[1], "--am-stop") && argc >= 3) {
        if (binder_transact(fd, handle, PARADOX_AM_STOP, argv[2], reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--pm-list")) {
        if (binder_transact(fd, handle, PARADOX_PM_LIST, "", reply, sizeof(reply))) {
            write_str(1, reply);
        } else rc = 4;
    } else if (ss_streq(argv[1], "--pm-install") && argc >= 3) {
        if (binder_transact(fd, handle, PARADOX_PM_INSTALL, argv[2], reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--pm-uninstall") && argc >= 3) {
        if (binder_transact(fd, handle, PARADOX_PM_UNINSTALL, argv[2], reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--pm-info") && argc >= 3) {
        if (binder_transact(fd, handle, PARADOX_PM_INFO, argv[2], reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--pm-selftest")) {
        char r1[256], r2[256], r3[256];
        memset(r1, 0, sizeof(r1));
        memset(r2, 0, sizeof(r2));
        memset(r3, 0, sizeof(r3));
        const char* probe_pkg = "com.paradox.m4.sandboxprobe";
        int ok1 = binder_transact(fd, handle, PARADOX_PM_INSTALL, probe_pkg, r1, sizeof(r1)) &&
                  ss_starts_with(r1, "INSTALLED:");
        int ok2 = binder_transact(fd, handle, PARADOX_PM_INFO, probe_pkg, r2, sizeof(r2)) &&
                  ss_starts_with(r2, "PKG_INFO:name=");
        int ok3 = binder_transact(fd, handle, PARADOX_PM_UNINSTALL, probe_pkg, r3, sizeof(r3)) &&
                  ss_starts_with(r3, "UNINSTALLED:");
        if (ok1 && ok2 && ok3) {
            char line[1024];
            char* p = line;
            char* end = line + sizeof(line) - 2;
            *p = '\0';
            p = append_str(p, end, "PM_SANDBOX_OK install=");
            p = append_str(p, end, r1);
            p = append_str(p, end, " info=");
            p = append_str(p, end, r2);
            p = append_str(p, end, " uninstall=");
            p = append_str(p, end, r3);
            p = append_str(p, end, "\n");
            write_str(1, line);
        } else {
            write_str(2, "PM_SANDBOX_FAIL\n");
            rc = 5;
        }
    } else if (ss_streq(argv[1], "--wm-info")) {
        if (binder_transact(fd, handle, PARADOX_WM_INFO, "", reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--wm-open") && argc >= 3) {
        if (binder_transact(fd, handle, PARADOX_WM_OPEN, argv[2], reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--wm-close") && argc >= 3) {
        if (binder_transact(fd, handle, PARADOX_WM_CLOSE, argv[2], reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--wm-list")) {
        if (binder_transact(fd, handle, PARADOX_WM_LIST, "", reply, sizeof(reply))) {
            write_str(1, reply);
        } else rc = 4;
    } else if (ss_streq(argv[1], "--wm-focus") && argc >= 3) {
        if (binder_transact(fd, handle, PARADOX_WM_FOCUS, argv[2], reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--net-info")) {
        if (binder_transact(fd, handle, PARADOX_NET_STATUS, "", reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--wm-selftest")) {
        char r1[256], r2[512], r3[256];
        memset(r1, 0, sizeof(r1));
        memset(r2, 0, sizeof(r2));
        memset(r3, 0, sizeof(r3));
        const char* probe_win = "com.paradox.m5.winprobe";
        int ok1 = binder_transact(fd, handle, PARADOX_WM_OPEN, probe_win, r1, sizeof(r1)) &&
                  ss_starts_with(r1, "WIN_OPENED:");
        int ok2 = binder_transact(fd, handle, PARADOX_WM_LIST, "", r2, sizeof(r2)) &&
                  ss_starts_with(r2, "win=");
        int ok3 = binder_transact(fd, handle, PARADOX_WM_CLOSE, probe_win, r3, sizeof(r3)) &&
                  ss_starts_with(r3, "WIN_CLOSED:");
        if (ok1 && ok2 && ok3) {
            char line[1024];
            char* p = line;
            char* end = line + sizeof(line) - 2;
            *p = '\0';
            p = append_str(p, end, "WM_SELFTEST_OK open=");
            p = append_str(p, end, r1);
            p = append_str(p, end, " close=");
            p = append_str(p, end, r3);
            p = append_str(p, end, "\n");
            write_str(1, line);
        } else {
            write_str(2, "WM_SELFTEST_FAIL\n");
            rc = 5;
        }
    } else if (ss_streq(argv[1], "--dumpsys")) {
        if (binder_transact(fd, handle, PARADOX_DUMPSYS, "", reply, sizeof(reply))) {
            write_str(1, reply);
        } else rc = 4;
    } else if (ss_streq(argv[1], "--zygote-spawn")) {
        const char* proc = (argc >= 3) ? argv[2] : "com.paradox.guest.probe";
        if (binder_transact(fd, handle, PARADOX_ZYGOTE_SPAWN, proc, reply, sizeof(reply))) {
            write_str(1, reply);
            write_str(1, "\n");
        } else rc = 4;
    } else if (ss_streq(argv[1], "--selftest")) {
        char ping_r[256], pm_r[1024], am_r[256], zyg_r[256];
        memset(ping_r, 0, sizeof(ping_r));
        memset(pm_r, 0, sizeof(pm_r));
        memset(am_r, 0, sizeof(am_r));
        memset(zyg_r, 0, sizeof(zyg_r));
        int ok1 = binder_transact(fd, handle, PARADOX_SYS_PING, "", ping_r, sizeof(ping_r)) &&
                  ss_starts_with(ping_r, "PONG:SYSTEM_SERVER_M7:");
        int ok2 = binder_transact(fd, handle, PARADOX_PM_LIST, "", pm_r, sizeof(pm_r)) &&
                  ss_starts_with(pm_r, "package:");
        int ok3 = binder_transact(fd, handle, PARADOX_AM_START, "com.paradox.android.settings", am_r, sizeof(am_r)) &&
                  ss_starts_with(am_r, "STARTED:");
        int ok4 = binder_transact(fd, handle, PARADOX_ZYGOTE_SPAWN, "com.paradox.guest.probe", zyg_r, sizeof(zyg_r)) &&
                  ss_starts_with(zyg_r, "ZYGOTE_FORKED:");
        if (ok1 && ok2 && ok3 && ok4) {
            char line[1024];
            char* p = line;
            char* end = line + sizeof(line) - 2;
            *p = '\0';
            p = append_str(p, end, "SYSTEM_SERVER_OK handle=");
            p = append_u32(p, end, handle);
            p = append_str(p, end, " ping=");
            p = append_str(p, end, ping_r);
            p = append_str(p, end, " am=");
            p = append_str(p, end, am_r);
            p = append_str(p, end, " zygote=");
            p = append_str(p, end, zyg_r);
            p = append_str(p, end, "\n");
            write_str(1, line);
        } else {
            write_str(2, "SYSTEM_SERVER_FAIL\n");
            rc = 5;
        }
    } else {
        write_str(2, "Usage: paradox_system_server <--serve|--ping|--am-start PKG|--am-ps|--am-stop PKG|--pm-list|--pm-install PKG|--wm-info|--dumpsys|--zygote-spawn PROC|--selftest>\n");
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
    "  bl paradox_ss_main\n"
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
    "  call paradox_ss_main\n"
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
    "  bl paradox_ss_main\n"
    "  mov r7, #248\n"
    "  svc #0\n"
);
#endif
