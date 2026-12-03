/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * libparadox_io.so — Zero-dependency ELF GOT/PLT Native I/O Path Virtualizer.
 *
 * Allows guest apps running inside Paradox VM to see authentic `/storage/emulated/0`
 * and `/sdcard` paths across Java File APIs, libopenjdk.so, libjavacore.so,
 * libandroid_runtime.so, libsqlite.so, and guest native libraries — while transparently
 * redirecting all filesystem syscalls into the VM's isolated `<vmRootfs>/sdcard` directory
 * and reverse-mapping `realpath()` / `getcwd()` back to `/storage/emulated/0`.
 *
 * Design guarantees (Android 8–16 / API 26–36, ARM64 + ARM32 + x86_64):
 *  - Pure ELF GOT/PLT pointer swapping (supports DT_JMPREL, DT_RELA/DT_REL, and
 *    Android APS2 packed relocations DT_ANDROID_RELA/DT_ANDROID_REL).
 *  - ZERO .text executable code patching (100% W^X, SELinux, ARM64 PAC & BTI safe).
 *  - NEVER modifies libc.so, linker64, libart.so, or anti-cheat/protector libraries.
 *  - Preserves PT_GNU_RELRO read-only protections after atomic GOT updates.
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <link.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/time.h>
#include <sys/types.h>
#include <unistd.h>
#include <unordered_set>

#ifdef __ANDROID__
#include <android/log.h>
#include <jni.h>
#define IO_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "ParadoxIO", __VA_ARGS__)
#define IO_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "ParadoxIO", __VA_ARGS__)
#else
#define IO_LOGI(...) do {} while (0)
#define IO_LOGW(...) do {} while (0)
#endif

#ifndef DT_ANDROID_REL
#define DT_ANDROID_REL    (DT_LOOS + 2)
#define DT_ANDROID_RELSZ  (DT_LOOS + 3)
#define DT_ANDROID_RELA   (DT_LOOS + 4)
#define DT_ANDROID_RELASZ (DT_LOOS + 5)
#endif

#if defined(__LP64__)
#define PARADOX_ELF_R_SYM(i)  ELF64_R_SYM(i)
#define PARADOX_ELF_R_TYPE(i) ELF64_R_TYPE(i)
#else
#define PARADOX_ELF_R_SYM(i)  ELF32_R_SYM(i)
#define PARADOX_ELF_R_TYPE(i) ELF32_R_TYPE(i)
#endif

namespace {

constexpr const char* kVirtualSdcard = "/storage/emulated/0";
constexpr size_t kVirtualSdcardLen = 19; // strlen("/storage/emulated/0")

pthread_mutex_t g_hook_mutex = PTHREAD_MUTEX_INITIALIZER;
char g_vm_sdcard[PATH_MAX] = {0};
size_t g_vm_sdcard_len = 0;
char g_vm_sdcard_real[PATH_MAX] = {0};
size_t g_vm_sdcard_real_len = 0;
volatile bool g_installed = false;
std::unordered_set<uintptr_t> g_scanned_bases;

bool is_hex_char(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
}

// Rewrites `/storage/emulated/0`, `/sdcard`, `/mnt/sdcard`, `/storage/self/primary`,
// `/data/media/0`, and removable UUID `/storage/XXXX-XXXX` into `<g_vm_sdcard>`.
const char* rewrite_path_internal(const char* path, char* out, size_t out_cap) {
    if (!path || path[0] != '/' || g_vm_sdcard_len == 0 || !out || out_cap < 2) {
        return path;
    }
    if (strncmp(path, g_vm_sdcard, g_vm_sdcard_len) == 0 &&
        (path[g_vm_sdcard_len] == '\0' || path[g_vm_sdcard_len] == '/')) {
        return path;
    }

    static const struct {
        const char* prefix;
        size_t len;
    } kPrefixes[] = {
        {"/storage/emulated/0", 19},
        {"/storage/self/primary", 21},
        {"/mnt/sdcard", 11},
        {"/sdcard", 7},
        {"/data/media/0", 13},
    };

    for (const auto& p : kPrefixes) {
        if (strncmp(path, p.prefix, p.len) == 0 &&
            (path[p.len] == '\0' || path[p.len] == '/')) {
            const char* suffix = path + p.len;
            size_t suffix_len = strlen(suffix);
            if (g_vm_sdcard_len + suffix_len >= out_cap) return path;
            memcpy(out, g_vm_sdcard, g_vm_sdcard_len);
            memcpy(out + g_vm_sdcard_len, suffix, suffix_len + 1);
            return out;
        }
    }

    // Removable SD card UUID mount: /storage/XXXX-XXXX or /storage/XXXX-XXXX/...
    if (strncmp(path, "/storage/", 9) == 0) {
        const char* vol = path + 9;
        size_t i = 0;
        while (vol[i] != '\0' && vol[i] != '/' && i < 10) ++i;
        if (i == 9 && vol[4] == '-') {
            bool all_hex = true;
            for (size_t j = 0; j < 9; ++j) {
                if (j == 4) continue;
                if (!is_hex_char(vol[j])) {
                    all_hex = false;
                    break;
                }
            }
            if (all_hex) {
                const char* suffix = vol + 9;
                size_t suffix_len = strlen(suffix);
                if (g_vm_sdcard_len + suffix_len >= out_cap) return path;
                memcpy(out, g_vm_sdcard, g_vm_sdcard_len);
                memcpy(out + g_vm_sdcard_len, suffix, suffix_len + 1);
                return out;
            }
        }
    }

    return path;
}

// Reverse-maps `<g_vm_sdcard>` (and its canonicalized `realpath` form, e.g. /data/data vs /data/user/0)
// back to `/storage/emulated/0` for `realpath()` and `getcwd()`.
const char* reverse_path_internal(const char* resolved, char* out, size_t out_cap) {
    if (!resolved || g_vm_sdcard_len == 0 || !out || out_cap < kVirtualSdcardLen + 1) {
        return resolved;
    }
    auto try_reverse = [&](const char* base, size_t base_len) -> const char* {
        if (base_len == 0) return nullptr;
        if (strncmp(resolved, base, base_len) == 0 &&
            (resolved[base_len] == '\0' || resolved[base_len] == '/')) {
            const char* suffix = resolved + base_len;
            size_t suffix_len = strlen(suffix);
            if (kVirtualSdcardLen + suffix_len >= out_cap) return nullptr;
            memcpy(out, kVirtualSdcard, kVirtualSdcardLen);
            memcpy(out + kVirtualSdcardLen, suffix, suffix_len + 1);
            return out;
        }
        return nullptr;
    };
    if (const char* mapped = try_reverse(g_vm_sdcard, g_vm_sdcard_len)) return mapped;
    if (g_vm_sdcard_real_len > 0) {
        if (const char* mapped = try_reverse(g_vm_sdcard_real, g_vm_sdcard_real_len)) return mapped;
    }
    return resolved;
}

// -----------------------------------------------------------------------------
// Real libc function pointers (resolved directly via dlsym / direct linkage;
// libparadox_io.so NEVER patches itself or libc.so so these never recurse!)
// -----------------------------------------------------------------------------

using fn_open_t = int (*)(const char*, int, ...);
using fn_open_2_t = int (*)(const char*, int);
using fn_openat_t = int (*)(int, const char*, int, ...);
using fn_openat_2_t = int (*)(int, const char*, int);
using fn_creat_t = int (*)(const char*, mode_t);
using fn_fopen_t = FILE* (*)(const char*, const char*);
using fn_freopen_t = FILE* (*)(const char*, const char*, FILE*);
using fn_opendir_t = DIR* (*)(const char*);
using fn_scandir_t = int (*)(const char*, struct dirent***, int (*)(const struct dirent*), int (*)(const struct dirent**, const struct dirent**));
using fn_stat_t = int (*)(const char*, struct stat*);
using fn_stat64_t = int (*)(const char*, void*);
using fn_fstatat_t = int (*)(int, const char*, struct stat*, int);
using fn_fstatat64_t = int (*)(int, const char*, void*, int);
using fn_access_t = int (*)(const char*, int);
using fn_faccessat_t = int (*)(int, const char*, int, int);
using fn_statfs_t = int (*)(const char*, struct statfs*);
using fn_statfs64_t = int (*)(const char*, void*);
using fn_statvfs_t = int (*)(const char*, struct statvfs*);
using fn_statvfs64_t = int (*)(const char*, void*);
using fn_chmod_t = int (*)(const char*, mode_t);
using fn_fchmodat_t = int (*)(int, const char*, mode_t, int);
using fn_chown_t = int (*)(const char*, uid_t, gid_t);
using fn_fchownat_t = int (*)(int, const char*, uid_t, gid_t, int);
using fn_utimensat_t = int (*)(int, const char*, const struct timespec[2], int);
using fn_utimes_t = int (*)(const char*, const struct timeval[2]);
using fn_truncate_t = int (*)(const char*, off_t);
using fn_truncate64_t = int (*)(const char*, int64_t);
using fn_mkdir_t = int (*)(const char*, mode_t);
using fn_mkdirat_t = int (*)(int, const char*, mode_t);
using fn_rmdir_t = int (*)(const char*);
using fn_unlink_t = int (*)(const char*);
using fn_unlinkat_t = int (*)(int, const char*, int);
using fn_remove_t = int (*)(const char*);
using fn_rename_t = int (*)(const char*, const char*);
using fn_renameat_t = int (*)(int, const char*, int, const char*);
using fn_renameat2_t = int (*)(int, const char*, int, const char*, unsigned int);
using fn_link_t = int (*)(const char*, const char*);
using fn_linkat_t = int (*)(int, const char*, int, const char*, int);
using fn_symlink_t = int (*)(const char*, const char*);
using fn_symlinkat_t = int (*)(const char*, int, const char*);
using fn_readlink_t = ssize_t (*)(const char*, char*, size_t);
using fn_readlinkat_t = ssize_t (*)(int, const char*, char*, size_t);
using fn_realpath_t = char* (*)(const char*, char*);
using fn_chdir_t = int (*)(const char*);
using fn_getcwd_t = char* (*)(char*, size_t);

// Optional 64-bit / fortify symbols resolved dynamically via dlsym
fn_open_t g_real_open64 = nullptr;
fn_open_2_t g_real_open_2 = nullptr;
fn_open_2_t g_real_open64_2 = nullptr;
fn_openat_t g_real_openat64 = nullptr;
fn_openat_2_t g_real_openat_2 = nullptr;
fn_openat_2_t g_real_openat64_2 = nullptr;
fn_creat_t g_real_creat64 = nullptr;
fn_fopen_t g_real_fopen64 = nullptr;
fn_freopen_t g_real_freopen64 = nullptr;
fn_stat64_t g_real_stat64 = nullptr;
fn_stat64_t g_real_lstat64 = nullptr;
fn_fstatat64_t g_real_fstatat64 = nullptr;
fn_statfs64_t g_real_statfs64 = nullptr;
fn_statvfs64_t g_real_statvfs64 = nullptr;
fn_truncate64_t g_real_truncate64 = nullptr;
fn_renameat2_t g_real_renameat2 = nullptr;

// glibc x86_64 uses __xstat / __lxstat / __fxstatat on older distros (not needed on Android Bionic)
#if !defined(__ANDROID__)
using fn_xstat_t = int (*)(int, const char*, struct stat*);
using fn_fxstatat_t = int (*)(int, int, const char*, struct stat*, int);
fn_xstat_t g_real_xstat = nullptr;
fn_xstat_t g_real_lxstat = nullptr;
fn_fxstatat_t g_real_fxstatat = nullptr;
#endif

void resolve_dynamic_real_symbols() {
    g_real_open64 = reinterpret_cast<fn_open_t>(dlsym(RTLD_DEFAULT, "open64"));
    g_real_open_2 = reinterpret_cast<fn_open_2_t>(dlsym(RTLD_DEFAULT, "__open_2"));
    g_real_open64_2 = reinterpret_cast<fn_open_2_t>(dlsym(RTLD_DEFAULT, "__open64_2"));
    g_real_openat64 = reinterpret_cast<fn_openat_t>(dlsym(RTLD_DEFAULT, "openat64"));
    g_real_openat_2 = reinterpret_cast<fn_openat_2_t>(dlsym(RTLD_DEFAULT, "__openat_2"));
    g_real_openat64_2 = reinterpret_cast<fn_openat_2_t>(dlsym(RTLD_DEFAULT, "__openat64_2"));
    g_real_creat64 = reinterpret_cast<fn_creat_t>(dlsym(RTLD_DEFAULT, "creat64"));
    g_real_fopen64 = reinterpret_cast<fn_fopen_t>(dlsym(RTLD_DEFAULT, "fopen64"));
    g_real_freopen64 = reinterpret_cast<fn_freopen_t>(dlsym(RTLD_DEFAULT, "freopen64"));
    g_real_stat64 = reinterpret_cast<fn_stat64_t>(dlsym(RTLD_DEFAULT, "stat64"));
    g_real_lstat64 = reinterpret_cast<fn_stat64_t>(dlsym(RTLD_DEFAULT, "lstat64"));
    g_real_fstatat64 = reinterpret_cast<fn_fstatat64_t>(dlsym(RTLD_DEFAULT, "fstatat64"));
    g_real_statfs64 = reinterpret_cast<fn_statfs64_t>(dlsym(RTLD_DEFAULT, "statfs64"));
    g_real_statvfs64 = reinterpret_cast<fn_statvfs64_t>(dlsym(RTLD_DEFAULT, "statvfs64"));
    g_real_truncate64 = reinterpret_cast<fn_truncate64_t>(dlsym(RTLD_DEFAULT, "truncate64"));
    g_real_renameat2 = reinterpret_cast<fn_renameat2_t>(dlsym(RTLD_DEFAULT, "renameat2"));
#if !defined(__ANDROID__)
    g_real_xstat = reinterpret_cast<fn_xstat_t>(dlsym(RTLD_DEFAULT, "__xstat"));
    g_real_lxstat = reinterpret_cast<fn_xstat_t>(dlsym(RTLD_DEFAULT, "__lxstat"));
    g_real_fxstatat = reinterpret_cast<fn_fxstatat_t>(dlsym(RTLD_DEFAULT, "__fxstatat"));
#endif
}

inline bool open_flags_need_mode(int flags) {
    if ((flags & O_CREAT) != 0) return true;
#ifdef O_TMPFILE
    if ((flags & O_TMPFILE) == O_TMPFILE) return true;
#endif
    return false;
}

// -----------------------------------------------------------------------------
// POSIX Hook Implementations
// -----------------------------------------------------------------------------

int hook_open(const char* pathname, int flags, ...) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    if (open_flags_need_mode(flags)) {
        va_list ap;
        va_start(ap, flags);
        mode_t mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
        return ::open(p, flags, mode);
    }
    return ::open(p, flags);
}

int hook_open64(const char* pathname, int flags, ...) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    if (open_flags_need_mode(flags)) {
        va_list ap;
        va_start(ap, flags);
        mode_t mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
        return g_real_open64 ? g_real_open64(p, flags, mode) : ::open(p, flags, mode);
    }
    return g_real_open64 ? g_real_open64(p, flags) : ::open(p, flags);
}

int hook_open_2(const char* pathname, int flags) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    if (g_real_open_2) return g_real_open_2(p, flags);
    return ::open(p, flags);
}

int hook_open64_2(const char* pathname, int flags) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    if (g_real_open64_2) return g_real_open64_2(p, flags);
    if (g_real_open64) return g_real_open64(p, flags);
    return ::open(p, flags);
}

int hook_openat(int dirfd, const char* pathname, int flags, ...) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    if (open_flags_need_mode(flags)) {
        va_list ap;
        va_start(ap, flags);
        mode_t mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
        return ::openat(dirfd, p, flags, mode);
    }
    return ::openat(dirfd, p, flags);
}

int hook_openat64(int dirfd, const char* pathname, int flags, ...) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    if (open_flags_need_mode(flags)) {
        va_list ap;
        va_start(ap, flags);
        mode_t mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
        return g_real_openat64 ? g_real_openat64(dirfd, p, flags, mode) : ::openat(dirfd, p, flags, mode);
    }
    return g_real_openat64 ? g_real_openat64(dirfd, p, flags) : ::openat(dirfd, p, flags);
}

int hook_openat_2(int dirfd, const char* pathname, int flags) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    if (g_real_openat_2) return g_real_openat_2(dirfd, p, flags);
    return ::openat(dirfd, p, flags);
}

int hook_openat64_2(int dirfd, const char* pathname, int flags) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    if (g_real_openat64_2) return g_real_openat64_2(dirfd, p, flags);
    if (g_real_openat64) return g_real_openat64(dirfd, p, flags);
    return ::openat(dirfd, p, flags);
}

int hook_creat(const char* pathname, mode_t mode) {
    char buf[PATH_MAX];
    return ::creat(rewrite_path_internal(pathname, buf, sizeof(buf)), mode);
}

int hook_creat64(const char* pathname, mode_t mode) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    return g_real_creat64 ? g_real_creat64(p, mode) : ::creat(p, mode);
}

FILE* hook_fopen(const char* pathname, const char* mode) {
    char buf[PATH_MAX];
    return ::fopen(rewrite_path_internal(pathname, buf, sizeof(buf)), mode);
}

FILE* hook_fopen64(const char* pathname, const char* mode) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    return g_real_fopen64 ? g_real_fopen64(p, mode) : ::fopen(p, mode);
}

FILE* hook_freopen(const char* pathname, const char* mode, FILE* stream) {
    char buf[PATH_MAX];
    return ::freopen(rewrite_path_internal(pathname, buf, sizeof(buf)), mode, stream);
}

FILE* hook_freopen64(const char* pathname, const char* mode, FILE* stream) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    return g_real_freopen64 ? g_real_freopen64(p, mode, stream) : ::freopen(p, mode, stream);
}

DIR* hook_opendir(const char* name) {
    char buf[PATH_MAX];
    return ::opendir(rewrite_path_internal(name, buf, sizeof(buf)));
}

int hook_scandir(const char* dirp, struct dirent*** namelist,
                 int (*filter)(const struct dirent*),
                 int (*compar)(const struct dirent**, const struct dirent**)) {
    char buf[PATH_MAX];
    return ::scandir(rewrite_path_internal(dirp, buf, sizeof(buf)), namelist, filter, compar);
}

int hook_stat(const char* pathname, struct stat* statbuf) {
    char buf[PATH_MAX];
    return ::stat(rewrite_path_internal(pathname, buf, sizeof(buf)), statbuf);
}

int hook_stat64(const char* pathname, void* statbuf) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    return g_real_stat64 ? g_real_stat64(p, statbuf) : ::stat(p, static_cast<struct stat*>(statbuf));
}

int hook_lstat(const char* pathname, struct stat* statbuf) {
    char buf[PATH_MAX];
    return ::lstat(rewrite_path_internal(pathname, buf, sizeof(buf)), statbuf);
}

int hook_lstat64(const char* pathname, void* statbuf) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    return g_real_lstat64 ? g_real_lstat64(p, statbuf) : ::lstat(p, static_cast<struct stat*>(statbuf));
}

int hook_fstatat(int dirfd, const char* pathname, struct stat* statbuf, int flags) {
    char buf[PATH_MAX];
    return ::fstatat(dirfd, rewrite_path_internal(pathname, buf, sizeof(buf)), statbuf, flags);
}

int hook_fstatat64(int dirfd, const char* pathname, void* statbuf, int flags) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    return g_real_fstatat64 ? g_real_fstatat64(dirfd, p, statbuf, flags)
                            : ::fstatat(dirfd, p, static_cast<struct stat*>(statbuf), flags);
}

#if !defined(__ANDROID__)
int hook_xstat(int ver, const char* pathname, struct stat* statbuf) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    return g_real_xstat ? g_real_xstat(ver, p, statbuf) : ::stat(p, statbuf);
}

int hook_lxstat(int ver, const char* pathname, struct stat* statbuf) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    return g_real_lxstat ? g_real_lxstat(ver, p, statbuf) : ::lstat(p, statbuf);
}

int hook_fxstatat(int ver, int dirfd, const char* pathname, struct stat* statbuf, int flags) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(pathname, buf, sizeof(buf));
    return g_real_fxstatat ? g_real_fxstatat(ver, dirfd, p, statbuf, flags)
                           : ::fstatat(dirfd, p, statbuf, flags);
}
#endif

int hook_access(const char* pathname, int mode) {
    char buf[PATH_MAX];
    return ::access(rewrite_path_internal(pathname, buf, sizeof(buf)), mode);
}

int hook_faccessat(int dirfd, const char* pathname, int mode, int flags) {
    char buf[PATH_MAX];
    return ::faccessat(dirfd, rewrite_path_internal(pathname, buf, sizeof(buf)), mode, flags);
}

int hook_statfs(const char* path, struct statfs* statbuf) {
    char buf[PATH_MAX];
    return ::statfs(rewrite_path_internal(path, buf, sizeof(buf)), statbuf);
}

int hook_statfs64(const char* path, void* statbuf) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(path, buf, sizeof(buf));
    return g_real_statfs64 ? g_real_statfs64(p, statbuf) : ::statfs(p, static_cast<struct statfs*>(statbuf));
}

int hook_statvfs(const char* path, struct statvfs* statbuf) {
    char buf[PATH_MAX];
    return ::statvfs(rewrite_path_internal(path, buf, sizeof(buf)), statbuf);
}

int hook_statvfs64(const char* path, void* statbuf) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(path, buf, sizeof(buf));
    return g_real_statvfs64 ? g_real_statvfs64(p, statbuf) : ::statvfs(p, static_cast<struct statvfs*>(statbuf));
}

int hook_chmod(const char* pathname, mode_t mode) {
    char buf[PATH_MAX];
    return ::chmod(rewrite_path_internal(pathname, buf, sizeof(buf)), mode);
}

int hook_fchmodat(int dirfd, const char* pathname, mode_t mode, int flags) {
    char buf[PATH_MAX];
    return ::fchmodat(dirfd, rewrite_path_internal(pathname, buf, sizeof(buf)), mode, flags);
}

int hook_chown(const char* pathname, uid_t owner, gid_t group) {
    char buf[PATH_MAX];
    return ::chown(rewrite_path_internal(pathname, buf, sizeof(buf)), owner, group);
}

int hook_lchown(const char* pathname, uid_t owner, gid_t group) {
    char buf[PATH_MAX];
    return ::lchown(rewrite_path_internal(pathname, buf, sizeof(buf)), owner, group);
}

int hook_fchownat(int dirfd, const char* pathname, uid_t owner, gid_t group, int flags) {
    char buf[PATH_MAX];
    return ::fchownat(dirfd, rewrite_path_internal(pathname, buf, sizeof(buf)), owner, group, flags);
}

int hook_utimensat(int dirfd, const char* pathname, const struct timespec times[2], int flags) {
    char buf[PATH_MAX];
    return ::utimensat(dirfd, rewrite_path_internal(pathname, buf, sizeof(buf)), times, flags);
}

int hook_utimes(const char* filename, const struct timeval times[2]) {
    char buf[PATH_MAX];
    return ::utimes(rewrite_path_internal(filename, buf, sizeof(buf)), times);
}

int hook_truncate(const char* path, off_t length) {
    char buf[PATH_MAX];
    return ::truncate(rewrite_path_internal(path, buf, sizeof(buf)), length);
}

int hook_truncate64(const char* path, int64_t length) {
    char buf[PATH_MAX];
    const char* p = rewrite_path_internal(path, buf, sizeof(buf));
    return g_real_truncate64 ? g_real_truncate64(p, length)
                             : ::truncate(p, static_cast<off_t>(length));
}

int hook_mkdir(const char* pathname, mode_t mode) {
    char buf[PATH_MAX];
    return ::mkdir(rewrite_path_internal(pathname, buf, sizeof(buf)), mode);
}

int hook_mkdirat(int dirfd, const char* pathname, mode_t mode) {
    char buf[PATH_MAX];
    return ::mkdirat(dirfd, rewrite_path_internal(pathname, buf, sizeof(buf)), mode);
}

int hook_rmdir(const char* pathname) {
    char buf[PATH_MAX];
    return ::rmdir(rewrite_path_internal(pathname, buf, sizeof(buf)));
}

int hook_unlink(const char* pathname) {
    char buf[PATH_MAX];
    return ::unlink(rewrite_path_internal(pathname, buf, sizeof(buf)));
}

int hook_unlinkat(int dirfd, const char* pathname, int flags) {
    char buf[PATH_MAX];
    return ::unlinkat(dirfd, rewrite_path_internal(pathname, buf, sizeof(buf)), flags);
}

int hook_remove(const char* pathname) {
    char buf[PATH_MAX];
    return ::remove(rewrite_path_internal(pathname, buf, sizeof(buf)));
}

int hook_rename(const char* oldpath, const char* newpath) {
    char b1[PATH_MAX];
    char b2[PATH_MAX];
    return ::rename(rewrite_path_internal(oldpath, b1, sizeof(b1)),
                    rewrite_path_internal(newpath, b2, sizeof(b2)));
}

int hook_renameat(int olddirfd, const char* oldpath, int newdirfd, const char* newpath) {
    char b1[PATH_MAX];
    char b2[PATH_MAX];
    return ::renameat(olddirfd, rewrite_path_internal(oldpath, b1, sizeof(b1)),
                      newdirfd, rewrite_path_internal(newpath, b2, sizeof(b2)));
}

int hook_renameat2(int olddirfd, const char* oldpath, int newdirfd, const char* newpath, unsigned int flags) {
    char b1[PATH_MAX];
    char b2[PATH_MAX];
    const char* p1 = rewrite_path_internal(oldpath, b1, sizeof(b1));
    const char* p2 = rewrite_path_internal(newpath, b2, sizeof(b2));
    if (g_real_renameat2) return g_real_renameat2(olddirfd, p1, newdirfd, p2, flags);
    if (flags == 0) return ::renameat(olddirfd, p1, newdirfd, p2);
    errno = ENOSYS;
    return -1;
}

int hook_link(const char* oldpath, const char* newpath) {
    char b1[PATH_MAX];
    char b2[PATH_MAX];
    return ::link(rewrite_path_internal(oldpath, b1, sizeof(b1)),
                  rewrite_path_internal(newpath, b2, sizeof(b2)));
}

int hook_linkat(int olddirfd, const char* oldpath, int newdirfd, const char* newpath, int flags) {
    char b1[PATH_MAX];
    char b2[PATH_MAX];
    return ::linkat(olddirfd, rewrite_path_internal(oldpath, b1, sizeof(b1)),
                    newdirfd, rewrite_path_internal(newpath, b2, sizeof(b2)), flags);
}

int hook_symlink(const char* target, const char* linkpath) {
    char buf[PATH_MAX];
    return ::symlink(target, rewrite_path_internal(linkpath, buf, sizeof(buf)));
}

int hook_symlinkat(const char* target, int newdirfd, const char* linkpath) {
    char buf[PATH_MAX];
    return ::symlinkat(target, newdirfd, rewrite_path_internal(linkpath, buf, sizeof(buf)));
}

ssize_t hook_readlink(const char* pathname, char* out, size_t bufsiz) {
    char buf[PATH_MAX];
    return ::readlink(rewrite_path_internal(pathname, buf, sizeof(buf)), out, bufsiz);
}

ssize_t hook_readlink_chk(const char* pathname, char* out, size_t bufsiz, size_t actual_size) {
    char buf[PATH_MAX];
    size_t cap = (bufsiz < actual_size) ? bufsiz : actual_size;
    return ::readlink(rewrite_path_internal(pathname, buf, sizeof(buf)), out, cap);
}

ssize_t hook_readlinkat(int dirfd, const char* pathname, char* out, size_t bufsiz) {
    char buf[PATH_MAX];
    return ::readlinkat(dirfd, rewrite_path_internal(pathname, buf, sizeof(buf)), out, bufsiz);
}

ssize_t hook_readlinkat_chk(int dirfd, const char* pathname, char* out, size_t bufsiz, size_t actual_size) {
    char buf[PATH_MAX];
    size_t cap = (bufsiz < actual_size) ? bufsiz : actual_size;
    return ::readlinkat(dirfd, rewrite_path_internal(pathname, buf, sizeof(buf)), out, cap);
}

char* hook_realpath(const char* path, char* resolved_path) {
    char in_buf[PATH_MAX];
    const char* target = rewrite_path_internal(path, in_buf, sizeof(in_buf));
    char tmp[PATH_MAX];
    char* res = ::realpath(target, tmp);
    if (!res) return nullptr;
    char out_buf[PATH_MAX];
    const char* virt = reverse_path_internal(res, out_buf, sizeof(out_buf));
    if (resolved_path != nullptr) {
        size_t len = strlen(virt);
        if (len >= PATH_MAX) len = PATH_MAX - 1;
        memcpy(resolved_path, virt, len);
        resolved_path[len] = '\0';
        return resolved_path;
    }
    return strdup(virt);
}

char* hook_realpath_chk(const char* path, char* resolved_path, size_t resolved_len) {
    if (resolved_path == nullptr) {
        return hook_realpath(path, nullptr);
    }
    char in_buf[PATH_MAX];
    const char* target = rewrite_path_internal(path, in_buf, sizeof(in_buf));
    char tmp[PATH_MAX];
    char* res = ::realpath(target, tmp);
    if (!res) return nullptr;
    char out_buf[PATH_MAX];
    const char* virt = reverse_path_internal(res, out_buf, sizeof(out_buf));
    size_t len = strlen(virt);
    if (resolved_len == 0) {
        errno = EINVAL;
        return nullptr;
    }
    if (len >= resolved_len) len = resolved_len - 1;
    memcpy(resolved_path, virt, len);
    resolved_path[len] = '\0';
    return resolved_path;
}

int hook_chdir(const char* path) {
    char buf[PATH_MAX];
    return ::chdir(rewrite_path_internal(path, buf, sizeof(buf)));
}

char* hook_getcwd(char* buf, size_t size) {
    char tmp[PATH_MAX];
    char* res = ::getcwd(tmp, sizeof(tmp));
    if (!res) return nullptr;
    char out_buf[PATH_MAX];
    const char* virt = reverse_path_internal(res, out_buf, sizeof(out_buf));
    size_t need = strlen(virt) + 1;
    if (buf == nullptr) {
        if (size != 0 && need > size) {
            errno = ERANGE;
            return nullptr;
        }
        size_t alloc_sz = (size > need) ? size : need;
        char* dup = static_cast<char*>(malloc(alloc_sz));
        if (!dup) {
            errno = ENOMEM;
            return nullptr;
        }
        memcpy(dup, virt, need);
        return dup;
    }
    if (need > size) {
        errno = ERANGE;
        return nullptr;
    }
    memcpy(buf, virt, need);
    return buf;
}

char* hook_getcwd_chk(char* buf, size_t len, size_t actual_size) {
    size_t cap = (len < actual_size) ? len : actual_size;
    return hook_getcwd(buf, cap);
}

// -----------------------------------------------------------------------------
// Hook Table Lookup
// -----------------------------------------------------------------------------

struct HookSpec {
    const char* sym;
    void* replacement;
};

const HookSpec kHookTable[] = {
    {"open", reinterpret_cast<void*>(hook_open)},
    {"open64", reinterpret_cast<void*>(hook_open64)},
    {"__open_2", reinterpret_cast<void*>(hook_open_2)},
    {"__open64_2", reinterpret_cast<void*>(hook_open64_2)},
    {"openat", reinterpret_cast<void*>(hook_openat)},
    {"openat64", reinterpret_cast<void*>(hook_openat64)},
    {"__openat_2", reinterpret_cast<void*>(hook_openat_2)},
    {"__openat64_2", reinterpret_cast<void*>(hook_openat64_2)},
    {"creat", reinterpret_cast<void*>(hook_creat)},
    {"creat64", reinterpret_cast<void*>(hook_creat64)},
    {"fopen", reinterpret_cast<void*>(hook_fopen)},
    {"fopen64", reinterpret_cast<void*>(hook_fopen64)},
    {"freopen", reinterpret_cast<void*>(hook_freopen)},
    {"freopen64", reinterpret_cast<void*>(hook_freopen64)},
    {"opendir", reinterpret_cast<void*>(hook_opendir)},
    {"scandir", reinterpret_cast<void*>(hook_scandir)},
    {"stat", reinterpret_cast<void*>(hook_stat)},
    {"stat64", reinterpret_cast<void*>(hook_stat64)},
    {"lstat", reinterpret_cast<void*>(hook_lstat)},
    {"lstat64", reinterpret_cast<void*>(hook_lstat64)},
    {"fstatat", reinterpret_cast<void*>(hook_fstatat)},
    {"fstatat64", reinterpret_cast<void*>(hook_fstatat64)},
#if !defined(__ANDROID__)
    {"__xstat", reinterpret_cast<void*>(hook_xstat)},
    {"__lxstat", reinterpret_cast<void*>(hook_lxstat)},
    {"__fxstatat", reinterpret_cast<void*>(hook_fxstatat)},
#endif
    {"access", reinterpret_cast<void*>(hook_access)},
    {"faccessat", reinterpret_cast<void*>(hook_faccessat)},
    {"statfs", reinterpret_cast<void*>(hook_statfs)},
    {"statfs64", reinterpret_cast<void*>(hook_statfs64)},
    {"statvfs", reinterpret_cast<void*>(hook_statvfs)},
    {"statvfs64", reinterpret_cast<void*>(hook_statvfs64)},
    {"chmod", reinterpret_cast<void*>(hook_chmod)},
    {"fchmodat", reinterpret_cast<void*>(hook_fchmodat)},
    {"chown", reinterpret_cast<void*>(hook_chown)},
    {"lchown", reinterpret_cast<void*>(hook_lchown)},
    {"fchownat", reinterpret_cast<void*>(hook_fchownat)},
    {"utimensat", reinterpret_cast<void*>(hook_utimensat)},
    {"utimes", reinterpret_cast<void*>(hook_utimes)},
    {"truncate", reinterpret_cast<void*>(hook_truncate)},
    {"truncate64", reinterpret_cast<void*>(hook_truncate64)},
    {"mkdir", reinterpret_cast<void*>(hook_mkdir)},
    {"mkdirat", reinterpret_cast<void*>(hook_mkdirat)},
    {"rmdir", reinterpret_cast<void*>(hook_rmdir)},
    {"unlink", reinterpret_cast<void*>(hook_unlink)},
    {"unlinkat", reinterpret_cast<void*>(hook_unlinkat)},
    {"remove", reinterpret_cast<void*>(hook_remove)},
    {"rename", reinterpret_cast<void*>(hook_rename)},
    {"renameat", reinterpret_cast<void*>(hook_renameat)},
    {"renameat2", reinterpret_cast<void*>(hook_renameat2)},
    {"link", reinterpret_cast<void*>(hook_link)},
    {"linkat", reinterpret_cast<void*>(hook_linkat)},
    {"symlink", reinterpret_cast<void*>(hook_symlink)},
    {"symlinkat", reinterpret_cast<void*>(hook_symlinkat)},
    {"readlink", reinterpret_cast<void*>(hook_readlink)},
    {"__readlink_chk", reinterpret_cast<void*>(hook_readlink_chk)},
    {"readlinkat", reinterpret_cast<void*>(hook_readlinkat)},
    {"__readlinkat_chk", reinterpret_cast<void*>(hook_readlinkat_chk)},
    {"realpath", reinterpret_cast<void*>(hook_realpath)},
    {"__realpath_chk", reinterpret_cast<void*>(hook_realpath_chk)},
    {"chdir", reinterpret_cast<void*>(hook_chdir)},
    {"getcwd", reinterpret_cast<void*>(hook_getcwd)},
    {"__getcwd_chk", reinterpret_cast<void*>(hook_getcwd_chk)},
};

void* lookup_hook(const char* sym_name) {
    if (!sym_name || sym_name[0] == '\0') return nullptr;
    for (const auto& entry : kHookTable) {
        if (strcmp(sym_name, entry.sym) == 0) {
            return entry.replacement;
        }
    }
    return nullptr;
}

// -----------------------------------------------------------------------------
// ELF GOT/PLT Patching Engine (DT_JMPREL + DT_RELA/DT_REL + DT_ANDROID_RELA/REL)
// -----------------------------------------------------------------------------

bool is_reloc_type_got_or_plt(uint32_t r_type) {
#if defined(__aarch64__)
    return r_type == R_AARCH64_JUMP_SLOT || r_type == R_AARCH64_GLOB_DAT || r_type == R_AARCH64_ABS64;
#elif defined(__arm__)
    return r_type == R_ARM_JUMP_SLOT || r_type == R_ARM_GLOB_DAT || r_type == R_ARM_ABS32;
#elif defined(__x86_64__)
    return r_type == R_X86_64_JUMP_SLOT || r_type == R_X86_64_GLOB_DAT || r_type == R_X86_64_64;
#elif defined(__i386__)
    return r_type == R_386_JMP_SLOT || r_type == R_386_GLOB_DAT || r_type == R_386_32;
#else
    (void)r_type;
    return false;
#endif
}

bool should_skip_library(const char* name) {
    if (!name || name[0] == '\0') return true;
    const char* base = strrchr(name, '/');
    base = base ? (base + 1) : name;

    // Never hook ourselves, Paradox binaries, libc, linker, ART VM core, crash reporters,
    // or commercial anti-cheat/packer binaries.
    static const char* const kSkipPrefixes[] = {
        "libparadox_",
        "libc.so",
        "libm.so",
        "libdl.so",
        "libdl_android.so",
        "liblog.so",
        "libz.so",
        "libpthread.so",
        "librt.so",
        "libgcc_s.so",
        "libstdc++.so",
        "libc++",
        "ld-linux",
        "linker",
        "linux-vdso",
        "libart.so",
        "libart-",
        "libartbase.so",
        "libdexfile.so",
        "libprofile.so",
        "libopenjdkjvm.so",
        "libopenjdkjvmti.so",
        "libunwindstack.so",
        "libdebuggerd",
        "libtombstoned",
        "libcrashpad",
        "libpairip",
        "libanogs",
        "libtersafe",
        "libtprt",
        "libjiagu",
        "libmtprotect",
        "libdexprotector",
        "libsecneo",
        "libBaiduProtect",
    };

    for (const char* prefix : kSkipPrefixes) {
        if (strncmp(base, prefix, strlen(prefix)) == 0) {
            return true;
        }
    }
    return false;
}

bool in_any_pt_load(const struct dl_phdr_info* info, uintptr_t addr, uint32_t* out_flags = nullptr) {
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr)& ph = info->dlpi_phdr[i];
        if (ph.p_type != PT_LOAD) continue;
        uintptr_t start = static_cast<uintptr_t>(info->dlpi_addr) + static_cast<uintptr_t>(ph.p_vaddr);
        uintptr_t end = start + static_cast<uintptr_t>(ph.p_memsz);
        if (addr >= start && addr < end) {
            if (out_flags) *out_flags = ph.p_flags;
            return true;
        }
    }
    return false;
}

bool in_relro(const struct dl_phdr_info* info, uintptr_t addr) {
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        const ElfW(Phdr)& ph = info->dlpi_phdr[i];
        if (ph.p_type != PT_GNU_RELRO) continue;
        uintptr_t start = static_cast<uintptr_t>(info->dlpi_addr) + static_cast<uintptr_t>(ph.p_vaddr);
        uintptr_t end = start + static_cast<uintptr_t>(ph.p_memsz);
        if (addr >= start && addr < end) return true;
    }
    return false;
}

uintptr_t resolve_dyn_ptr(const struct dl_phdr_info* info, uintptr_t raw_ptr) {
    if (raw_ptr == 0) return 0;
    if (in_any_pt_load(info, raw_ptr)) return raw_ptr;
    uintptr_t adj = static_cast<uintptr_t>(info->dlpi_addr) + raw_ptr;
    if (in_any_pt_load(info, adj)) return adj;
    return 0;
}

bool patch_got_slot(const struct dl_phdr_info* info, uintptr_t slot_addr, void* replacement) {
    if (slot_addr == 0 || (slot_addr % sizeof(void*)) != 0) return false;
    uint32_t seg_flags = 0;
    if (!in_any_pt_load(info, slot_addr, &seg_flags)) return false;
    // Never touch executable code segments
    if ((seg_flags & PF_X) != 0) return false;

    void** slot = reinterpret_cast<void**>(slot_addr);
    if (__atomic_load_n(slot, __ATOMIC_ACQUIRE) == replacement) {
        return false; // Already hooked
    }

    long page_size = sysconf(_SC_PAGESIZE);
    if (page_size <= 0) page_size = 4096;
    uintptr_t page_start = slot_addr & ~(static_cast<uintptr_t>(page_size) - 1);
    bool is_relro_page = in_relro(info, slot_addr);

    if (mprotect(reinterpret_cast<void*>(page_start), static_cast<size_t>(page_size),
                 PROT_READ | PROT_WRITE) != 0) {
        return false;
    }

    __atomic_store_n(slot, replacement, __ATOMIC_RELEASE);

    if (is_relro_page) {
        // Restore RELRO read-only protection cleanly
        mprotect(reinterpret_cast<void*>(page_start), static_cast<size_t>(page_size), PROT_READ);
    }
    return true;
}

int process_reloc_entry(
    const struct dl_phdr_info* info,
    const ElfW(Sym)* symtab,
    const char* strtab,
    size_t strsz,
    ElfW(Addr) r_offset,
    uintptr_t r_info
) {
    uint32_t r_type = static_cast<uint32_t>(PARADOX_ELF_R_TYPE(r_info));
    if (!is_reloc_type_got_or_plt(r_type)) return 0;

    uint32_t sym_idx = static_cast<uint32_t>(PARADOX_ELF_R_SYM(r_info));
    if (sym_idx == 0) return 0;

    uintptr_t sym_addr = reinterpret_cast<uintptr_t>(&symtab[sym_idx]);
    if (!in_any_pt_load(info, sym_addr)) return 0;

    ElfW(Word) name_off = symtab[sym_idx].st_name;
    if (strsz > 0 && name_off >= strsz) return 0;

    const char* sym_name = strtab + name_off;
    void* hook_fn = lookup_hook(sym_name);
    if (!hook_fn) return 0;

    uintptr_t slot_addr = static_cast<uintptr_t>(info->dlpi_addr) + static_cast<uintptr_t>(r_offset);
    return patch_got_slot(info, slot_addr, hook_fn) ? 1 : 0;
}

// SLEB128 decoder for Android APS2 packed relocations (DT_ANDROID_RELA / DT_ANDROID_REL)
bool read_sleb128(const uint8_t*& cur, const uint8_t* end, int64_t& out) {
    int64_t value = 0;
    unsigned shift = 0;
    uint8_t byte = 0;
    do {
        if (cur >= end || shift >= 64) return false;
        byte = *cur++;
        value |= static_cast<int64_t>(byte & 0x7f) << shift;
        shift += 7;
    } while ((byte & 0x80) != 0);
    if (shift < 64 && (byte & 0x40) != 0) {
        value |= -(static_cast<int64_t>(1) << shift);
    }
    out = value;
    return true;
}

int process_android_packed_relocs(
    const struct dl_phdr_info* info,
    const ElfW(Sym)* symtab,
    const char* strtab,
    size_t strsz,
    const uint8_t* data,
    size_t size
) {
    if (!data || size < 4) return 0;
    if (data[0] != 'A' || data[1] != 'P' || data[2] != 'S' || data[3] != '2') return 0;

    const uint8_t* cur = data + 4;
    const uint8_t* end = data + size;

    int64_t num_relocs = 0;
    int64_t r_offset = 0;
    if (!read_sleb128(cur, end, num_relocs) || !read_sleb128(cur, end, r_offset)) return 0;
    if (num_relocs <= 0) return 0;

    int hooked = 0;
    int64_t r_addend = 0;
    while (num_relocs > 0 && cur < end) {
        int64_t group_size = 0;
        int64_t group_flags = 0;
        if (!read_sleb128(cur, end, group_size) || !read_sleb128(cur, end, group_flags)) break;
        if (group_size <= 0 || group_size > num_relocs) break;

        bool grouped_by_info = (group_flags & 1) != 0;
        bool grouped_by_offset_delta = (group_flags & 2) != 0;
        bool grouped_by_addend = (group_flags & 4) != 0;
        bool group_has_addend = (group_flags & 8) != 0;

        int64_t group_offset_delta = 0;
        int64_t group_r_info = 0;
        if (grouped_by_offset_delta && !read_sleb128(cur, end, group_offset_delta)) break;
        if (grouped_by_info && !read_sleb128(cur, end, group_r_info)) break;
        if (grouped_by_addend && group_has_addend) {
            int64_t delta = 0;
            if (!read_sleb128(cur, end, delta)) break;
            r_addend += delta;
        } else if (!group_has_addend) {
            r_addend = 0;
        }

        for (int64_t i = 0; i < group_size; ++i) {
            if (grouped_by_offset_delta) {
                r_offset += group_offset_delta;
            } else {
                int64_t d = 0;
                if (!read_sleb128(cur, end, d)) return hooked;
                r_offset += d;
            }
            int64_t r_info = group_r_info;
            if (!grouped_by_info) {
                if (!read_sleb128(cur, end, r_info)) return hooked;
            }
            if (group_has_addend && !grouped_by_addend) {
                int64_t d = 0;
                if (!read_sleb128(cur, end, d)) return hooked;
                r_addend += d;
            }
            (void)r_addend;
            hooked += process_reloc_entry(
                info, symtab, strtab, strsz,
                static_cast<ElfW(Addr)>(r_offset),
                static_cast<uintptr_t>(r_info)
            );
        }
        num_relocs -= group_size;
    }
    return hooked;
}

int phdr_callback(struct dl_phdr_info* info, size_t /*size*/, void* data) {
    int* total_hooked = static_cast<int*>(data);
    if (!info || !info->dlpi_phdr || should_skip_library(info->dlpi_name)) {
        return 0;
    }

    // O(1) skip for libraries already patched during earlier install/refresh calls.
    uintptr_t base_key = static_cast<uintptr_t>(info->dlpi_addr);
    if (g_scanned_bases.find(base_key) != g_scanned_bases.end()) {
        return 0;
    }
    g_scanned_bases.insert(base_key);

    const ElfW(Dyn)* dyn = nullptr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn)*>(
                static_cast<uintptr_t>(info->dlpi_addr) + static_cast<uintptr_t>(info->dlpi_phdr[i].p_vaddr)
            );
            break;
        }
    }
    if (!dyn) return 0;

    uintptr_t raw_symtab = 0;
    uintptr_t raw_strtab = 0;
    size_t strsz = 0;
    uintptr_t raw_jmprel = 0;
    size_t pltrelsz = 0;
    int64_t pltrel_type = 0;
    uintptr_t raw_rela = 0;
    size_t relasz = 0;
    uintptr_t raw_rel = 0;
    size_t relsz = 0;
    uintptr_t raw_android_rela = 0;
    size_t android_relasz = 0;
    uintptr_t raw_android_rel = 0;
    size_t android_relsz = 0;

    for (const ElfW(Dyn)* d = dyn; d->d_tag != DT_NULL; ++d) {
        switch (d->d_tag) {
            case DT_SYMTAB:         raw_symtab = static_cast<uintptr_t>(d->d_un.d_ptr); break;
            case DT_STRTAB:         raw_strtab = static_cast<uintptr_t>(d->d_un.d_ptr); break;
            case DT_STRSZ:          strsz = static_cast<size_t>(d->d_un.d_val); break;
            case DT_JMPREL:         raw_jmprel = static_cast<uintptr_t>(d->d_un.d_ptr); break;
            case DT_PLTRELSZ:       pltrelsz = static_cast<size_t>(d->d_un.d_val); break;
            case DT_PLTREL:         pltrel_type = static_cast<int64_t>(d->d_un.d_val); break;
            case DT_RELA:           raw_rela = static_cast<uintptr_t>(d->d_un.d_ptr); break;
            case DT_RELASZ:         relasz = static_cast<size_t>(d->d_un.d_val); break;
            case DT_REL:            raw_rel = static_cast<uintptr_t>(d->d_un.d_ptr); break;
            case DT_RELSZ:          relsz = static_cast<size_t>(d->d_un.d_val); break;
            case DT_ANDROID_RELA:   raw_android_rela = static_cast<uintptr_t>(d->d_un.d_ptr); break;
            case DT_ANDROID_RELASZ: android_relasz = static_cast<size_t>(d->d_un.d_val); break;
            case DT_ANDROID_REL:    raw_android_rel = static_cast<uintptr_t>(d->d_un.d_ptr); break;
            case DT_ANDROID_RELSZ:  android_relsz = static_cast<size_t>(d->d_un.d_val); break;
            default: break;
        }
    }

    const auto* symtab = reinterpret_cast<const ElfW(Sym)*>(resolve_dyn_ptr(info, raw_symtab));
    const auto* strtab = reinterpret_cast<const char*>(resolve_dyn_ptr(info, raw_strtab));
    if (!symtab || !strtab) return 0;

    int lib_hooked = 0;

    // 1. DT_JMPREL (PLT jump slots)
    uintptr_t jmprel = resolve_dyn_ptr(info, raw_jmprel);
    if (jmprel && pltrelsz > 0) {
        if (pltrel_type == DT_RELA) {
            const auto* rela = reinterpret_cast<const ElfW(Rela)*>(jmprel);
            size_t count = pltrelsz / sizeof(ElfW(Rela));
            for (size_t i = 0; i < count; ++i) {
                lib_hooked += process_reloc_entry(info, symtab, strtab, strsz, rela[i].r_offset, rela[i].r_info);
            }
        } else if (pltrel_type == DT_REL) {
            const auto* rel = reinterpret_cast<const ElfW(Rel)*>(jmprel);
            size_t count = pltrelsz / sizeof(ElfW(Rel));
            for (size_t i = 0; i < count; ++i) {
                lib_hooked += process_reloc_entry(info, symtab, strtab, strsz, rel[i].r_offset, rel[i].r_info);
            }
        }
    }

    // 2. DT_RELA (GOT GLOB_DAT / ABS64 on ARM64 & x86_64)
    uintptr_t rela_ptr = resolve_dyn_ptr(info, raw_rela);
    if (rela_ptr && relasz > 0) {
        const auto* rela = reinterpret_cast<const ElfW(Rela)*>(rela_ptr);
        size_t count = relasz / sizeof(ElfW(Rela));
        for (size_t i = 0; i < count; ++i) {
            lib_hooked += process_reloc_entry(info, symtab, strtab, strsz, rela[i].r_offset, rela[i].r_info);
        }
    }

    // 3. DT_REL (GOT GLOB_DAT / ABS32 on ARM32 & x86)
    uintptr_t rel_ptr = resolve_dyn_ptr(info, raw_rel);
    if (rel_ptr && relsz > 0) {
        const auto* rel = reinterpret_cast<const ElfW(Rel)*>(rel_ptr);
        size_t count = relsz / sizeof(ElfW(Rel));
        for (size_t i = 0; i < count; ++i) {
            lib_hooked += process_reloc_entry(info, symtab, strtab, strsz, rel[i].r_offset, rel[i].r_info);
        }
    }

    // 4. DT_ANDROID_RELA / DT_ANDROID_REL (Android APS2 packed relocations)
    uintptr_t arela_ptr = resolve_dyn_ptr(info, raw_android_rela);
    if (arela_ptr && android_relasz > 0) {
        lib_hooked += process_android_packed_relocs(
            info, symtab, strtab, strsz,
            reinterpret_cast<const uint8_t*>(arela_ptr), android_relasz
        );
    }
    uintptr_t arel_ptr = resolve_dyn_ptr(info, raw_android_rel);
    if (arel_ptr && android_relsz > 0) {
        lib_hooked += process_android_packed_relocs(
            info, symtab, strtab, strsz,
            reinterpret_cast<const uint8_t*>(arel_ptr), android_relsz
        );
    }

    *total_hooked += lib_hooked;
    return 0;
}

int refresh_all_loaded_libraries_locked() {
    int total = 0;
    dl_iterate_phdr(phdr_callback, &total);
    return total;
}

} // namespace

// -----------------------------------------------------------------------------
// Exported C ABI (used by both Android JNI & standalone Linux C++17 E2E tests)
// -----------------------------------------------------------------------------

extern "C" {

__attribute__((visibility("default")))
int paradox_io_install(const char* vm_sdcard_path) {
    if (!vm_sdcard_path || vm_sdcard_path[0] != '/') return -1;

    pthread_mutex_lock(&g_hook_mutex);
    size_t len = strlen(vm_sdcard_path);
    while (len > 1 && vm_sdcard_path[len - 1] == '/') --len;
    if (len == 0 || len >= sizeof(g_vm_sdcard)) {
        pthread_mutex_unlock(&g_hook_mutex);
        return -1;
    }
    memcpy(g_vm_sdcard, vm_sdcard_path, len);
    g_vm_sdcard[len] = '\0';
    g_vm_sdcard_len = len;
    g_vm_sdcard_real[0] = '\0';
    g_vm_sdcard_real_len = 0;
    char resolved_buf[PATH_MAX];
    if (::realpath(g_vm_sdcard, resolved_buf) != nullptr) {
        size_t rlen = strlen(resolved_buf);
        while (rlen > 1 && resolved_buf[rlen - 1] == '/') --rlen;
        if (rlen > 0 && rlen < sizeof(g_vm_sdcard_real) &&
            (rlen != g_vm_sdcard_len || memcmp(resolved_buf, g_vm_sdcard, rlen) != 0)) {
            memcpy(g_vm_sdcard_real, resolved_buf, rlen);
            g_vm_sdcard_real[rlen] = '\0';
            g_vm_sdcard_real_len = rlen;
        }
    }
    g_scanned_bases.clear();

    resolve_dynamic_real_symbols();
    int hooked = refresh_all_loaded_libraries_locked();
    g_installed = true;
    pthread_mutex_unlock(&g_hook_mutex);

    IO_LOGI("Installed Paradox Native I/O virtualizer: /storage/emulated/0 -> %s (hooked=%d GOT/PLT slots)",
            g_vm_sdcard, hooked);
    return hooked;
}

__attribute__((visibility("default")))
int paradox_io_refresh() {
    if (!g_installed) return 0;
    pthread_mutex_lock(&g_hook_mutex);
    int hooked = refresh_all_loaded_libraries_locked();
    pthread_mutex_unlock(&g_hook_mutex);
    return hooked;
}

__attribute__((visibility("default")))
const char* paradox_io_rewrite_path(const char* path, char* out, size_t out_cap) {
    return rewrite_path_internal(path, out, out_cap);
}

__attribute__((visibility("default")))
const char* paradox_io_reverse_path(const char* resolved, char* out, size_t out_cap) {
    return reverse_path_internal(resolved, out, out_cap);
}

#ifdef __ANDROID__
JNIEXPORT jint JNICALL
Java_com_paradox_vm_vspace_ParadoxNativeIo_nativeInstall(JNIEnv* env, jclass /*clazz*/, jstring jSdcard) {
    if (!jSdcard) return -1;
    const char* raw = env->GetStringUTFChars(jSdcard, nullptr);
    if (!raw) return -1;
    int res = paradox_io_install(raw);
    env->ReleaseStringUTFChars(jSdcard, raw);
    return static_cast<jint>(res);
}

JNIEXPORT jint JNICALL
Java_com_paradox_vm_vspace_ParadoxNativeIo_nativeRefresh(JNIEnv* /*env*/, jclass /*clazz*/) {
    return static_cast<jint>(paradox_io_refresh());
}
#endif

} // extern "C"
