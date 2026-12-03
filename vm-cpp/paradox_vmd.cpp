/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * paradox_vmd — Clean-room rootless ARM64/x86_64 Android-on-Android hypervisor.
 *
 * Milestone 1 + Milestone 2 capabilities (zero host root, Android 8-15 safe):
 *   - ptrace syscall virtualization + W^X-safe libparadox_loader.so ELF64 bootstrap
 *   - Android 8-15 seccomp-BPF bypass (__NR_getpid cancellation + -ENOSYS/SIGSYS net)
 *   - Full VFS rootfs + ARM64 newfstatat/dirfd symlink resolution + Android Bionic RO fallback
 *   - Virtual guest uid=0 & stat() st_uid/st_gid=0 root ownership emulation
 *   - AF_UNIX bind()/connect() socket path virtualization per VM instance
 *   - Real 64-bit Linux /dev/binder kernel driver ioctl + mmap emulation
 *     (BINDER_VERSION=8, BINDER_SET_MAX_THREADS, BINDER_SET_CONTEXT_MGR Handle 0,
 *      BINDER_WRITE_READ with BC_TRANSACTION/BC_REPLY/BR_TRANSACTION/BR_REPLY,
 *      zero-deadlock poll() event loop backed by libparadox_vbinderd.so)
 *   - Virtual Android system properties (/system/build.prop + /data/property/props.conf)
 *   - Integrated per-VM vbinderd + Handle 0 servicemanager + live fb0 compositor lifecycle
 */

#include "paradox_protocol.h"

#include <algorithm>
#include <cerrno>
#include <csignal>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <elf.h>
#include <fcntl.h>
#include <fstream>
#include <functional>
#include <iostream>
#include <map>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <sstream>
#include <string>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysinfo.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <sys/user.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <unistd.h>
#include <unordered_map>
#include <vector>

#ifndef NT_PRSTATUS
#define NT_PRSTATUS 1
#endif
#ifndef NT_ARM_SYSTEM_CALL
#define NT_ARM_SYSTEM_CALL 0x404
#endif
#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif

namespace {

// ============================================================================
// Host SIGSYS diagnostic handler (never silently fail with blank exit 159)
// ============================================================================
void write_stderr_lit(const char* s) {
    if (!s) return;
    ssize_t r = write(STDERR_FILENO, s, strlen(s));
    (void)r;
}

void write_stderr_int(int v) {
    char buf[24];
    int idx = 0;
    if (v == 0) {
        buf[idx++] = '0';
    } else {
        bool neg = (v < 0);
        unsigned int u = neg ? static_cast<unsigned int>(-v) : static_cast<unsigned int>(v);
        char rev[24];
        int ridx = 0;
        while (u > 0 && ridx < 20) {
            rev[ridx++] = static_cast<char>('0' + (u % 10));
            u /= 10;
        }
        if (neg) buf[idx++] = '-';
        while (ridx > 0) buf[idx++] = rev[--ridx];
    }
    ssize_t r = write(STDERR_FILENO, buf, static_cast<size_t>(idx));
    (void)r;
}

void paradox_host_sigsys_handler(int, siginfo_t* si, void*) {
    write_stderr_lit("paradox_vmd: host SIGSYS (seccomp trapped syscall ");
    write_stderr_int(si ? si->si_syscall : -1);
    write_stderr_lit(")\n");
    _exit(128 + SIGSYS);
}

void install_host_sigsys_handler() {
    struct sigaction sa{};
    sa.sa_sigaction = paradox_host_sigsys_handler;
    sa.sa_flags = SA_SIGINFO;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGSYS, &sa, nullptr);
}

// ============================================================================
// Filesystem, process & socket helpers
// ============================================================================
bool path_exists(const std::string& p) {
    struct stat st{};
    return lstat(p.c_str(), &st) == 0;
}

bool is_dir(const std::string& p) {
    struct stat st{};
    return stat(p.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

bool mkdirs(const std::string& path, mode_t mode = 0755) {
    if (path.empty()) return false;
    std::string cur;
    for (size_t i = 0; i < path.size(); ++i) {
        cur.push_back(path[i]);
        if (path[i] == '/' || i + 1 == path.size()) {
            if (cur == "/") continue;
            if (mkdir(cur.c_str(), mode) != 0 && errno != EEXIST) {
                if (!is_dir(cur)) return false;
            }
        }
    }
    return is_dir(path);
}

std::string read_text(const std::string& path) {
    std::ifstream ifs(path);
    if (!ifs.is_open()) return {};
    std::ostringstream ss;
    ss << ifs.rdbuf();
    return ss.str();
}

bool write_text(const std::string& path, const std::string& content) {
    std::ofstream ofs(path, std::ios::trunc);
    if (!ofs.is_open()) return false;
    ofs << content;
    return ofs.good();
}

bool copy_file_bytes(const std::string& src, const std::string& dst, mode_t mode = 0755) {
    int in_fd = open(src.c_str(), O_RDONLY | O_CLOEXEC);
    if (in_fd < 0) return false;
    int out_fd = open(dst.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode);
    if (out_fd < 0) {
        close(in_fd);
        return false;
    }
    uint8_t buf[32768];
    bool ok = true;
    while (true) {
        ssize_t n = read(in_fd, buf, sizeof(buf));
        if (n == 0) break;
        if (n < 0) {
            if (errno == EINTR) continue;
            ok = false;
            break;
        }
        size_t off = 0;
        while (off < static_cast<size_t>(n)) {
            ssize_t w = write(out_fd, buf + off, static_cast<size_t>(n) - off);
            if (w <= 0) {
                if (w < 0 && errno == EINTR) continue;
                ok = false;
                break;
            }
            off += static_cast<size_t>(w);
        }
        if (!ok) break;
    }
    close(in_fd);
    close(out_fd);
    if (ok) chmod(dst.c_str(), mode);
    return ok;
}

void remove_recursive(const std::string& path) {
    struct stat st{};
    if (lstat(path.c_str(), &st) != 0) return;
    if (S_ISDIR(st.st_mode)) {
        DIR* d = opendir(path.c_str());
        if (d) {
            struct dirent* ent;
            while ((ent = readdir(d)) != nullptr) {
                if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
                remove_recursive(path + "/" + ent->d_name);
            }
            closedir(d);
        }
        rmdir(path.c_str());
    } else {
        unlink(path.c_str());
    }
}

bool str_starts_with(const std::string& s, const std::string& p) {
    return s.size() >= p.size() && s.compare(0, p.size(), p) == 0;
}

uint64_t fnv1a_64(const std::string& s) {
    uint64_t h = 14695981039346656037ULL;
    for (unsigned char c : s) {
        h ^= c;
        h *= 1099511628211ULL;
    }
    return h;
}

std::string hex_u64(uint64_t v) {
    char buf[17];
    snprintf(buf, sizeof(buf), "%016llx", static_cast<unsigned long long>(v));
    return std::string(buf);
}

// Supervisor-side vbinder Unix socket client helpers (for /dev/binder ioctl emulation)
bool sock_write_all(int fd, const void* buf, size_t len) {
    const uint8_t* p = static_cast<const uint8_t*>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t n = send(fd, p + done, len - done, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

bool sock_read_all(int fd, void* buf, size_t len) {
    uint8_t* p = static_cast<uint8_t*>(buf);
    size_t done = 0;
    while (done < len) {
        ssize_t n = recv(fd, p + done, len - done, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

int connect_vbinder_sock(const std::string& sock_path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (sock_path.size() >= sizeof(addr.sun_path)) {
        close(fd);
        return -1;
    }
    memcpy(addr.sun_path, sock_path.c_str(), sock_path.size() + 1);
    if (connect(fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

bool vbinder_send_msg(
    int fd,
    uint32_t opcode,
    uint32_t txn_id,
    uint32_t handle,
    uint32_t code,
    int32_t status,
    uint32_t sender_pid,
    uint32_t sender_uid,
    const std::string& name,
    const std::vector<uint8_t>& payload
) {
    ParadoxVbinderHeader hdr{};
    hdr.magic = PARADOX_VBINDER_MAGIC;
    hdr.opcode = opcode;
    hdr.txn_id = txn_id;
    hdr.handle = handle;
    hdr.code = code;
    hdr.status = status;
    hdr.sender_pid = sender_pid;
    hdr.sender_uid = sender_uid;
    hdr.name_len = static_cast<uint32_t>(name.size());
    hdr.payload_len = static_cast<uint32_t>(payload.size());
    if (!sock_write_all(fd, &hdr, sizeof(hdr))) return false;
    if (!name.empty() && !sock_write_all(fd, name.data(), name.size())) return false;
    if (!payload.empty() && !sock_write_all(fd, payload.data(), payload.size())) return false;
    return true;
}

bool vbinder_recv_msg(
    int fd,
    ParadoxVbinderHeader& hdr,
    std::string& name,
    std::vector<uint8_t>& payload
) {
    if (!sock_read_all(fd, &hdr, sizeof(hdr))) return false;
    if (hdr.magic != PARADOX_VBINDER_MAGIC || hdr.name_len > 256 || hdr.payload_len > 65536) return false;
    name.assign(hdr.name_len, '\0');
    if (hdr.name_len > 0 && !sock_read_all(fd, name.data(), hdr.name_len)) return false;
    payload.resize(hdr.payload_len);
    if (hdr.payload_len > 0 && !sock_read_all(fd, payload.data(), hdr.payload_len)) return false;
    return true;
}

std::string ensure_binder_backing_file(const std::string& run_dir) {
    std::string path = run_dir + "/binder_backing.bin";
    int fd = open(path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd >= 0) {
        struct stat st{};
        if (fstat(fd, &st) == 0 && st.st_size < 262144) {
            if (ftruncate(fd, 262144) != 0) {
                // ignore best-effort resize
            }
        }
        close(fd);
    }
    return path;
}

std::string shared_dir_from_run(const std::string& run_dir) {
    if (run_dir.size() > 4 && run_dir.compare(run_dir.size() - 4, 4, "/run") == 0) {
        return run_dir.substr(0, run_dir.size() - 4) + "/shared";
    }
    return run_dir + "/shared";
}

std::string ensure_surface_backing_file(const std::string& run_dir) {
    std::string path = run_dir + "/app_surface.shm";
    int fd = open(path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd >= 0) {
        struct stat st{};
        bool need_init = false;
        if (fstat(fd, &st) == 0 && static_cast<size_t>(st.st_size) < PARADOX_SURFACE_FILE_SZ) {
            if (ftruncate(fd, static_cast<off_t>(PARADOX_SURFACE_FILE_SZ)) == 0) {
                need_init = true;
            }
        }
        ParadoxSurfaceHeader sh{};
        if (!need_init && pread(fd, &sh, sizeof(sh), 0) == static_cast<ssize_t>(sizeof(sh))) {
            if (sh.magic != PARADOX_SURFACE_MAGIC || sh.width != PARADOX_SURFACE_W || sh.height != PARADOX_SURFACE_H) {
                need_init = true;
            }
        } else {
            need_init = true;
        }
        if (need_init) {
            memset(&sh, 0, sizeof(sh));
            sh.magic = PARADOX_SURFACE_MAGIC;
            sh.version = PARADOX_SURFACE_VERSION;
            sh.width = PARADOX_SURFACE_W;
            sh.height = PARADOX_SURFACE_H;
            ssize_t w = pwrite(fd, &sh, sizeof(sh), 0);
            (void)w;
        }
        close(fd);
    }
    return path;
}

std::string ensure_clipboard_file(const std::string& run_dir) {
    std::string path = run_dir + "/clipboard.txt";
    int fd = open(path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd >= 0) close(fd);
    return path;
}

// ============================================================================
// Host virtualization capability probe (100% seccomp-safe on Android 8-15)
// ============================================================================
int cmd_probe(
    const std::string& loader_path,
    const std::string& vbinderd_path,
    const std::string& guest_fb_path,
    const std::string& servicemgr_path,
    const std::string& system_server_path
) {
    struct utsname uts{};
    uname(&uts);

    struct sysinfo si{};
    sysinfo(&si);
    uint64_t total_ram_mb = (static_cast<uint64_t>(si.totalram) * si.mem_unit) / (1024ULL * 1024ULL);
    uint64_t avail_ram_mb = (static_cast<uint64_t>(si.freeram) * si.mem_unit) / (1024ULL * 1024ULL);
    {
        std::istringstream mi(read_text("/proc/meminfo"));
        std::string line;
        while (std::getline(mi, line)) {
            if (str_starts_with(line, "MemAvailable:")) {
                unsigned long kb = 0;
                if (sscanf(line.c_str(), "MemAvailable: %lu kB", &kb) == 1) {
                    avail_ram_mb = kb / 1024ULL;
                }
                break;
            }
        }
    }

    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    if (cores < 1) cores = 1;

    bool ptrace_ok = false;
    int ptrace_errno = 0;
    {
        pid_t p = fork();
        if (p == 0) {
            if (ptrace(PTRACE_TRACEME, 0, nullptr, nullptr) != 0) _exit(errno ? errno : 1);
            raise(SIGSTOP);
            _exit(0);
        } else if (p > 0) {
            int st = 0;
            if (waitpid(p, &st, 0) == p && WIFSTOPPED(st)) {
                ptrace_ok = true;
                ptrace(PTRACE_CONT, p, nullptr, nullptr);
                waitpid(p, &st, 0);
            } else {
                ptrace_errno = WIFEXITED(st) ? WEXITSTATUS(st) : EPERM;
            }
        } else {
            ptrace_errno = errno;
        }
    }

    bool exec_mem_ok = false;
    int exec_mem_errno = 0;
    {
        void* m = mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (m != MAP_FAILED) {
            if (mprotect(m, 4096, PROT_READ | PROT_EXEC) == 0) {
                exec_mem_ok = true;
            } else {
                exec_mem_errno = errno;
            }
            munmap(m, 4096);
        } else {
            exec_mem_errno = errno;
        }
    }

    bool rwx_anon_ok = false;
    {
        void* m = mmap(nullptr, 4096, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (m != MAP_FAILED) {
            rwx_anon_ok = true;
            munmap(m, 4096);
        }
    }

    bool unshare_priv_ok = false;
    int unshare_priv_errno = 0;
    bool unshare_userns_ok = false;
    {
        pid_t p = fork();
        if (p == 0) {
            if (unshare(CLONE_NEWNS) == 0) _exit(0);
            _exit(errno ? errno : 1);
        } else if (p > 0) {
            int st = 0;
            waitpid(p, &st, 0);
            if (WIFEXITED(st) && WEXITSTATUS(st) == 0) {
                unshare_priv_ok = true;
            } else {
                unshare_priv_errno = WIFEXITED(st) ? WEXITSTATUS(st) : EPERM;
            }
        }
        pid_t u = fork();
        if (u == 0) {
            if (unshare(CLONE_NEWUSER) == 0) _exit(0);
            _exit(errno ? errno : 1);
        } else if (u > 0) {
            int st = 0;
            waitpid(u, &st, 0);
            unshare_userns_ok = (WIFEXITED(st) && WEXITSTATUS(st) == 0);
        }
    }

    int loop_fd = open("/dev/loop-control", O_RDWR | O_CLOEXEC);
    bool loop_ok = (loop_fd >= 0);
    int loop_errno = loop_ok ? 0 : errno;
    if (loop_fd >= 0) close(loop_fd);

    bool kvm_exists = path_exists("/dev/kvm");
    bool kvm_rw = (access("/dev/kvm", R_OK | W_OK) == 0);

    std::string fs_text = read_text("/proc/filesystems");
    bool overlayfs_ok = (fs_text.find("overlay") != std::string::npos);
    bool erofs_ok = (fs_text.find("erofs") != std::string::npos);
    bool binderfs_ok = (fs_text.find("binder") != std::string::npos);
    bool cgroup_v2 = path_exists("/sys/fs/cgroup/cgroup.controllers");
    bool bionic_toybox = path_exists("/system/bin/toybox") &&
        (path_exists("/system/bin/linker64") || path_exists("/apex/com.android.runtime/bin/linker64"));
    bool dalvikvm64 = path_exists("/apex/com.android.art/bin/dalvikvm64") ||
        path_exists("/system/bin/dalvikvm64");

    std::cout << "uid=" << getuid() << "\n"
              << "arch=" << uts.machine << "\n"
              << "kernel=" << uts.release << "\n"
              << "cpu_cores=" << cores << "\n"
              << "total_ram_mb=" << total_ram_mb << "\n"
              << "avail_ram_mb=" << avail_ram_mb << "\n"
              << "ptrace_ok=" << (ptrace_ok ? 1 : 0) << "\n"
              << "ptrace_errno=" << ptrace_errno << "\n"
              << "exec_mem_ok=" << (exec_mem_ok ? 1 : 0) << "\n"
              << "exec_mem_errno=" << exec_mem_errno << "\n"
              << "rwx_anon_ok=" << (rwx_anon_ok ? 1 : 0) << "\n"
              << "loader_present=" << (!loader_path.empty() && path_exists(loader_path) ? 1 : 0) << "\n"
              << "vbinderd_present=" << (!vbinderd_path.empty() && path_exists(vbinderd_path) ? 1 : 0) << "\n"
              << "guest_fb_present=" << (!guest_fb_path.empty() && path_exists(guest_fb_path) ? 1 : 0) << "\n"
              << "servicemgr_present=" << (!servicemgr_path.empty() && path_exists(servicemgr_path) ? 1 : 0) << "\n"
              << "system_server_present=" << (!system_server_path.empty() && path_exists(system_server_path) ? 1 : 0) << "\n"
              << "bionic_toybox_present=" << (bionic_toybox ? 1 : 0) << "\n"
              << "dalvikvm64_present=" << (dalvikvm64 ? 1 : 0) << "\n"
              << "unshare_priv_ok=" << (unshare_priv_ok ? 1 : 0) << "\n"
              << "unshare_priv_errno=" << unshare_priv_errno << "\n"
              << "unshare_userns_ok=" << (unshare_userns_ok ? 1 : 0) << "\n"
              << "loop_control_ok=" << (loop_ok ? 1 : 0) << "\n"
              << "loop_errno=" << loop_errno << "\n"
              << "kvm_exists=" << (kvm_exists ? 1 : 0) << "\n"
              << "kvm_rw=" << (kvm_rw ? 1 : 0) << "\n"
              << "overlayfs_ok=" << (overlayfs_ok ? 1 : 0) << "\n"
              << "erofs_ok=" << (erofs_ok ? 1 : 0) << "\n"
              << "binderfs_ok=" << (binderfs_ok ? 1 : 0) << "\n"
              << "cgroup_v2=" << (cgroup_v2 ? 1 : 0) << "\n"
              << std::flush;
    return 0;
}

// ============================================================================
// Rootless ptrace Container Virtualization Engine (ARM64 + ARM32 + x86_64)
// ============================================================================
#if defined(__aarch64__) || defined(__x86_64__) || defined(__arm__)

constexpr uint64_t kParadoxHandshakePrctl = 0x50524458ULL;

#if defined(__aarch64__)
using PtRegs = struct user_pt_regs;
constexpr size_t kKernelStatUidOff = 24;
constexpr size_t kKernelStatGidOff = 28;
static_assert(kKernelStatGidOff == kKernelStatUidOff + sizeof(uint32_t), "aarch64 st_uid/st_gid contiguous");
inline uint64_t pt_get_sysno(const PtRegs& r) { return r.regs[8]; }
inline void pt_set_sysno(pid_t pid, PtRegs& r, int64_t nr) {
    int nr32 = static_cast<int>(nr);
    struct iovec iov{&nr32, sizeof(nr32)};
    ptrace(PTRACE_SETREGSET, pid, reinterpret_cast<void*>(NT_ARM_SYSTEM_CALL), &iov);
    r.regs[8] = static_cast<uint64_t>(nr);
}
inline uint64_t pt_get_arg(const PtRegs& r, int i) { return r.regs[i]; }
inline void pt_set_arg(PtRegs& r, int i, uint64_t v) { r.regs[i] = v; }
inline uint64_t pt_get_ret(const PtRegs& r) { return r.regs[0]; }
inline void pt_set_ret(PtRegs& r, uint64_t v) { r.regs[0] = v; }
#elif defined(__arm__)
struct ParadoxArm32Regs {
    uint32_t uregs[18];
};
using PtRegs = ParadoxArm32Regs;
constexpr size_t kKernelStatUidOff = 24; /* ARM32 struct stat64 st_uid */
constexpr size_t kKernelStatGidOff = 28; /* ARM32 struct stat64 st_gid */
static_assert(kKernelStatGidOff == kKernelStatUidOff + sizeof(uint32_t), "arm32 stat64 st_uid/st_gid contiguous");
#ifndef PTRACE_SET_SYSCALL
#define PTRACE_SET_SYSCALL 23
#endif
inline uint64_t pt_get_sysno(const PtRegs& r) { return r.uregs[7]; }
inline void pt_set_sysno(pid_t pid, PtRegs& r, int64_t nr) {
    ptrace(static_cast<int>(PTRACE_SET_SYSCALL), pid, nullptr, reinterpret_cast<void*>(static_cast<uintptr_t>(nr)));
    r.uregs[7] = static_cast<uint32_t>(nr);
}
inline uint64_t pt_get_arg(const PtRegs& r, int i) { return (i >= 0 && i < 6) ? r.uregs[i] : 0; }
inline void pt_set_arg(PtRegs& r, int i, uint64_t v) { if (i >= 0 && i < 6) r.uregs[i] = static_cast<uint32_t>(v); }
inline uint64_t pt_get_ret(const PtRegs& r) { return r.uregs[0]; }
inline void pt_set_ret(PtRegs& r, uint64_t v) { r.uregs[0] = static_cast<uint32_t>(v); }
#elif defined(__x86_64__)
using PtRegs = struct user_regs_struct;
constexpr size_t kKernelStatUidOff = 28;
constexpr size_t kKernelStatGidOff = 32;
static_assert(kKernelStatGidOff == kKernelStatUidOff + sizeof(uint32_t), "x86_64 st_uid/st_gid contiguous");
inline uint64_t pt_get_sysno(const PtRegs& r) { return r.orig_rax; }
inline void pt_set_sysno(pid_t, PtRegs& r, int64_t nr) { r.orig_rax = static_cast<uint64_t>(nr); }
inline uint64_t pt_get_arg(const PtRegs& r, int i) {
    switch (i) {
        case 0: return r.rdi;
        case 1: return r.rsi;
        case 2: return r.rdx;
        case 3: return r.r10;
        case 4: return r.r8;
        case 5: return r.r9;
        default: return 0;
    }
}
inline void pt_set_arg(PtRegs& r, int i, uint64_t v) {
    switch (i) {
        case 0: r.rdi = v; break;
        case 1: r.rsi = v; break;
        case 2: r.rdx = v; break;
        case 3: r.r10 = v; break;
        case 4: r.r8 = v; break;
        case 5: r.r9 = v; break;
        default: break;
    }
}
inline uint64_t pt_get_ret(const PtRegs& r) { return r.rax; }
inline void pt_set_ret(PtRegs& r, uint64_t v) { r.rax = v; }
#endif

bool pt_get_regs(pid_t pid, PtRegs& r) {
    struct iovec iov{&r, sizeof(r)};
    return ptrace(PTRACE_GETREGSET, pid, reinterpret_cast<void*>(NT_PRSTATUS), &iov) == 0;
}

bool pt_set_regs(pid_t pid, PtRegs& r) {
    struct iovec iov{&r, sizeof(r)};
    return ptrace(PTRACE_SETREGSET, pid, reinterpret_cast<void*>(NT_PRSTATUS), &iov) == 0;
}

bool pt_read_mem(pid_t pid, uint64_t addr, void* out, size_t len) {
    if (len == 0) return true;
    uint8_t* dst = static_cast<uint8_t*>(out);
    const uint64_t word_mask = ~(static_cast<uint64_t>(sizeof(long)) - 1ULL);
    size_t i = 0;
    while (i < len) {
        uint64_t aligned = (addr + i) & word_mask;
        size_t off = static_cast<size_t>((addr + i) - aligned);
        errno = 0;
        long word = ptrace(PTRACE_PEEKDATA, pid, reinterpret_cast<void*>(static_cast<uintptr_t>(aligned)), nullptr);
        if (word == -1 && errno != 0) return false;
        size_t chunk = std::min(sizeof(long) - off, len - i);
        memcpy(dst + i, reinterpret_cast<const uint8_t*>(&word) + off, chunk);
        i += chunk;
    }
    return true;
}

bool pt_write_mem(pid_t pid, uint64_t addr, const void* data, size_t len) {
    if (len == 0) return true;
    if (len > 64) {
        char mem_path[64];
        snprintf(mem_path, sizeof(mem_path), "/proc/%d/mem", static_cast<int>(pid));
        int mfd = open(mem_path, O_RDWR | O_CLOEXEC);
        if (mfd >= 0) {
            const uint8_t* p = static_cast<const uint8_t*>(data);
            size_t done = 0;
            bool ok = true;
            while (done < len) {
                ssize_t w = pwrite(mfd, p + done, len - done, static_cast<off_t>(addr + done));
                if (w <= 0) {
                    ok = false;
                    break;
                }
                done += static_cast<size_t>(w);
            }
            close(mfd);
            if (ok) return true;
        }
    }
    const uint8_t* src = static_cast<const uint8_t*>(data);
    const uint64_t word_mask = ~(static_cast<uint64_t>(sizeof(long)) - 1ULL);
    size_t i = 0;
    while (i < len) {
        uint64_t aligned = (addr + i) & word_mask;
        size_t off = static_cast<size_t>((addr + i) - aligned);
        size_t chunk = std::min(sizeof(long) - off, len - i);
        long word = 0;
        if (off != 0 || chunk != sizeof(long)) {
            errno = 0;
            word = ptrace(PTRACE_PEEKDATA, pid, reinterpret_cast<void*>(static_cast<uintptr_t>(aligned)), nullptr);
            if (word == -1 && errno != 0) return false;
        }
        memcpy(reinterpret_cast<uint8_t*>(&word) + off, src + i, chunk);
        if (ptrace(PTRACE_POKEDATA, pid, reinterpret_cast<void*>(static_cast<uintptr_t>(aligned)), reinterpret_cast<void*>(static_cast<uintptr_t>(word))) != 0) {
            return false;
        }
        i += chunk;
    }
    return true;
}

std::string pt_read_cstr(pid_t pid, uint64_t addr, size_t max_len = 1024) {
    if (addr == 0) return {};
    std::string out;
    out.reserve(64);
    for (size_t i = 0; i < max_len; i += sizeof(long)) {
        errno = 0;
        long word = ptrace(PTRACE_PEEKDATA, pid, reinterpret_cast<void*>(static_cast<uintptr_t>(addr + i)), nullptr);
        if (word == -1 && errno != 0) break;
        const char* p = reinterpret_cast<const char*>(&word);
        for (size_t j = 0; j < sizeof(long); ++j) {
            if (p[j] == '\0') return out;
            out.push_back(p[j]);
        }
    }
    return out;
}

bool is_virtual_host_fs(const std::string& p) {
    return p == "/proc" || str_starts_with(p, "/proc/") ||
           p == "/dev" || str_starts_with(p, "/dev/") ||
           p == "/sys" || str_starts_with(p, "/sys/");
}

bool is_android_ro_overlay_path(const std::string& p) {
    return p == "/system" || str_starts_with(p, "/system/") ||
           p == "/apex" || str_starts_with(p, "/apex/") ||
           p == "/vendor" || str_starts_with(p, "/vendor/") ||
           p == "/odm" || str_starts_with(p, "/odm/") ||
           p == "/vendor_dlkm" || str_starts_with(p, "/vendor_dlkm/") ||
           p == "/system_dlkm" || str_starts_with(p, "/system_dlkm/") ||
           p == "/linkerconfig" || str_starts_with(p, "/linkerconfig/") ||
           p == "/product" || str_starts_with(p, "/product/") ||
           p == "/system_ext" || str_starts_with(p, "/system_ext/") ||
           p == "/data/misc/apexdata" || str_starts_with(p, "/data/misc/apexdata/");
}

bool is_binder_dev_path(const std::string& norm) {
    return norm == "/dev/binder" || norm == "/dev/hwbinder" || norm == "/dev/vndbinder";
}

std::string normalize_guest_path(const std::string& p) {
    std::vector<std::string> parts;
    std::istringstream ss(p);
    std::string seg;
    while (std::getline(ss, seg, '/')) {
        if (seg.empty() || seg == ".") continue;
        if (seg == "..") {
            if (!parts.empty()) parts.pop_back();
        } else {
            parts.push_back(seg);
        }
    }
    std::string out = "/";
    for (size_t i = 0; i < parts.size(); ++i) {
        if (i > 0) out += "/";
        out += parts[i];
    }
    return out;
}

std::string map_paradox_virtual_device(const std::string& norm_guest, const std::string& run_dir) {
    if (norm_guest == "/dev/paradox_fb" || norm_guest == "/dev/graphics/fb0") {
        return run_dir + "/fb0.shm";
    }
    if (norm_guest == "/dev/paradox_surface") {
        return ensure_surface_backing_file(run_dir);
    }
    if (norm_guest == "/dev/paradox_clipboard") {
        return ensure_clipboard_file(run_dir);
    }
    if (norm_guest == "/mnt/shared" || str_starts_with(norm_guest, "/mnt/shared/")) {
        std::string sdir = shared_dir_from_run(run_dir);
        mkdirs(sdir, 0755);
        if (norm_guest == "/mnt/shared") return sdir;
        return sdir + norm_guest.substr(11);
    }
    if (is_binder_dev_path(norm_guest)) {
        return ensure_binder_backing_file(run_dir);
    }
    if (norm_guest == "/dev/socket/vbinder.sock") {
        return run_dir + "/s/vbinder.sock";
    }
    if (norm_guest == "/dev/socket/paradox_input") {
        return run_dir + "/s/paradox_input";
    }
    // Pass host Android logd sockets through so dalvikvm64/Bionic/libart log cleanly
    if (norm_guest == "/dev/socket/logd" ||
        norm_guest == "/dev/socket/logdw" ||
        norm_guest == "/dev/socket/logdr") {
        return {};
    }
    if (str_starts_with(norm_guest, "/dev/socket/")) {
        std::string sub = norm_guest.substr(12);
        std::string candidate = run_dir + "/s/" + sub;
        if (candidate.size() < 104) return candidate;
        return run_dir + "/s/u_" + hex_u64(fnv1a_64(norm_guest));
    }
    return {};
}

std::string map_af_unix_path(const std::string& guest_sock, const std::string& run_dir) {
    if (guest_sock.empty()) return {};
    if (str_starts_with(guest_sock, run_dir)) return guest_sock;
    std::string norm = (guest_sock[0] == '/') ? normalize_guest_path(guest_sock) : ("/tmp/" + guest_sock);
    if (norm == "/dev/socket/logd" || norm == "/dev/socket/logdw" || norm == "/dev/socket/logdr") {
        return norm;
    }
    std::string vdev = map_paradox_virtual_device(norm, run_dir);
    if (!vdev.empty()) return vdev;

    std::string flat = norm;
    for (char& c : flat) {
        if (c == '/') c = '_';
    }
    while (!flat.empty() && flat[0] == '_') flat.erase(flat.begin());
    std::string candidate = run_dir + "/s/" + flat;
    if (candidate.size() < 104) return candidate;
    return run_dir + "/s/u_" + hex_u64(fnv1a_64(norm));
}

bool rootless_should_passthrough(
    const std::string& p,
    const std::string& rootfs,
    const std::string& run_dir,
    const std::string& loader_path
) {
    if (p.empty() || p[0] != '/') return true;
    if (p == loader_path) return true;
    if (str_starts_with(p, rootfs)) return true;
    if (str_starts_with(p, run_dir)) return true;
    if (str_starts_with(p, shared_dir_from_run(run_dir))) return true;
    std::string norm = normalize_guest_path(p);
    if (!map_paradox_virtual_device(norm, run_dir).empty()) return false;
    if (is_virtual_host_fs(p)) return true;
    return false;
}

std::string resolve_in_rootfs(
    const std::string& rootfs,
    const std::string& run_dir,
    const std::string& guest_path,
    bool follow_final_symlink
) {
    std::string cur = normalize_guest_path(guest_path);
    for (int depth = 0; depth < 16; ++depth) {
        std::string vdev = map_paradox_virtual_device(cur, run_dir);
        if (!vdev.empty()) return vdev;
        if (is_virtual_host_fs(cur)) return cur;

        // Milestone 2: Android Bionic RO fallback — guest rootfs overrides win first,
        // otherwise read-only /system, /apex, /vendor, /linkerconfig fall through to host!
        if (is_android_ro_overlay_path(cur) && !path_exists(rootfs + cur) && path_exists(cur)) {
            return cur;
        }

        std::vector<std::string> comps;
        {
            std::istringstream ss(cur);
            std::string seg;
            while (std::getline(ss, seg, '/')) {
                if (!seg.empty()) comps.push_back(seg);
            }
        }
        if (comps.empty()) return rootfs;

        bool restarted = false;
        std::string built;
        for (size_t i = 0; i < comps.size(); ++i) {
            bool is_last = (i + 1 == comps.size());
            std::string next_guest = built + "/" + comps[i];
            std::string next_host = rootfs + next_guest;
            if (!is_last || follow_final_symlink) {
                char target[1024];
                ssize_t n = readlink(next_host.c_str(), target, sizeof(target) - 1);
                if (n > 0) {
                    target[n] = '\0';
                    std::string link_target(target);
                    std::string rest;
                    for (size_t j = i + 1; j < comps.size(); ++j) {
                        rest += "/";
                        rest += comps[j];
                    }
                    if (link_target[0] == '/') {
                        cur = normalize_guest_path(link_target + rest);
                    } else {
                        std::string base_dir = built.empty() ? "/" : built;
                        cur = normalize_guest_path(base_dir + "/" + link_target + rest);
                    }
                    restarted = true;
                    break;
                }
            }
            built = next_guest;
        }
        if (!restarted) {
            std::string candidate = rootfs + cur;
            if (!path_exists(candidate) && is_android_ro_overlay_path(cur) && path_exists(cur)) {
                return cur;
            }
            return candidate;
        }
    }
    std::string vdev = map_paradox_virtual_device(cur, run_dir);
    if (!vdev.empty()) return vdev;
    if (is_virtual_host_fs(cur)) return cur;
    std::string candidate = rootfs + cur;
    if (!path_exists(candidate) && is_android_ro_overlay_path(cur) && path_exists(cur)) {
        return cur;
    }
    return candidate;
}

bool is_android_seccomp_enosys_syscall(uint64_t nr) {
    if (nr == 435 /* clone3 */ ||
        nr == 436 /* close_range */ ||
        nr == 437 /* openat2 */ ||
        nr == 439 /* faccessat2 */ ||
        nr == 441 /* epoll_pwait2 */ ||
        nr == 452 /* fchmodat2 */) {
        return true;
    }
#if defined(__aarch64__)
    return nr == 99  /* set_robust_list */ ||
           nr == 100 /* get_robust_list */ ||
           nr == 282 /* userfaultfd */ ||
           nr == 291 /* statx */ ||
           nr == 293 /* rseq */;
#elif defined(__arm__)
    return nr == 338 /* set_robust_list */ ||
           nr == 339 /* get_robust_list */ ||
           nr == 388 /* userfaultfd */ ||
           nr == 397 /* statx */ ||
           nr == 398 /* rseq */;
#elif defined(__x86_64__)
    return nr == 273 /* set_robust_list */ ||
           nr == 274 /* get_robust_list */ ||
           nr == 323 /* userfaultfd */ ||
           nr == 332 /* statx */ ||
           nr == 334 /* rseq */;
#else
    (void)nr;
    return false;
#endif
}

bool is_android_seccomp_cred_syscall(uint64_t nr) {
    return nr == __NR_setuid || nr == __NR_setgid ||
           nr == __NR_setreuid || nr == __NR_setregid ||
           nr == __NR_setresuid || nr == __NR_setresgid ||
           nr == __NR_setgroups ||
           nr == __NR_fchownat || nr == __NR_fchown
#ifdef __NR_setuid32
           || nr == __NR_setuid32 || nr == __NR_setgid32
           || nr == __NR_setreuid32 || nr == __NR_setregid32
           || nr == __NR_setresuid32 || nr == __NR_setresgid32
           || nr == __NR_setgroups32 || nr == __NR_fchown32
#endif
#ifdef __NR_chown32
           || nr == __NR_chown32 || nr == __NR_lchown32
#endif
#ifdef __NR_chown
           || nr == __NR_chown
#endif
#ifdef __NR_lchown
           || nr == __NR_lchown
#endif
        ;
}

bool is_android_seccomp_eperm_syscall(uint64_t nr) {
    return nr == __NR_mount || nr == __NR_umount2 ||
           nr == __NR_chroot || nr == __NR_pivot_root ||
           nr == __NR_swapon || nr == __NR_swapoff ||
           nr == __NR_sethostname || nr == __NR_setdomainname ||
           nr == __NR_init_module || nr == __NR_delete_module ||
           nr == __NR_acct || nr == __NR_syslog || nr == __NR_reboot
#ifdef __NR_finit_module
           || nr == __NR_finit_module
#endif
#ifdef __NR_add_key
           || nr == __NR_add_key
#endif
#ifdef __NR_keyctl
           || nr == __NR_keyctl
#endif
#ifdef __NR_request_key
           || nr == __NR_request_key
#endif
#ifdef __NR_kexec_load
           || nr == __NR_kexec_load
#endif
        ;
}

// ============================================================================
// Per-FD Virtual /dev/binder State (Milestone 2 Kernel ABI Emulation)
// ============================================================================
struct VirtualBinderFd {
    int vbinder_sock = -1;
    uint64_t mmap_base = 0;
    uint64_t mmap_size = 0;
    uint64_t mmap_cursor = 0;
    uint32_t next_txn_id = 1;
    uint32_t active_in_txn_id = 0;
    uint32_t active_in_handle = 0;
    uint32_t active_in_code = 0;
    bool is_context_mgr = false;
};

uint64_t binder_alloc_guest_buf(pid_t tid, VirtualBinderFd& bf, const std::vector<uint8_t>& payload) {
    if (payload.empty()) return 0;
    if (bf.mmap_base == 0 || bf.mmap_size < 4096) return 0;
    size_t sz = payload.size();
    if (sz > bf.mmap_size - 64) sz = static_cast<size_t>(bf.mmap_size - 64);
    uint64_t aligned = (bf.mmap_cursor + 15ULL) & ~15ULL;
    if (aligned + sz + 16 > bf.mmap_size) {
        aligned = 0;
    }
    uint64_t dst = bf.mmap_base + aligned;
    if (!pt_write_mem(tid, dst, payload.data(), sz)) return 0;
    bf.mmap_cursor = aligned + sz + 16;
    return dst;
}

void append_bytes(std::vector<uint8_t>& v, const void* p, size_t n) {
    const uint8_t* b = static_cast<const uint8_t*>(p);
    v.insert(v.end(), b, b + n);
}

struct RootlessTracee {
    bool guest_active = false;
    bool waiting_for_parent = false;
    uint64_t scratch_base = 0;
    uint64_t scratch_size = 0;
    size_t scratch_slot = 0;
    std::string guest_exe_path = "/bin/busybox";
    std::string pending_guest_exe_path;
    bool in_syscall = false;
    uint64_t sysno = 0;
    PtRegs saved_regs{};
    bool restore_regs = false;
    bool fake_zero = false;
    bool fake_enosys = false;
    bool fake_eperm = false;
    bool fake_uid = false;
    bool fake_resuid = false;
    uint64_t resuid_ptrs[3] = {0, 0, 0};
    bool fix_stat_uid = false;
    uint64_t stat_buf_ptr = 0;
    bool fix_getcwd = false;
    uint64_t getcwd_buf = 0;
    uint64_t getcwd_size = 0;
    bool fix_readlink_exe = false;
    uint64_t readlink_buf = 0;
    uint64_t readlink_size = 0;
    bool emulate_mmap = false;
    int mmap_orig_fd = -1;
    uint64_t mmap_orig_len = 0;
    uint64_t mmap_orig_off = 0;

    // Milestone 2: Virtual /dev/binder state per tracee
    std::unordered_map<int, VirtualBinderFd> binder_fds;
    bool pending_binder_open = false;
    int pending_binder_mmap_fd = -1;
    uint64_t pending_binder_mmap_len = 0;
    bool pending_binder_ioctl = false;
    int binder_ioctl_fd = -1;
    uint32_t binder_ioctl_cmd = 0;
    uint64_t binder_ioctl_arg = 0;

    // Async non-blocking Binder read wait (zero-deadlock multi-process IPC!)
    bool waiting_binder_io = false;
    int wait_binder_fd = -1;
    uint64_t wait_bwr_arg = 0;
    ParadoxBinderWriteRead wait_bwr{};
    std::vector<uint8_t> wait_out_rbuf;
};

void close_tracee_binder_fds(RootlessTracee& t) {
    for (auto& kv : t.binder_fds) {
        if (kv.second.vbinder_sock >= 0) {
            close(kv.second.vbinder_sock);
            kv.second.vbinder_sock = -1;
        }
    }
    t.binder_fds.clear();
}

int run_rootless_elf_ptrace(
    const std::string& instance_dir,
    const std::string& loader_path,
    const std::string& host_elf_path,
    const std::vector<std::string>& guest_argv,
    bool guest_root
) {
    const std::string rootfs = instance_dir + "/rootfs";
    const std::string run_dir = instance_dir + "/run";
    const std::string vbinder_sock_path = run_dir + "/s/vbinder.sock";
    mkdirs(run_dir + "/s", 0755);

    if (!path_exists(loader_path)) {
        std::cerr << "rootless: loader binary not found at " << loader_path << "\n" << std::flush;
        return 126;
    }
    if (!path_exists(host_elf_path)) {
        std::cerr << "rootless: guest ELF not found at " << host_elf_path << "\n" << std::flush;
        return 127;
    }

    std::string init_guest_exe = "/bin/sh";
    if (str_starts_with(host_elf_path, rootfs) && host_elf_path.size() > rootfs.size()) {
        init_guest_exe = host_elf_path.substr(rootfs.size());
    } else if (!guest_argv.empty()) {
        init_guest_exe = guest_argv[0];
    }

    pid_t child = fork();
    if (child < 0) {
        std::cerr << "rootless: fork failed: " << strerror(errno) << "\n" << std::flush;
        return 1;
    }
    if (child == 0) {
        if (is_dir(rootfs)) {
            if (chdir(rootfs.c_str()) != 0) _exit(126);
        }
        if (ptrace(PTRACE_TRACEME, 0, nullptr, nullptr) != 0) _exit(126);
        raise(SIGSTOP);
        std::vector<std::string> env_store = {
            "PATH=/system/bin:/system/xbin:/apex/com.android.art/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "HOME=/root",
            "PWD=/",
            "TERM=xterm-256color",
            guest_root ? "USER=root" : "USER=paradox",
            "ANDROID_ROOT=/system",
            "ANDROID_DATA=/data",
            "PARADOX_VM=7",
        };
        auto add_env_or_default = [&](const char* k, const char* defval) {
            const char* v = getenv(k);
            if (v && v[0]) env_store.push_back(std::string(k) + "=" + v);
            else if (defval && defval[0]) env_store.push_back(std::string(k) + "=" + defval);
        };
        add_env_or_default("ANDROID_ART_ROOT", "/apex/com.android.art");
        add_env_or_default("ANDROID_I18N_ROOT", "/apex/com.android.i18n");
        add_env_or_default("ANDROID_TZDATA_ROOT", "/apex/com.android.tzdata");
        add_env_or_default("ANDROID_RUNTIME_ROOT", "/apex/com.android.runtime");
        add_env_or_default("ANDROID_CONSCRYPT_ROOT", "/apex/com.android.conscrypt");
        for (const char* k : {"BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "SYSTEMSERVERCLASSPATH", "STANDALONE_SYSTEMSERVER_JARS"}) {
            add_env_or_default(k, nullptr);
        }
        std::vector<const char*> envp;
        envp.reserve(env_store.size() + 1);
        for (const auto& e : env_store) envp.push_back(e.c_str());
        envp.push_back(nullptr);

        std::vector<const char*> argv;
        argv.push_back(loader_path.c_str());
        argv.push_back(rootfs.c_str());
        argv.push_back(host_elf_path.c_str());
        argv.push_back(guest_root ? "1" : "0");
        for (const auto& a : guest_argv) argv.push_back(a.c_str());
        argv.push_back(nullptr);

        execve(loader_path.c_str(), const_cast<char* const*>(argv.data()), const_cast<char* const*>(envp.data()));
        _exit(127);
    }

    int status = 0;
    waitpid(child, &status, 0);
    if (!WIFSTOPPED(status)) {
        return WIFEXITED(status) ? WEXITSTATUS(status) : (WIFSIGNALED(status) ? (128 + WTERMSIG(status)) : 1);
    }

    long opts = PTRACE_O_TRACESYSGOOD | PTRACE_O_TRACEFORK | PTRACE_O_TRACEVFORK | PTRACE_O_TRACECLONE | PTRACE_O_TRACEEXEC;
    ptrace(PTRACE_SETOPTIONS, child, nullptr, reinterpret_cast<void*>(opts));
    ptrace(PTRACE_SYSCALL, child, nullptr, nullptr);

    std::unordered_map<pid_t, RootlessTracee> tracees;
    std::unordered_map<uint64_t, uint64_t> scratch_used_mask;
    tracees[child] = RootlessTracee{};
    tracees[child].guest_exe_path = init_guest_exe;
    int final_exit = 0;

    auto release_scratch_slot = [&](RootlessTracee& tr) {
        if (tr.scratch_base != 0 && tr.scratch_slot < 64) {
            auto mit = scratch_used_mask.find(tr.scratch_base);
            if (mit != scratch_used_mask.end()) {
                mit->second &= ~(1ULL << tr.scratch_slot);
                if (mit->second == 0ULL) scratch_used_mask.erase(mit);
            }
        }
    };

    auto acquire_scratch_slot = [&](uint64_t base, uint64_t total_sz) -> size_t {
        size_t max_slots = static_cast<size_t>(total_sz / 8192ULL);
        if (max_slots == 0) return 0;
        if (max_slots > 64) max_slots = 64;
        uint64_t& mask = scratch_used_mask[base];
        for (size_t s = 0; s < max_slots; ++s) {
            if ((mask & (1ULL << s)) == 0ULL) {
                mask |= (1ULL << s);
                return s;
            }
        }
        return 0;
    };

    // Helper: complete a pending async Binder BINDER_WRITE_READ wait when vbinder socket has data
    auto service_waiting_binder_readers = [&](int poll_timeout_ms) {
        std::vector<pid_t> waiters;
        std::vector<struct pollfd> pfds;
        for (auto& kv : tracees) {
            if (kv.second.waiting_binder_io) {
                auto bfit = kv.second.binder_fds.find(kv.second.wait_binder_fd);
                if (bfit == kv.second.binder_fds.end() || bfit->second.vbinder_sock < 0) {
                    kv.second.waiting_binder_io = false;
                    PtRegs r{};
                    if (pt_get_regs(kv.first, r)) {
                        pt_set_ret(r, static_cast<uint64_t>(-EPIPE));
                        pt_set_regs(kv.first, r);
                    }
                    ptrace(PTRACE_SYSCALL, kv.first, nullptr, nullptr);
                    continue;
                }
                waiters.push_back(kv.first);
                pfds.push_back({bfit->second.vbinder_sock, POLLIN, 0});
            }
        }
        if (pfds.empty()) return;

        int ready = poll(pfds.data(), static_cast<nfds_t>(pfds.size()), poll_timeout_ms);
        if (ready <= 0) return;

        for (size_t i = 0; i < waiters.size(); ++i) {
            short rev = pfds[i].revents;
            if (rev == 0) continue;
            pid_t wtid = waiters[i];
            auto tit = tracees.find(wtid);
            if (tit == tracees.end()) continue;
            RootlessTracee& wt = tit->second;
            auto bfit = wt.binder_fds.find(wt.wait_binder_fd);
            if (bfit == wt.binder_fds.end()) continue;
            VirtualBinderFd& bf = bfit->second;

            PtRegs r{};
            if (!pt_get_regs(wtid, r)) {
                wt.waiting_binder_io = false;
                continue;
            }

            if (rev & (POLLERR | POLLHUP | POLLNVAL)) {
                close(bf.vbinder_sock);
                bf.vbinder_sock = -1;
                wt.waiting_binder_io = false;
                pt_set_ret(r, static_cast<uint64_t>(-EPIPE));
                pt_set_regs(wtid, r);
                ptrace(PTRACE_SYSCALL, wtid, nullptr, nullptr);
                continue;
            }

            if (rev & POLLIN) {
                ParadoxVbinderHeader vh{};
                std::string vname;
                std::vector<uint8_t> vpayload;
                if (!vbinder_recv_msg(bf.vbinder_sock, vh, vname, vpayload)) {
                    close(bf.vbinder_sock);
                    bf.vbinder_sock = -1;
                    wt.waiting_binder_io = false;
                    pt_set_ret(r, static_cast<uint64_t>(-EPIPE));
                    pt_set_regs(wtid, r);
                    ptrace(PTRACE_SYSCALL, wtid, nullptr, nullptr);
                    continue;
                }

                if (vh.opcode == VBINDER_OP_TRANSACT) {
                    bf.active_in_txn_id = vh.txn_id;
                    bf.active_in_handle = vh.handle;
                    bf.active_in_code = vh.code;
                    uint64_t gbuf = binder_alloc_guest_buf(wtid, bf, vpayload);
                    uint32_t br_cmd = PARADOX_BR_TRANSACTION;
                    ParadoxBinderTransactionData tr{};
                    tr.target.handle = vh.handle;
                    tr.code = vh.code;
                    tr.flags = static_cast<uint32_t>(vh.status);
                    tr.sender_pid = static_cast<int32_t>(vh.sender_pid);
                    tr.sender_euid = vh.sender_uid;
                    tr.data_size = vpayload.size();
                    tr.offsets_size = 0;
                    tr.data.ptr.buffer = gbuf;
                    tr.data.ptr.offsets = 0;
                    append_bytes(wt.wait_out_rbuf, &br_cmd, sizeof(br_cmd));
                    append_bytes(wt.wait_out_rbuf, &tr, sizeof(tr));
                } else if (vh.opcode == VBINDER_OP_REPLY) {
                    if (vh.status != 0) {
                        uint32_t br_cmd = PARADOX_BR_DEAD_REPLY;
                        append_bytes(wt.wait_out_rbuf, &br_cmd, sizeof(br_cmd));
                    } else {
                        uint64_t gbuf = binder_alloc_guest_buf(wtid, bf, vpayload);
                        uint32_t br_cmd = PARADOX_BR_REPLY;
                        ParadoxBinderTransactionData tr{};
                        tr.target.handle = vh.handle;
                        tr.code = vh.code;
                        tr.sender_pid = static_cast<int32_t>(vh.sender_pid);
                        tr.sender_euid = vh.sender_uid;
                        tr.data_size = vpayload.size();
                        tr.offsets_size = 0;
                        tr.data.ptr.buffer = gbuf;
                        tr.data.ptr.offsets = 0;
                        append_bytes(wt.wait_out_rbuf, &br_cmd, sizeof(br_cmd));
                        append_bytes(wt.wait_out_rbuf, &tr, sizeof(tr));
                    }
                } else {
                    uint32_t br_noop = PARADOX_BR_NOOP;
                    append_bytes(wt.wait_out_rbuf, &br_noop, sizeof(br_noop));
                }

                size_t to_copy = std::min<size_t>(wt.wait_out_rbuf.size(), static_cast<size_t>(wt.wait_bwr.read_size));
                if (to_copy > 0 && wt.wait_bwr.read_buffer != 0) {
                    pt_write_mem(wtid, wt.wait_bwr.read_buffer, wt.wait_out_rbuf.data(), to_copy);
                }
                wt.wait_bwr.read_consumed = to_copy;
                pt_write_mem(wtid, wt.wait_bwr_arg, &wt.wait_bwr, sizeof(wt.wait_bwr));
                wt.waiting_binder_io = false;
                wt.wait_out_rbuf.clear();
                pt_set_ret(r, 0);
                pt_set_regs(wtid, r);
                ptrace(PTRACE_SYSCALL, wtid, nullptr, nullptr);
            }
        }
    };

    while (!tracees.empty()) {
        bool any_waiting = false;
        for (const auto& kv : tracees) {
            if (kv.second.waiting_binder_io) {
                any_waiting = true;
                break;
            }
        }

        if (any_waiting) {
            service_waiting_binder_readers(0);
        }

        int wait_flags = __WALL | (any_waiting ? WNOHANG : 0);
        pid_t tid = waitpid(-1, &status, wait_flags);
        if (tid == 0) {
            service_waiting_binder_readers(12);
            continue;
        }
        if (tid < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (WIFEXITED(status) || WIFSIGNALED(status)) {
            if (tid == child) {
                final_exit = WIFEXITED(status) ? WEXITSTATUS(status) : (128 + WTERMSIG(status));
            }
            auto it = tracees.find(tid);
            if (it != tracees.end()) {
                release_scratch_slot(it->second);
                close_tracee_binder_fds(it->second);
                tracees.erase(it);
            }
            continue;
        }
        if (!WIFSTOPPED(status)) continue;

        int sig = WSTOPSIG(status);
        if (sig == (SIGTRAP | 0x80)) {
            RootlessTracee& t = tracees[tid];
            PtRegs regs{};
            if (!pt_get_regs(tid, regs)) {
                ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                continue;
            }

            if (!t.in_syscall) {
                t.in_syscall = true;
                t.sysno = pt_get_sysno(regs);
                t.saved_regs = regs;
                t.restore_regs = false;
                t.fake_zero = false;
                t.fake_enosys = false;
                t.fake_eperm = false;
                t.fake_uid = false;
                t.fake_resuid = false;
                t.fix_stat_uid = false;
                t.fix_getcwd = false;
                t.fix_readlink_exe = false;
                t.emulate_mmap = false;
                t.pending_binder_open = false;
                t.pending_binder_mmap_fd = -1;
                t.pending_binder_ioctl = false;

                uint64_t nr = t.sysno;

                auto cancel_with_getpid = [&]() {
                    pt_set_sysno(tid, regs, __NR_getpid);
                    pt_set_regs(tid, regs);
                };

                if (nr == __NR_prctl && pt_get_arg(regs, 0) == kParadoxHandshakePrctl) {
                    t.scratch_base = pt_get_arg(regs, 1);
                    t.scratch_size = pt_get_arg(regs, 2);
                    t.scratch_slot = acquire_scratch_slot(t.scratch_base, t.scratch_size);
                    t.guest_active = true;
                    cancel_with_getpid();
                    t.fake_zero = true;
                    ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                    continue;
                }

                if (!t.guest_active || t.scratch_base == 0) {
                    ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                    continue;
                }

                if (is_android_seccomp_enosys_syscall(nr)) {
                    cancel_with_getpid();
                    t.fake_enosys = true;
                    ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                    continue;
                }
                if (is_android_seccomp_cred_syscall(nr)) {
                    cancel_with_getpid();
                    if (guest_root) t.fake_zero = true; else t.fake_eperm = true;
                    ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                    continue;
                }
                if (is_android_seccomp_eperm_syscall(nr)) {
                    cancel_with_getpid();
                    t.fake_eperm = true;
                    ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                    continue;
                }
#if defined(__x86_64__) && defined(__NR_fork)
                if (nr == __NR_fork) {
                    pt_set_sysno(tid, regs, __NR_clone);
                    pt_set_arg(regs, 0, SIGCHLD);
                    pt_set_arg(regs, 1, 0);
                    pt_set_arg(regs, 2, 0);
                    pt_set_arg(regs, 3, 0);
                    pt_set_arg(regs, 4, 0);
                    t.restore_regs = true;
                    pt_set_regs(tid, regs);
                    ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                    continue;
                }
#endif

                uint64_t slot_start = t.scratch_base + static_cast<uint64_t>(t.scratch_slot) * 8192ULL;
                uint64_t slot_end = std::min<uint64_t>(slot_start + 8192ULL, t.scratch_base + t.scratch_size);
                if (slot_start >= t.scratch_base + t.scratch_size) {
                    slot_start = t.scratch_base;
                    slot_end = t.scratch_base + t.scratch_size;
                }
                uint64_t scratch = slot_start;
                auto alloc_scratch = [&](size_t bytes) -> uint64_t {
                    uint64_t aligned = (scratch + 15ULL) & ~15ULL;
                    if (aligned + bytes > slot_end) return 0;
                    scratch = aligned + bytes;
                    return aligned;
                };

                auto resolve_guest_at = [&](int dirfd, const std::string& p, bool follow_symlink, bool& need_at_fdcwd) -> std::string {
                    need_at_fdcwd = false;
                    if (p.empty()) return {};
                    if (p[0] == '/') {
                        if (rootless_should_passthrough(p, rootfs, run_dir, loader_path)) return {};
                        return resolve_in_rootfs(rootfs, run_dir, p, follow_symlink);
                    }
                    char link_path[64];
                    if (dirfd == AT_FDCWD) {
                        snprintf(link_path, sizeof(link_path), "/proc/%d/cwd", static_cast<int>(tid));
                    } else if (dirfd >= 0) {
                        snprintf(link_path, sizeof(link_path), "/proc/%d/fd/%d", static_cast<int>(tid), dirfd);
                    } else {
                        return {};
                    }
                    char base_buf[1024];
                    ssize_t bn = readlink(link_path, base_buf, sizeof(base_buf) - 1);
                    if (bn <= 0) return {};
                    base_buf[bn] = '\0';
                    std::string base(base_buf);
                    if (!str_starts_with(base, rootfs)) return {};
                    std::string guest_dir = (base.size() == rootfs.size()) ? "/" : base.substr(rootfs.size());
                    if (guest_dir.empty() || guest_dir[0] != '/') return {};
                    std::string full_guest = (guest_dir == "/") ? ("/" + p) : (guest_dir + "/" + p);
                    std::string resolved = resolve_in_rootfs(rootfs, run_dir, full_guest, follow_symlink);
                    std::string direct = base + "/" + p;
                    if (resolved == direct) return {};
                    need_at_fdcwd = (dirfd != AT_FDCWD);
                    return resolved;
                };

                auto rewrite_at_arg = [&](int dirfd_idx, int path_idx, bool follow_symlink) {
                    uint64_t ptr = pt_get_arg(regs, path_idx);
                    if (ptr == 0) return;
                    std::string p = pt_read_cstr(tid, ptr);
                    int dirfd = (dirfd_idx >= 0)
                        ? static_cast<int>(static_cast<int64_t>(pt_get_arg(regs, dirfd_idx)))
                        : AT_FDCWD;
                    bool need_at_fdcwd = false;
                    std::string translated = resolve_guest_at(dirfd, p, follow_symlink, need_at_fdcwd);
                    if (translated.empty()) return;
                    uint64_t dst = alloc_scratch(translated.size() + 1);
                    if (dst != 0 && pt_write_mem(tid, dst, translated.c_str(), translated.size() + 1)) {
                        pt_set_arg(regs, path_idx, dst);
                        if (need_at_fdcwd && dirfd_idx >= 0) {
                            pt_set_arg(regs, dirfd_idx, static_cast<uint64_t>(static_cast<int64_t>(AT_FDCWD)));
                        }
                        t.restore_regs = true;
                    }
                };

                if (nr == __NR_ioctl) {
                    int fd = static_cast<int>(static_cast<int64_t>(pt_get_arg(regs, 0)));
                    if (t.binder_fds.find(fd) != t.binder_fds.end()) {
                        t.pending_binder_ioctl = true;
                        t.binder_ioctl_fd = fd;
                        t.binder_ioctl_cmd = static_cast<uint32_t>(pt_get_arg(regs, 1));
                        t.binder_ioctl_arg = pt_get_arg(regs, 2);
                        cancel_with_getpid();
                        ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                        continue;
                    }
                } else if (nr == __NR_close) {
                    int fd = static_cast<int>(static_cast<int64_t>(pt_get_arg(regs, 0)));
                    auto bfit = t.binder_fds.find(fd);
                    if (bfit != t.binder_fds.end()) {
                        if (bfit->second.vbinder_sock >= 0) close(bfit->second.vbinder_sock);
                        t.binder_fds.erase(bfit);
                    }
                } else if (nr == __NR_openat) {
                    std::string raw_p = pt_read_cstr(tid, pt_get_arg(regs, 1));
                    if (!raw_p.empty() && raw_p[0] == '/' && is_binder_dev_path(normalize_guest_path(raw_p))) {
                        t.pending_binder_open = true;
                    }
                    uint64_t flags = pt_get_arg(regs, 2);
                    bool nofollow = (flags & static_cast<uint64_t>(O_NOFOLLOW)) != 0;
                    bool creat_excl = (flags & static_cast<uint64_t>(O_CREAT | O_EXCL)) == static_cast<uint64_t>(O_CREAT | O_EXCL);
                    rewrite_at_arg(0, 1, !nofollow && !creat_excl);
                } else if (
#ifdef __NR_newfstatat
                    nr == __NR_newfstatat
#elif defined(__NR_fstatat64)
                    nr == __NR_fstatat64
#else
                    false
#endif
                ) {
                    uint64_t flags = pt_get_arg(regs, 3);
                    bool follow = ((flags & static_cast<uint64_t>(AT_SYMLINK_NOFOLLOW)) == 0);
                    rewrite_at_arg(0, 1, follow);
                    if (guest_root) {
                        t.fix_stat_uid = true;
                        t.stat_buf_ptr = pt_get_arg(regs, 2);
                    }
                } else if (nr == __NR_fstat
#ifdef __NR_fstat64
                           || nr == __NR_fstat64
#endif
                ) {
                    if (guest_root) {
                        t.fix_stat_uid = true;
                        t.stat_buf_ptr = pt_get_arg(regs, 1);
                    }
                } else if (nr == __NR_faccessat || nr == __NR_fchmodat) {
                    rewrite_at_arg(0, 1, true);
                } else if (nr == __NR_utimensat) {
                    uint64_t flags = pt_get_arg(regs, 3);
                    bool follow = ((flags & static_cast<uint64_t>(AT_SYMLINK_NOFOLLOW)) == 0);
                    rewrite_at_arg(0, 1, follow);
                } else if (nr == __NR_mkdirat || nr == __NR_unlinkat || nr == __NR_mknodat) {
                    rewrite_at_arg(0, 1, false);
                } else if (nr == __NR_bind || nr == __NR_connect || nr == __NR_sendto) {
                    const int a_idx = (nr == __NR_sendto) ? 4 : 1;
                    const int l_idx = (nr == __NR_sendto) ? 5 : 2;
                    uint64_t addr_ptr = pt_get_arg(regs, a_idx);
                    uint64_t addr_len = pt_get_arg(regs, l_idx);
                    if (addr_ptr != 0 && addr_len > sizeof(sa_family_t) && addr_len <= sizeof(struct sockaddr_un) + 16) {
                        struct sockaddr_un sun{};
                        size_t read_len = std::min<size_t>(static_cast<size_t>(addr_len), sizeof(sun));
                        if (pt_read_mem(tid, addr_ptr, &sun, read_len) &&
                            sun.sun_family == AF_UNIX &&
                            read_len > offsetof(struct sockaddr_un, sun_path) &&
                            sun.sun_path[0] != '\0') {
                            size_t path_max = read_len - offsetof(struct sockaddr_un, sun_path);
                            std::string gpath(sun.sun_path, strnlen(sun.sun_path, path_max));
                            std::string mapped = map_af_unix_path(gpath, run_dir);
                            if (!mapped.empty() && mapped != gpath && mapped.size() < sizeof(sun.sun_path)) {
                                struct sockaddr_un new_sun{};
                                new_sun.sun_family = AF_UNIX;
                                memcpy(new_sun.sun_path, mapped.c_str(), mapped.size() + 1);
                                uint64_t new_len = offsetof(struct sockaddr_un, sun_path) + mapped.size() + 1;
                                uint64_t dst = alloc_scratch(sizeof(new_sun));
                                if (dst != 0 && pt_write_mem(tid, dst, &new_sun, sizeof(new_sun))) {
                                    pt_set_arg(regs, a_idx, dst);
                                    pt_set_arg(regs, l_idx, new_len);
                                    t.restore_regs = true;
                                }
                            }
                        }
                    }
                } else if (nr == __NR_readlinkat) {
                    std::string p = pt_read_cstr(tid, pt_get_arg(regs, 1));
                    if (p == "/proc/self/exe") {
                        t.fix_readlink_exe = true;
                        t.readlink_buf = pt_get_arg(regs, 2);
                        t.readlink_size = pt_get_arg(regs, 3);
                        cancel_with_getpid();
                    } else {
                        rewrite_at_arg(0, 1, false);
                    }
#ifdef __NR_readlink
                } else if (nr == __NR_readlink) {
                    std::string p = pt_read_cstr(tid, pt_get_arg(regs, 0));
                    if (p == "/proc/self/exe") {
                        t.fix_readlink_exe = true;
                        t.readlink_buf = pt_get_arg(regs, 1);
                        t.readlink_size = pt_get_arg(regs, 2);
                        cancel_with_getpid();
                    } else {
                        rewrite_at_arg(-1, 0, false);
                    }
#endif
                } else if (nr == __NR_chdir || nr == __NR_statfs || nr == __NR_truncate) {
                    rewrite_at_arg(-1, 0, true);
                } else if (nr == __NR_getcwd) {
                    t.fix_getcwd = true;
                    t.getcwd_buf = pt_get_arg(regs, 0);
                    t.getcwd_size = pt_get_arg(regs, 1);
                } else if (
#ifdef __NR_mmap2
                    nr == __NR_mmap2
#else
                    nr == __NR_mmap
#endif
                ) {
                    uint64_t len = pt_get_arg(regs, 1);
                    uint64_t prot = pt_get_arg(regs, 2);
                    uint64_t flags = pt_get_arg(regs, 3);
                    int fd = static_cast<int>(static_cast<int64_t>(pt_get_arg(regs, 4)));
                    uint64_t off = pt_get_arg(regs, 5);
#ifdef __NR_mmap2
                    off <<= 12; /* mmap2 offset is in 4096-byte pages */
#endif
                    if (fd >= 0 && t.binder_fds.find(fd) != t.binder_fds.end()) {
                        t.pending_binder_mmap_fd = fd;
                        t.pending_binder_mmap_len = len;
                    } else if (fd >= 0 && (prot & PROT_EXEC) != 0 && (flags & MAP_ANONYMOUS) == 0 &&
                               len > 0 && len <= 64ULL * 1024 * 1024) {
                        // Allow native kernel PROT_EXEC mapping for read-only host Android system/apex .so
                        // (zero-copy shared pages, native SELinux system_lib_file context); only emulate
                        // anonymous W^X for guest rootfs files stored under app_data_file.
                        bool host_android_lib = false;
                        char fd_link[64];
                        char target_buf[PATH_MAX];
                        snprintf(fd_link, sizeof(fd_link), "/proc/%d/fd/%d", static_cast<int>(tid), fd);
                        ssize_t rlen = readlink(fd_link, target_buf, sizeof(target_buf) - 1);
                        if (rlen > 0) {
                            target_buf[rlen] = '\0';
                            if (is_android_ro_overlay_path(std::string(target_buf))) {
                                host_android_lib = true;
                            }
                        }
                        if (!host_android_lib) {
                            t.emulate_mmap = true;
                            t.mmap_orig_fd = fd;
                            t.mmap_orig_len = len;
                            t.mmap_orig_off = off;
                            pt_set_arg(regs, 2, prot | PROT_READ | PROT_WRITE | PROT_EXEC);
                            pt_set_arg(regs, 3, (flags & ~static_cast<uint64_t>(MAP_SHARED)) | MAP_PRIVATE | MAP_ANONYMOUS);
                            pt_set_arg(regs, 4, static_cast<uint64_t>(-1));
                            pt_set_arg(regs, 5, 0);
                            t.restore_regs = true;
                        }
                    }
#ifdef __NR_rename
                } else if (nr == __NR_rename) {
                    rewrite_at_arg(-1, 0, false);
                    rewrite_at_arg(-1, 1, false);
#endif
#ifdef __NR_renameat
                } else if (nr == __NR_renameat) {
                    rewrite_at_arg(0, 1, false);
                    rewrite_at_arg(2, 3, false);
#endif
#ifdef __NR_renameat2
                } else if (nr == __NR_renameat2) {
                    rewrite_at_arg(0, 1, false);
                    rewrite_at_arg(2, 3, false);
#endif
#ifdef __NR_link
                } else if (nr == __NR_link) {
                    rewrite_at_arg(-1, 0, false);
                    rewrite_at_arg(-1, 1, false);
#endif
#ifdef __NR_linkat
                } else if (nr == __NR_linkat) {
                    bool old_follow = ((pt_get_arg(regs, 4) & static_cast<uint64_t>(AT_SYMLINK_FOLLOW)) != 0);
                    rewrite_at_arg(0, 1, old_follow);
                    rewrite_at_arg(2, 3, false);
#endif
#ifdef __NR_symlink
                } else if (nr == __NR_symlink) {
                    rewrite_at_arg(-1, 1, false);
#endif
#ifdef __NR_symlinkat
                } else if (nr == __NR_symlinkat) {
                    rewrite_at_arg(1, 2, false);
#endif
#ifdef __NR_open
                } else if (nr == __NR_open || nr == __NR_stat || nr == __NR_lstat ||
                           nr == __NR_access || nr == __NR_mkdir || nr == __NR_unlink ||
                           nr == __NR_rmdir || nr == __NR_chmod) {
                    if (nr == __NR_open) {
                        std::string raw_p = pt_read_cstr(tid, pt_get_arg(regs, 0));
                        if (!raw_p.empty() && raw_p[0] == '/' && is_binder_dev_path(normalize_guest_path(raw_p))) {
                            t.pending_binder_open = true;
                        }
                    }
                    rewrite_at_arg(-1, 0, nr != __NR_lstat && nr != __NR_unlink);
                    if (guest_root && (nr == __NR_stat || nr == __NR_lstat)) {
                        t.fix_stat_uid = true;
                        t.stat_buf_ptr = pt_get_arg(regs, 1);
                    }
#endif
                } else if (nr == __NR_execve) {
                    std::string p = pt_read_cstr(tid, pt_get_arg(regs, 0));
                    if (p == "/proc/self/exe") p = t.guest_exe_path;
                    if (p != loader_path && !p.empty()) {
                        bool unused_fdcwd = false;
                        std::string host_target = resolve_guest_at(AT_FDCWD, p, true, unused_fdcwd);
                        if (host_target.empty()) host_target = p;

                        std::vector<std::string> orig_argv;
                        uint64_t argv_ptr = pt_get_arg(regs, 1);
                        for (int i = 0; i < 128 && argv_ptr != 0; ++i) {
                            uintptr_t a = 0;
                            if (!pt_read_mem(tid, argv_ptr + static_cast<uint64_t>(i) * sizeof(uintptr_t), &a, sizeof(uintptr_t)) || a == 0) break;
                            orig_argv.push_back(pt_read_cstr(tid, static_cast<uint64_t>(a)));
                        }
                        if (orig_argv.empty()) orig_argv.push_back(p);

                        int sfd = open(host_target.c_str(), O_RDONLY | O_CLOEXEC);
                        if (sfd >= 0) {
                            char hdr[128] = {};
                            ssize_t n = read(sfd, hdr, sizeof(hdr) - 1);
                            close(sfd);
                            if (n > 2 && hdr[0] == '#' && hdr[1] == '!') {
                                std::string line(hdr + 2, static_cast<size_t>(n - 2));
                                size_t nl = line.find_first_of("\r\n");
                                if (nl != std::string::npos) line = line.substr(0, nl);
                                std::istringstream iss(line);
                                std::string interp, opt;
                                iss >> interp;
                                iss >> opt;
                                if (!interp.empty()) {
                                    std::vector<std::string> new_orig;
                                    new_orig.push_back(interp);
                                    if (!opt.empty()) new_orig.push_back(opt);
                                    new_orig.push_back(p);
                                    for (size_t k = 1; k < orig_argv.size(); ++k) new_orig.push_back(orig_argv[k]);
                                    orig_argv = std::move(new_orig);
                                    host_target = resolve_in_rootfs(rootfs, run_dir, interp, true);
                                }
                            }
                        }

                        if (str_starts_with(host_target, rootfs) && host_target.size() > rootfs.size()) {
                            t.pending_guest_exe_path = host_target.substr(rootfs.size());
                        } else {
                            t.pending_guest_exe_path = p;
                        }

                        std::vector<std::string> wrapped = {
                            loader_path, rootfs, host_target, guest_root ? "1" : "0",
                        };
                        for (const auto& s : orig_argv) wrapped.push_back(s);

                        std::vector<uint64_t> ptrs;
                        for (const auto& s : wrapped) {
                            uint64_t dst = alloc_scratch(s.size() + 1);
                            if (dst == 0) break;
                            pt_write_mem(tid, dst, s.c_str(), s.size() + 1);
                            ptrs.push_back(dst);
                        }
                        uint64_t argv_arr = alloc_scratch((ptrs.size() + 1) * sizeof(uintptr_t));
                        if (argv_arr != 0 && !ptrs.empty()) {
                            for (size_t i = 0; i < ptrs.size(); ++i) {
                                uintptr_t pv = static_cast<uintptr_t>(ptrs[i]);
                                pt_write_mem(tid, argv_arr + static_cast<uint64_t>(i) * sizeof(uintptr_t), &pv, sizeof(uintptr_t));
                            }
                            uintptr_t zero = 0;
                            pt_write_mem(tid, argv_arr + static_cast<uint64_t>(ptrs.size()) * sizeof(uintptr_t), &zero, sizeof(uintptr_t));
                            pt_set_arg(regs, 0, ptrs[0]);
                            pt_set_arg(regs, 1, argv_arr);
                            pt_set_regs(tid, regs);
                        }
                    }
                } else if (guest_root && (
                    nr == __NR_getuid || nr == __NR_geteuid || nr == __NR_getgid || nr == __NR_getegid
#ifdef __NR_getuid32
                    || nr == __NR_getuid32 || nr == __NR_geteuid32 || nr == __NR_getgid32 || nr == __NR_getegid32
#endif
                )) {
                    t.fake_uid = true;
                } else if (guest_root && (
                    nr == __NR_getresuid || nr == __NR_getresgid
#ifdef __NR_getresuid32
                    || nr == __NR_getresuid32 || nr == __NR_getresgid32
#endif
                )) {
                    t.fake_resuid = true;
                    t.resuid_ptrs[0] = pt_get_arg(regs, 0);
                    t.resuid_ptrs[1] = pt_get_arg(regs, 1);
                    t.resuid_ptrs[2] = pt_get_arg(regs, 2);
                }

                if (t.restore_regs) pt_set_regs(tid, regs);
            } else {
                t.in_syscall = false;
                bool dirty = false;

                // Milestone 2: Virtual /dev/binder ioctl emulation on syscall exit
                if (t.pending_binder_ioctl) {
                    t.pending_binder_ioctl = false;
                    auto bfit = t.binder_fds.find(t.binder_ioctl_fd);
                    if (bfit == t.binder_fds.end()) {
                        pt_set_ret(regs, static_cast<uint64_t>(-EBADF));
                        pt_set_regs(tid, regs);
                        ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                        continue;
                    }
                    VirtualBinderFd& bf = bfit->second;
                    uint32_t cmd = t.binder_ioctl_cmd;
                    uint64_t arg = t.binder_ioctl_arg;
                    int64_t ioret = 0;

                    if (cmd == PARADOX_BINDER_VERSION) {
                        int32_t ver = PARADOX_BINDER_PROTOCOL_VERSION;
                        if (arg == 0 || !pt_write_mem(tid, arg, &ver, sizeof(ver))) ioret = -EFAULT;
                    } else if (cmd == PARADOX_BINDER_SET_MAX_THREADS ||
                               cmd == PARADOX_BINDER_THREAD_EXIT ||
                               cmd == PARADOX_BINDER_SET_IDLE_TIMEOUT ||
                               cmd == PARADOX_BINDER_SET_IDLE_PRIORITY ||
                               cmd == PARADOX_BINDER_ENABLE_ONEWAY_SPAM) {
                        ioret = 0;
                    } else if (cmd == PARADOX_BINDER_SET_CONTEXT_MGR || cmd == PARADOX_BINDER_SET_CONTEXT_MGR_EXT) {
                        if (bf.vbinder_sock < 0) bf.vbinder_sock = connect_vbinder_sock(vbinder_sock_path);
                        if (bf.vbinder_sock < 0) {
                            ioret = -ENODEV;
                        } else {
                            uint32_t tx = bf.next_txn_id++;
                            bool sent = vbinder_send_msg(
                                bf.vbinder_sock, VBINDER_OP_SET_CONTEXT_MGR, tx, 0, 0, 0,
                                static_cast<uint32_t>(tid), guest_root ? 0u : static_cast<uint32_t>(getuid()),
                                "android.os.IServiceManager", {});
                            ParadoxVbinderHeader rep{};
                            std::string rn;
                            std::vector<uint8_t> rp;
                            if (!sent || !vbinder_recv_msg(bf.vbinder_sock, rep, rn, rp) || rep.status != 0) {
                                ioret = -EBUSY;
                            } else {
                                bf.is_context_mgr = true;
                                ioret = 0;
                            }
                        }
                    } else if (cmd == PARADOX_BINDER_WRITE_READ) {
                        ParadoxBinderWriteRead bwr{};
                        if (arg == 0 || !pt_read_mem(tid, arg, &bwr, sizeof(bwr))) {
                            ioret = -EFAULT;
                        } else {
                            std::vector<uint8_t> out_rbuf;
                            bool need_wait_reply = false;
                            bool io_error = false;

                            if (bwr.write_size > 0 && bwr.write_size <= 65536 && bwr.write_buffer != 0) {
                                std::vector<uint8_t> wbuf(static_cast<size_t>(bwr.write_size));
                                if (!pt_read_mem(tid, bwr.write_buffer, wbuf.data(), wbuf.size())) {
                                    ioret = -EFAULT;
                                    io_error = true;
                                } else {
                                    size_t pos = 0;
                                    while (pos + sizeof(uint32_t) <= wbuf.size()) {
                                        uint32_t bcmd = 0;
                                        memcpy(&bcmd, wbuf.data() + pos, sizeof(bcmd));
                                        pos += sizeof(bcmd);

                                        if (bcmd == PARADOX_BC_ENTER_LOOPER ||
                                            bcmd == PARADOX_BC_REGISTER_LOOPER ||
                                            bcmd == PARADOX_BC_EXIT_LOOPER) {
                                            continue;
                                        } else if (bcmd == PARADOX_BC_INCREFS || bcmd == PARADOX_BC_ACQUIRE ||
                                                   bcmd == PARADOX_BC_RELEASE || bcmd == PARADOX_BC_DECREFS) {
                                            pos += std::min<size_t>(4, wbuf.size() - pos);
                                        } else if (bcmd == PARADOX_BC_FREE_BUFFER || bcmd == PARADOX_BC_DEAD_BINDER_DONE) {
                                            pos += std::min<size_t>(8, wbuf.size() - pos);
                                        } else if (bcmd == PARADOX_BC_REQUEST_DEATH_NOTIFICATION ||
                                                   bcmd == PARADOX_BC_CLEAR_DEATH_NOTIFICATION) {
                                            pos += std::min<size_t>(12, wbuf.size() - pos);
                                        } else if (bcmd == PARADOX_BC_INCREFS_DONE || bcmd == PARADOX_BC_ACQUIRE_DONE) {
                                            pos += std::min<size_t>(16, wbuf.size() - pos);
                                        } else if (bcmd == PARADOX_BC_TRANSACTION || bcmd == PARADOX_BC_TRANSACTION_SG ||
                                                   bcmd == PARADOX_BC_REPLY || bcmd == PARADOX_BC_REPLY_SG) {
                                            size_t tr_sz = (bcmd == PARADOX_BC_TRANSACTION_SG || bcmd == PARADOX_BC_REPLY_SG)
                                                ? 72 : sizeof(ParadoxBinderTransactionData);
                                            if (pos + sizeof(ParadoxBinderTransactionData) > wbuf.size()) break;
                                            ParadoxBinderTransactionData tr{};
                                            memcpy(&tr, wbuf.data() + pos, sizeof(tr));
                                            pos += std::min<size_t>(tr_sz, wbuf.size() - pos);

                                            std::vector<uint8_t> parcel;
                                            if (tr.data_size > 0 && tr.data_size <= 65536 && tr.data.ptr.buffer != 0) {
                                                parcel.resize(static_cast<size_t>(tr.data_size));
                                                pt_read_mem(tid, tr.data.ptr.buffer, parcel.data(), parcel.size());
                                            }

                                            if (bf.vbinder_sock < 0) {
                                                bf.vbinder_sock = connect_vbinder_sock(vbinder_sock_path);
                                            }
                                            if (bf.vbinder_sock < 0) {
                                                uint32_t br_dead = PARADOX_BR_DEAD_REPLY;
                                                append_bytes(out_rbuf, &br_dead, sizeof(br_dead));
                                            } else if (bcmd == PARADOX_BC_TRANSACTION || bcmd == PARADOX_BC_TRANSACTION_SG) {
                                                // Milestone 3: When a guest process registers a service with Handle 0
                                                // (PARADOX_SM_ADD_SERVICE), bind a real vbinderd handle to THIS caller's
                                                // /dev/binder socket so other processes can BC_TRANSACTION directly to it!
                                                if (tr.target.handle == 0 && tr.code == PARADOX_SM_ADD_SERVICE && !parcel.empty()) {
                                                    std::string svc_name(reinterpret_cast<const char*>(parcel.data()), parcel.size());
                                                    while (!svc_name.empty() && svc_name.back() == '\0') svc_name.pop_back();
                                                    if (!svc_name.empty() && svc_name.find('=') == std::string::npos) {
                                                        uint32_t reg_tx = bf.next_txn_id++;
                                                        if (vbinder_send_msg(
                                                                bf.vbinder_sock, VBINDER_OP_ADD_SERVICE, reg_tx, 0, 0, 0,
                                                                static_cast<uint32_t>(tid),
                                                                guest_root ? 0u : static_cast<uint32_t>(getuid()),
                                                                svc_name, {})) {
                                                            ParadoxVbinderHeader add_rep{};
                                                            std::string add_rn;
                                                            std::vector<uint8_t> add_rp;
                                                            if (vbinder_recv_msg(bf.vbinder_sock, add_rep, add_rn, add_rp) &&
                                                                add_rep.status == 0 && add_rep.handle > 0) {
                                                                std::string bound = svc_name + "=" + std::to_string(add_rep.handle);
                                                                parcel.assign(bound.begin(), bound.end());
                                                            }
                                                        }
                                                    }
                                                }
                                                uint32_t tx = bf.next_txn_id++;
                                                bool one_way = (tr.flags & PARADOX_TF_ONE_WAY) != 0;
                                                bool ok = vbinder_send_msg(
                                                    bf.vbinder_sock, VBINDER_OP_TRANSACT, tx,
                                                    tr.target.handle, tr.code, one_way ? 1 : 0,
                                                    static_cast<uint32_t>(tid),
                                                    guest_root ? 0u : static_cast<uint32_t>(getuid()),
                                                    "", parcel);
                                                uint32_t br_tc = PARADOX_BR_TRANSACTION_COMPLETE;
                                                append_bytes(out_rbuf, &br_tc, sizeof(br_tc));
                                                if (!ok) {
                                                    uint32_t br_dead = PARADOX_BR_DEAD_REPLY;
                                                    append_bytes(out_rbuf, &br_dead, sizeof(br_dead));
                                                } else if (!one_way) {
                                                    need_wait_reply = true;
                                                }
                                            } else {
                                                vbinder_send_msg(
                                                    bf.vbinder_sock, VBINDER_OP_REPLY,
                                                    bf.active_in_txn_id, bf.active_in_handle, bf.active_in_code, 0,
                                                    static_cast<uint32_t>(tid),
                                                    guest_root ? 0u : static_cast<uint32_t>(getuid()),
                                                    "", parcel);
                                                uint32_t br_tc = PARADOX_BR_TRANSACTION_COMPLETE;
                                                append_bytes(out_rbuf, &br_tc, sizeof(br_tc));
                                            }
                                        } else {
                                            break;
                                        }
                                    }
                                    bwr.write_consumed = bwr.write_size;
                                }
                            }

                            if (!io_error) {
                                bool should_park_for_socket =
                                    (bwr.read_size > 0) &&
                                    (need_wait_reply || (out_rbuf.empty() && bf.vbinder_sock >= 0));
                                if (should_park_for_socket) {
                                    // Park tracee cleanly in async poll queue (zero deadlock!)
                                    t.waiting_binder_io = true;
                                    t.wait_binder_fd = t.binder_ioctl_fd;
                                    t.wait_bwr_arg = arg;
                                    t.wait_bwr = bwr;
                                    t.wait_out_rbuf = std::move(out_rbuf);
                                    continue; // Do NOT call PTRACE_SYSCALL until vbinder socket wakes up!
                                }

                                size_t to_copy = std::min<size_t>(out_rbuf.size(), static_cast<size_t>(bwr.read_size));
                                if (to_copy > 0 && bwr.read_buffer != 0) {
                                    pt_write_mem(tid, bwr.read_buffer, out_rbuf.data(), to_copy);
                                }
                                bwr.read_consumed = to_copy;
                                pt_write_mem(tid, arg, &bwr, sizeof(bwr));
                                ioret = 0;
                            }
                        }
                    } else {
                        ioret = -EINVAL;
                    }

                    pt_set_ret(regs, static_cast<uint64_t>(ioret));
                    pt_set_regs(tid, regs);
                    ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                    continue;
                }

                if (t.restore_regs) {
                    uint64_t ret = pt_get_ret(regs);
                    regs = t.saved_regs;
                    pt_set_ret(regs, ret);
                    dirty = true;
                }
                if (t.pending_binder_open) {
                    int64_t ret = static_cast<int64_t>(pt_get_ret(regs));
                    if (ret >= 0) {
                        t.binder_fds[static_cast<int>(ret)] = VirtualBinderFd{};
                    }
                    t.pending_binder_open = false;
                }
                if (t.pending_binder_mmap_fd >= 0) {
                    int64_t ret = static_cast<int64_t>(pt_get_ret(regs));
                    if (ret > 0) {
                        auto bfit = t.binder_fds.find(t.pending_binder_mmap_fd);
                        if (bfit != t.binder_fds.end()) {
                            bfit->second.mmap_base = static_cast<uint64_t>(ret);
                            bfit->second.mmap_size = t.pending_binder_mmap_len;
                            bfit->second.mmap_cursor = 0;
                        }
                    }
                    t.pending_binder_mmap_fd = -1;
                }
                if (t.fake_uid || t.fake_zero) {
                    pt_set_ret(regs, 0);
                    dirty = true;
                } else if (t.fake_enosys) {
                    pt_set_ret(regs, static_cast<uint64_t>(-ENOSYS));
                    dirty = true;
                } else if (t.fake_eperm) {
                    pt_set_ret(regs, static_cast<uint64_t>(-EPERM));
                    dirty = true;
                }
                if (t.fix_stat_uid && t.stat_buf_ptr != 0 && static_cast<int64_t>(pt_get_ret(regs)) == 0) {
                    uint32_t zero_ugid[2] = {0u, 0u};
                    pt_write_mem(tid, t.stat_buf_ptr + kKernelStatUidOff, zero_ugid, sizeof(zero_ugid));
                }
                if (t.fix_readlink_exe && t.readlink_buf != 0 && t.readlink_size > 0) {
                    size_t copy_len = std::min<size_t>(t.guest_exe_path.size(), static_cast<size_t>(t.readlink_size));
                    pt_write_mem(tid, t.readlink_buf, t.guest_exe_path.data(), copy_len);
                    pt_set_ret(regs, static_cast<uint64_t>(copy_len));
                    dirty = true;
                }
                if (t.fake_resuid && static_cast<int64_t>(pt_get_ret(regs)) == 0) {
                    uint32_t zero_uid = 0;
                    for (int k = 0; k < 3; ++k) {
                        if (t.resuid_ptrs[k] != 0) {
                            pt_write_mem(tid, t.resuid_ptrs[k], &zero_uid, sizeof(zero_uid));
                        }
                    }
                }
                if (t.emulate_mmap) {
                    uint64_t mapped_addr = pt_get_ret(regs);
                    if (static_cast<int64_t>(mapped_addr) > 0) {
                        char fd_path[64];
                        snprintf(fd_path, sizeof(fd_path), "/proc/%d/fd/%d", static_cast<int>(tid), t.mmap_orig_fd);
                        int src_fd = open(fd_path, O_RDONLY | O_CLOEXEC);
                        if (src_fd >= 0) {
                            std::vector<uint8_t> buf(65536);
                            uint64_t copied = 0;
                            while (copied < t.mmap_orig_len) {
                                size_t chunk = static_cast<size_t>(
                                    std::min<uint64_t>(buf.size(), t.mmap_orig_len - copied));
                                ssize_t n = pread(src_fd, buf.data(), chunk,
                                                  static_cast<off_t>(t.mmap_orig_off + copied));
                                if (n <= 0) break;
                                pt_write_mem(tid, mapped_addr + copied, buf.data(), static_cast<size_t>(n));
                                copied += static_cast<uint64_t>(n);
                            }
                            close(src_fd);
                        }
                    }
                }
                if (t.fix_getcwd && static_cast<int64_t>(pt_get_ret(regs)) > 0) {
                    std::string host_cwd = pt_read_cstr(tid, t.getcwd_buf);
                    if (str_starts_with(host_cwd, rootfs)) {
                        std::string guest_cwd = host_cwd.substr(rootfs.size());
                        if (guest_cwd.empty()) guest_cwd = "/";
                        if (guest_cwd.size() + 1 <= t.getcwd_size) {
                            pt_write_mem(tid, t.getcwd_buf, guest_cwd.c_str(), guest_cwd.size() + 1);
                            pt_set_ret(regs, guest_cwd.size() + 1);
                            dirty = true;
                        }
                    }
                }
                if (dirty) pt_set_regs(tid, regs);
            }
            ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
        } else if (sig == SIGTRAP && ((status >> 16) != 0)) {
            int evt = status >> 16;
            if (evt == PTRACE_EVENT_FORK || evt == PTRACE_EVENT_VFORK || evt == PTRACE_EVENT_CLONE) {
                unsigned long new_pid = 0;
                ptrace(PTRACE_GETEVENTMSG, tid, nullptr, &new_pid);
                if (new_pid > 0) {
                    pid_t np = static_cast<pid_t>(new_pid);
                    // Copy parent fields BEFORE inserting tracees[np] so map rehash cannot invalidate references
                    const auto& ps = tracees[tid];
                    const bool p_active = ps.guest_active;
                    const uint64_t p_sbase = ps.scratch_base;
                    const uint64_t p_ssize = ps.scratch_size;
                    const std::string p_exe = ps.guest_exe_path;
                    auto& child_state = tracees[np];
                    child_state.guest_active = p_active;
                    child_state.scratch_base = p_sbase;
                    child_state.scratch_size = p_ssize;
                    child_state.scratch_slot = (p_sbase != 0)
                        ? acquire_scratch_slot(p_sbase, p_ssize)
                        : 0;
                    child_state.guest_exe_path = p_exe;
                    if (child_state.waiting_for_parent) {
                        child_state.waiting_for_parent = false;
                        ptrace(PTRACE_SYSCALL, np, nullptr, nullptr);
                    }
                }
            } else if (evt == PTRACE_EVENT_EXEC) {
                auto& t = tracees[tid];
                release_scratch_slot(t);
                close_tracee_binder_fds(t);
                t.guest_active = false;
                t.scratch_base = 0;
                t.scratch_slot = 0;
                if (!t.pending_guest_exe_path.empty()) {
                    t.guest_exe_path = t.pending_guest_exe_path;
                    t.pending_guest_exe_path.clear();
                }
                t.restore_regs = false;
                t.fake_uid = false;
                t.fake_zero = false;
                t.fake_enosys = false;
                t.fake_eperm = false;
                t.fake_resuid = false;
                t.fix_stat_uid = false;
                t.fix_getcwd = false;
                t.fix_readlink_exe = false;
                t.emulate_mmap = false;
                t.pending_binder_open = false;
                t.pending_binder_ioctl = false;
                t.waiting_binder_io = false;
            }
            ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
        } else if (sig == SIGSYS) {
            siginfo_t si{};
            if (ptrace(PTRACE_GETSIGINFO, tid, nullptr, &si) == 0 && si.si_code == SYS_SECCOMP) {
                PtRegs regs{};
                if (pt_get_regs(tid, regs)) {
                    auto it = tracees.find(tid);
                    if (it != tracees.end()) {
                        auto& t = it->second;
                        if (t.in_syscall) {
                            t.in_syscall = false;
                            if (t.restore_regs) regs = t.saved_regs;
                        }
                        t.restore_regs = false;
                        t.fake_zero = false;
                        t.fake_enosys = false;
                        t.fake_eperm = false;
                        t.fake_uid = false;
                        t.fake_resuid = false;
                        t.fix_stat_uid = false;
                        t.fix_getcwd = false;
                        t.fix_readlink_exe = false;
                        t.emulate_mmap = false;
                        t.pending_binder_open = false;
                        t.pending_binder_ioctl = false;
                    }
                    pt_set_ret(regs, static_cast<uint64_t>(-ENOSYS));
                    pt_set_regs(tid, regs);
                    ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                    continue;
                }
            }
            ptrace(PTRACE_SYSCALL, tid, nullptr, reinterpret_cast<void*>(static_cast<uintptr_t>(sig)));
        } else {
            if (sig == SIGSTOP && tracees.find(tid) == tracees.end()) {
                tracees[tid].waiting_for_parent = true;
                continue;
            }
            int forward = (sig == SIGSTOP || sig == SIGTRAP) ? 0 : sig;
            ptrace(PTRACE_SYSCALL, tid, nullptr, reinterpret_cast<void*>(static_cast<uintptr_t>(forward)));
        }
    }
    return final_exit;
}

int run_rootless_shell_ptrace(
    const std::string& instance_dir,
    const std::string& loader_path,
    bool guest_root,
    const std::string& shell_cmd
) {
    const std::string rootfs = instance_dir + "/rootfs";
    const std::string run_dir = instance_dir + "/run";
    std::string init_elf = resolve_in_rootfs(rootfs, run_dir, "/bin/sh", true);
    if (!path_exists(init_elf)) {
        init_elf = resolve_in_rootfs(rootfs, run_dir, "/bin/busybox", true);
    }
    if (!path_exists(init_elf)) {
        std::cerr << "rootless: neither /bin/sh nor /bin/busybox exists in " << rootfs << "\n" << std::flush;
        return 127;
    }
    return run_rootless_elf_ptrace(instance_dir, loader_path, init_elf, {"/bin/sh", "-c", shell_cmd}, guest_root);
}

#else

int run_rootless_elf_ptrace(const std::string&, const std::string&, const std::string&, const std::vector<std::string>&, bool) {
    std::cerr << "rootless: 64-bit CPU (ARM64 or x86_64) required\n";
    return 126;
}

int run_rootless_shell_ptrace(const std::string&, const std::string&, bool, const std::string&) {
    std::cerr << "rootless: 64-bit CPU (ARM64 or x86_64) required\n";
    return 126;
}

#endif

// ============================================================================
// Virtual Android Properties & Guest Environment Provisioning (Milestone 2)
// ============================================================================
std::map<std::string, std::string> load_guest_props(const std::string& rootfs) {
    std::map<std::string, std::string> props;
    auto parse_file = [&](const std::string& p) {
        std::istringstream iss(read_text(p));
        std::string line;
        while (std::getline(iss, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            if (line.empty() || line[0] == '#') continue;
            size_t eq = line.find('=');
            if (eq != std::string::npos && eq > 0) {
                props[line.substr(0, eq)] = line.substr(eq + 1);
            }
        }
    };
    parse_file(rootfs + "/system/build.prop");
    parse_file(rootfs + "/data/property/props.conf");
    return props;
}

void save_guest_prop_override(const std::string& rootfs, const std::string& key, const std::string& val) {
    mkdirs(rootfs + "/data/property", 0755);
    std::map<std::string, std::string> overrides;
    {
        std::istringstream iss(read_text(rootfs + "/data/property/props.conf"));
        std::string line;
        while (std::getline(iss, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            size_t eq = line.find('=');
            if (eq != std::string::npos && eq > 0) overrides[line.substr(0, eq)] = line.substr(eq + 1);
        }
    }
    overrides[key] = val;
    std::ostringstream oss;
    for (const auto& kv : overrides) {
        oss << kv.first << "=" << kv.second << "\n";
    }
    write_text(rootfs + "/data/property/props.conf", oss.str());
}

void provision_guest_environment(
    const std::string& rootfs,
    const std::string& servicemgr_path,
    const std::string& system_server_path,
    bool guest_root
) {
    mkdirs(rootfs + "/tmp", 0777);
    mkdirs(rootfs + "/root", 0755);
    mkdirs(rootfs + "/etc", 0755);
    mkdirs(rootfs + "/sbin", 0755);
    mkdirs(rootfs + "/usr/bin", 0755);
    mkdirs(rootfs + "/system/bin", 0755);
    mkdirs(rootfs + "/system/xbin", 0755);
    mkdirs(rootfs + "/system/framework", 0755);
    mkdirs(rootfs + "/data/property", 0755);
    mkdirs(rootfs + "/data/system", 0755);
    mkdirs(rootfs + "/data/app", 0755);
    mkdirs(rootfs + "/data/data", 0755);
    mkdirs(rootfs + "/data/dalvik-cache/arm64", 0777);
    mkdirs(rootfs + "/data/dalvik-cache/x86_64", 0777);
    mkdirs(rootfs + "/data/local/tmp", 0777);
    mkdirs(rootfs + "/mnt/shared", 0755);

    const std::string resolv_path = rootfs + "/etc/resolv.conf";
    if (read_text(resolv_path).empty()) {
        write_text(resolv_path, "nameserver 1.1.1.1\nnameserver 8.8.8.8\n");
    }
    const std::string hosts_path = rootfs + "/etc/hosts";
    if (read_text(hosts_path).empty()) {
        write_text(hosts_path, "127.0.0.1 localhost paradox-vm\n::1 localhost\n");
    }

    // Seed / upgrade isolated guest /system/build.prop (Milestone 7 Android system properties)
    const std::string build_prop = rootfs + "/system/build.prop";
    const std::string existing_bp = read_text(build_prop);
    if (existing_bp.empty() || existing_bp.find("paradox.vm.milestone=7") == std::string::npos) {
        struct utsname uts{};
        uname(&uts);
        std::string abi = (strcmp(uts.machine, "x86_64") == 0) ? "x86_64" : "arm64-v8a";
        std::ostringstream bp;
        bp << "# Paradox VM Milestone 7 Guest Android System Properties\n"
           << "ro.product.model=Paradox VM (Rootless)\n"
           << "ro.product.brand=Paradox\n"
           << "ro.product.manufacturer=ParadoxVM\n"
           << "ro.product.device=paradox_arm64\n"
           << "ro.product.cpu.abi=" << abi << "\n"
           << "ro.build.display.id=ParadoxOS-14-M7\n"
           << "ro.build.version.release=14\n"
           << "ro.build.version.sdk=34\n"
           << "ro.build.type=userdebug\n"
           << "ro.build.tags=test-keys\n"
           << "ro.opengles.version=196608\n"
           << "ro.debuggable=1\n"
           << "ro.secure=0\n"
           << "service.adb.root=1\n"
           << "paradox.vm.engine=rootless_ptrace\n"
           << "paradox.vm.milestone=7\n"
           << "paradox.vm.binder_version=8\n"
           << "paradox.vm.gpu=gles30_egl14\n"
           << "paradox.vm.art=dalvikvm64\n"
           << "paradox.vm.keyboard=enabled\n"
           << "paradox.vm.net=host_bridge\n"
           << "paradox.vm.activity_fw=enabled\n"
           << "paradox.vm.root=" << (guest_root ? "1" : "0") << "\n"
           << "init.svc.vbinderd=running\n"
           << "init.svc.servicemanager=running\n"
           << "init.svc.system_server=running\n"
           << "init.svc.surfaceflinger=running\n";
        write_text(build_prop, bp.str());
    }

    // Copy freestanding guest Binder daemons/CLIs inside guest rootfs
    if (!servicemgr_path.empty() && path_exists(servicemgr_path)) {
        copy_file_bytes(servicemgr_path, rootfs + "/system/bin/paradox_servicemgr", 0755);
    }
    if (!system_server_path.empty() && path_exists(system_server_path)) {
        copy_file_bytes(system_server_path, rootfs + "/system/bin/paradox_system_server", 0755);
    }

    // Provision guest `getprop` (M3 fix: handles absent /data/property/props.conf cleanly under BusyBox awk!)
    const std::string getprop_sh =
        "#!/bin/sh\n"
        "BP=/system/build.prop\n"
        "OV=/data/property/props.conf\n"
        "if [ -f \"$OV\" ]; then\n"
        "  if [ -z \"$1\" ]; then\n"
        "    awk -F= '/^[A-Za-z0-9_.-]+=/{k=$1; sub(/^[^=]*=/,\"\"); v[k]=$0} END{for(k in v) printf \"[%s]: [%s]\\n\",k,v[k]}' \"$BP\" \"$OV\" 2>/dev/null | sort\n"
        "  else\n"
        "    awk -F= -v key=\"$1\" '/^[A-Za-z0-9_.-]+=/{k=$1; sub(/^[^=]*=/,\"\"); if(k==key) res=$0} END{if(res!=\"\") print res}' \"$BP\" \"$OV\" 2>/dev/null\n"
        "  fi\n"
        "else\n"
        "  if [ -z \"$1\" ]; then\n"
        "    awk -F= '/^[A-Za-z0-9_.-]+=/{k=$1; sub(/^[^=]*=/,\"\"); v[k]=$0} END{for(k in v) printf \"[%s]: [%s]\\n\",k,v[k]}' \"$BP\" 2>/dev/null | sort\n"
        "  else\n"
        "    awk -F= -v key=\"$1\" '/^[A-Za-z0-9_.-]+=/{k=$1; sub(/^[^=]*=/,\"\"); if(k==key) res=$0} END{if(res!=\"\") print res}' \"$BP\" 2>/dev/null\n"
        "  fi\n"
        "fi\n";

    const std::string setprop_sh =
        "#!/bin/sh\n"
        "if [ -z \"$1\" ]; then echo 'usage: setprop <key> <value>' >&2; exit 1; fi\n"
        "mkdir -p /data/property\n"
        "OV=/data/property/props.conf\n"
        "touch \"$OV\"\n"
        "grep -v \"^$1=\" \"$OV\" > \"$OV.tmp\" 2>/dev/null || true\n"
        "printf '%s=%s\\n' \"$1\" \"$2\" >> \"$OV.tmp\"\n"
        "mv \"$OV.tmp\" \"$OV\"\n";

    const std::string service_sh =
        "#!/bin/sh\n"
        "SM=/system/bin/paradox_servicemgr\n"
        "if [ ! -x \"$SM\" ]; then echo 'service: paradox_servicemgr missing' >&2; exit 127; fi\n"
        "case \"$1\" in\n"
        "  list) exec \"$SM\" --list ;;\n"
        "  check) exec \"$SM\" --check \"$2\" ;;\n"
        "  add) exec \"$SM\" --add \"$2\" ;;\n"
        "  ping) exec \"$SM\" --ping ;;\n"
        "  selftest) exec \"$SM\" --selftest ;;\n"
        "  *) echo 'Usage: service <list|check NAME|add NAME|ping|selftest>' >&2; exit 1 ;;\n"
        "esac\n";

    const std::string am_sh =
        "#!/bin/sh\n"
        "SS=/system/bin/paradox_system_server\n"
        "if [ ! -x \"$SS\" ]; then echo 'am: paradox_system_server missing' >&2; exit 127; fi\n"
        "case \"$1\" in\n"
        "  start) shift; [ \"$1\" = \"-n\" ] && shift; exec \"$SS\" --am-start \"${1:-com.paradox.guest.demo}\" ;;\n"
        "  stop|force-stop) exec \"$SS\" --am-stop \"${2:-com.paradox.guest.demo}\" ;;\n"
        "  ps|list) exec \"$SS\" --am-ps ;;\n"
        "  ping) exec \"$SS\" --ping ;;\n"
        "  *) echo 'Usage: am <start [-n] PKG | stop PKG | ps | ping>' >&2; exit 1 ;;\n"
        "esac\n";

    const std::string pm_sh =
        "#!/bin/sh\n"
        "SS=/system/bin/paradox_system_server\n"
        "if [ ! -x \"$SS\" ]; then echo 'pm: paradox_system_server missing' >&2; exit 127; fi\n"
        "case \"$1\" in\n"
        "  list) exec \"$SS\" --pm-list ;;\n"
        "  install) exec \"$SS\" --pm-install \"${2:-com.paradox.user.app}\" ;;\n"
        "  uninstall) exec \"$SS\" --pm-uninstall \"${2:-com.paradox.user.app}\" ;;\n"
        "  info) exec \"$SS\" --pm-info \"${2:-android}\" ;;\n"
        "  selftest) exec \"$SS\" --pm-selftest ;;\n"
        "  *) echo 'Usage: pm <list | install PKG | uninstall PKG | info PKG | selftest>' >&2; exit 1 ;;\n"
        "esac\n";

    const std::string dumpsys_sh =
        "#!/bin/sh\n"
        "SS=/system/bin/paradox_system_server\n"
        "if [ ! -x \"$SS\" ]; then echo 'dumpsys: paradox_system_server missing' >&2; exit 127; fi\n"
        "exec \"$SS\" --dumpsys \"${1:-all}\"\n";

    const std::string zygote_spawn_sh =
        "#!/bin/sh\n"
        "SS=/system/bin/paradox_system_server\n"
        "if [ ! -x \"$SS\" ]; then echo 'zygote-spawn: paradox_system_server missing' >&2; exit 127; fi\n"
        "exec \"$SS\" --zygote-spawn \"${1:-com.paradox.guest.app}\"\n";

    const std::string wm_sh =
        "#!/bin/sh\n"
        "SS=/system/bin/paradox_system_server\n"
        "if [ ! -x \"$SS\" ]; then echo 'wm: paradox_system_server missing' >&2; exit 127; fi\n"
        "case \"$1\" in\n"
        "  list) exec \"$SS\" --wm-list ;;\n"
        "  open) exec \"$SS\" --wm-open \"${2:-com.paradox.guest.calc}\" ;;\n"
        "  close) exec \"$SS\" --wm-close \"${2:-com.paradox.guest.calc}\" ;;\n"
        "  info) exec \"$SS\" --wm-info ;;\n"
        "  focus) shift; exec \"$SS\" --wm-focus \"$1\" ;;\n"
        "  net) exec \"$SS\" --net-info ;;\n"
        "  selftest) exec \"$SS\" --wm-selftest ;;\n"
        "  *) echo 'Usage: wm <info | list | open PKG | close PKG | focus PKG | net | selftest>' >&2; exit 1 ;;\n"
        "esac\n";

    const std::string clipboard_sh =
        "#!/bin/sh\n"
        "CB=/dev/paradox_clipboard\n"
        "case \"$1\" in\n"
        "  set) shift; printf '%s' \"$*\" > \"$CB\"; echo \"CLIPBOARD_SET: $*\" ;;\n"
        "  get|\"\") cat \"$CB\" 2>/dev/null; echo \"\" ;;\n"
        "  clear) : > \"$CB\"; echo 'CLIPBOARD_CLEARED' ;;\n"
        "  *) echo 'Usage: clipboard <get | set TEXT | clear>' >&2; exit 1 ;;\n"
        "esac\n";

    // ART automatically appends /<isa>/ (arm64/ or x86_64/) to -Ximage:<dir>/boot.art.
    // On Android 14 untrusted_app SELinux denies reading /apex/apex-info-list.xml, so
    // Mainline-updated /data/misc/apexdata/.../boot.oat would hit ValidateApexVersions mismatch.
    // Only use /data/misc/apexdata boot.art when /apex/apex-info-list.xml is readable;
    // otherwise try factory /system/framework boot.art or run cleanly in imageless mode.
    const std::string art_run_sh =
        "#!/bin/sh\n"
        "DEX=/system/framework/paradox_guest.jar\n"
        "VM=/apex/com.android.art/bin/dalvikvm64\n"
        "[ -x \"$VM\" ] || VM=/system/bin/dalvikvm64\n"
        "if [ ! -x \"$VM\" ]; then echo 'ART_UNAVAILABLE: dalvikvm64 not found on host' >&2; exit 127; fi\n"
        "if [ ! -f \"$DEX\" ]; then echo 'ART_DEX_MISSING: /system/framework/paradox_guest.jar missing' >&2; exit 126; fi\n"
        "mkdir -p /data/dalvik-cache/arm64 /data/dalvik-cache/x86_64 2>/dev/null || true\n"
        "ISA=arm64\n"
        "case \"$(uname -m 2>/dev/null)\" in x86_64) ISA=x86_64 ;; esac\n"
        "IMG_OPT=\"\"\n"
        "if [ -r /apex/apex-info-list.xml ]; then\n"
        "  IMG_BASES=\"/data/misc/apexdata/com.android.art/dalvik-cache /system/framework /apex/com.android.art/javalib\"\n"
        "else\n"
        "  IMG_BASES=\"/system/framework /apex/com.android.art/javalib\"\n"
        "fi\n"
        "for base in $IMG_BASES; do\n"
        "  if [ -r \"$base/$ISA/boot.art\" ]; then IMG_OPT=\"-Ximage:$base/boot.art\"; break; fi\n"
        "done\n"
        "exec \"$VM\" -Xint -Xusejit:false -Xnoimage-dex2oat -Xverify:none -Xms8m -Xmx64m $IMG_OPT -cp \"$DEX\" com.paradox.guest.GuestArtRuntime \"$@\"\n";

    auto install_script = [&](const char* p1, const char* p2, const std::string& content) {
        write_text(rootfs + p1, content);
        chmod((rootfs + p1).c_str(), 0755);
        write_text(rootfs + p2, content);
        chmod((rootfs + p2).c_str(), 0755);
    };
    install_script("/usr/bin/getprop", "/system/bin/getprop", getprop_sh);
    install_script("/usr/bin/setprop", "/system/bin/setprop", setprop_sh);
    install_script("/usr/bin/service", "/system/bin/service", service_sh);
    install_script("/usr/bin/am", "/system/bin/am", am_sh);
    install_script("/usr/bin/pm", "/system/bin/pm", pm_sh);
    install_script("/usr/bin/dumpsys", "/system/bin/dumpsys", dumpsys_sh);
    install_script("/usr/bin/zygote-spawn", "/system/bin/zygote-spawn", zygote_spawn_sh);
    install_script("/usr/bin/wm", "/system/bin/wm", wm_sh);
    install_script("/usr/bin/clipboard", "/system/bin/clipboard", clipboard_sh);
    install_script("/usr/bin/art-run", "/system/bin/art-run", art_run_sh);
    write_text(rootfs + "/etc/.paradox_m4_ver", "7.0\n");

    if (guest_root) {
        const std::string su_script =
            "#!/bin/sh\n"
            "if [ \"$1\" = \"-c\" ]; then shift; exec /bin/sh -c \"$*\"; fi\n"
            "exec /bin/sh \"$@\"\n";
        for (const char* p : {"/sbin/su", "/usr/bin/su", "/system/bin/su", "/system/xbin/su"}) {
            std::string full = rootfs + p;
            if (!path_exists(full)) {
                write_text(full, su_script);
                chmod(full.c_str(), 0755);
            }
        }
    }
}

// ============================================================================
// VM lifecycle management (100% seccomp-safe — zero umount2 on unrooted hosts)
// ============================================================================
void kill_pid_file(const std::string& pid_file, bool force_kill) {
    std::string pid_str = read_text(pid_file);
    pid_t pid = pid_str.empty() ? -1 : static_cast<pid_t>(atoi(pid_str.c_str()));
    if (pid > 1 && kill(pid, 0) == 0) {
        if (!force_kill) {
            kill(-pid, SIGTERM);
            kill(pid, SIGTERM);
            for (int i = 0; i < 25; ++i) {
                usleep(40000);
                if (kill(pid, 0) != 0) break;
            }
        }
        if (kill(pid, 0) == 0) {
            kill(-pid, SIGKILL);
            kill(pid, SIGKILL);
            usleep(60000);
        }
    }
    unlink(pid_file.c_str());
}

void stop_rootless_daemons(const std::string& instance_dir, bool force_kill) {
    const std::string run_dir = instance_dir + "/run";
    kill_pid_file(run_dir + "/init.pid", force_kill);
    kill_pid_file(run_dir + "/system_server.pid", force_kill);
    kill_pid_file(run_dir + "/servicemgr.pid", force_kill);
    kill_pid_file(run_dir + "/vbinder.pid", force_kill);
    unlink((run_dir + "/s/vbinder.sock").c_str());
    unlink((run_dir + "/s/paradox_input").c_str());
    unlink((run_dir + "/s/paradox_gpu").c_str());
    unlink((run_dir + "/s/zygote").c_str());
}

bool query_vbinder_stats(const std::string& sock_path, std::string& out_text) {
    int fd = connect_vbinder_sock(sock_path);
    if (fd < 0) return false;
    bool ok = false;
    if (vbinder_send_msg(fd, VBINDER_OP_STATS, 1, 0, 0, 0, static_cast<uint32_t>(getpid()), static_cast<uint32_t>(getuid()), "", {})) {
        ParadoxVbinderHeader rep{};
        std::string rname;
        std::vector<uint8_t> rpay;
        if (vbinder_recv_msg(fd, rep, rname, rpay) && rep.status == 0) {
            out_text.assign(reinterpret_cast<const char*>(rpay.data()), rpay.size());
            ok = true;
        }
    }
    close(fd);
    return ok;
}

pid_t spawn_detached_process(const std::string& log_path, const std::function<int()>& fn) {
    int pid_pipe[2];
    if (pipe(pid_pipe) != 0) return -1;
    pid_t outer = fork();
    if (outer < 0) {
        close(pid_pipe[0]);
        close(pid_pipe[1]);
        return -1;
    }
    if (outer == 0) {
        close(pid_pipe[0]);
        pid_t child = fork();
        if (child < 0) {
            pid_t err = -errno;
            ssize_t w = write(pid_pipe[1], &err, sizeof(err));
            (void)w;
            close(pid_pipe[1]);
            _exit(1);
        }
        if (child > 0) {
            ssize_t w = write(pid_pipe[1], &child, sizeof(child));
            (void)w;
            close(pid_pipe[1]);
            _exit(0);
        }
        close(pid_pipe[1]);
        setsid();
        int devnull = open("/dev/null", O_RDONLY);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            if (devnull > 2) close(devnull);
        }
        int log_fd = open(log_path.c_str(), O_WRONLY | O_CREAT | O_APPEND, 0644);
        if (log_fd >= 0) {
            dup2(log_fd, STDOUT_FILENO);
            dup2(log_fd, STDERR_FILENO);
            if (log_fd > 2) close(log_fd);
        }
        int rc = fn();
        _exit(rc);
    }
    close(pid_pipe[1]);
    pid_t spawned = -1;
    ssize_t r = read(pid_pipe[0], &spawned, sizeof(spawned));
    close(pid_pipe[0]);
    waitpid(outer, nullptr, 0);
    return (r == static_cast<ssize_t>(sizeof(spawned)) && spawned > 0) ? spawned : -1;
}

long read_proc_rss_kb(pid_t pid) {
    if (pid <= 1) return 0;
    std::istringstream ss(read_text("/proc/" + std::to_string(pid) + "/status"));
    std::string line;
    long rss = 0;
    while (std::getline(ss, line)) {
        if (str_starts_with(line, "VmRSS:")) {
            sscanf(line.c_str(), "VmRSS: %ld kB", &rss);
            break;
        }
    }
    // Also add direct child tracee RSS from /proc/<pid>/task/<pid>/children
    std::istringstream ch(read_text("/proc/" + std::to_string(pid) + "/task/" + std::to_string(pid) + "/children"));
    int cpid = 0;
    while (ch >> cpid) {
        if (cpid > 1 && cpid != pid) {
            std::istringstream css(read_text("/proc/" + std::to_string(cpid) + "/status"));
            std::string cline;
            while (std::getline(css, cline)) {
                if (str_starts_with(cline, "VmRSS:")) {
                    long crss = 0;
                    sscanf(cline.c_str(), "VmRSS: %ld kB", &crss);
                    rss += crss;
                    break;
                }
            }
        }
    }
    return rss;
}

int cmd_boot_rootless(
    const std::string& instance_id,
    const std::string& instance_dir,
    const std::string& loader_path,
    const std::string& vbinderd_path,
    const std::string& guest_fb_path,
    const std::string& servicemgr_path,
    const std::string& system_server_path,
    bool guest_root
) {
    const std::string rootfs = instance_dir + "/rootfs";
    const std::string run_dir = instance_dir + "/run";
    mkdirs(run_dir + "/s", 0755);

    if (!is_dir(rootfs)) {
        std::cerr << "boot-rootless: rootfs missing at " << rootfs << "\n" << std::flush;
        return 2;
    }
    if (!path_exists(loader_path)) {
        std::cerr << "boot-rootless: libparadox_loader.so missing at " << loader_path << "\n" << std::flush;
        return 3;
    }

    stop_rootless_daemons(instance_dir, true);
    provision_guest_environment(rootfs, servicemgr_path, system_server_path, guest_root);
    ensure_binder_backing_file(run_dir);
    ensure_surface_backing_file(run_dir);
    ensure_clipboard_file(run_dir);
    mkdirs(instance_dir + "/shared", 0755);

    const std::string log_path = run_dir + "/boot.log";

    // 1. Start per-instance userspace Binder IPC broker (libparadox_vbinderd.so)
    pid_t vbinder_pid = -1;
    const std::string vbinder_sock = run_dir + "/s/vbinder.sock";
    if (!vbinderd_path.empty() && path_exists(vbinderd_path)) {
        vbinder_pid = spawn_detached_process(run_dir + "/vbinder.log", [&]() -> int {
            const char* argv[] = {vbinderd_path.c_str(), "--serve", vbinder_sock.c_str(), nullptr};
            execv(vbinderd_path.c_str(), const_cast<char* const*>(argv));
            return 127;
        });
        if (vbinder_pid > 0) {
            write_text(run_dir + "/vbinder.pid", std::to_string(vbinder_pid));
            for (int i = 0; i < 40 && !path_exists(vbinder_sock); ++i) usleep(20000);
        }
    }

    // 2. Start guest Android Binder Handle 0 ServiceManager (libparadox_servicemgr.so --serve)
    //    and wait deterministically until vbinderd confirms context_mgr_pid > 0!
    pid_t sm_pid = -1;
    if (!servicemgr_path.empty() && path_exists(servicemgr_path) && path_exists(vbinder_sock)) {
        unlink((run_dir + "/servicemgr.log").c_str());
        sm_pid = spawn_detached_process(run_dir + "/servicemgr.log", [&]() -> int {
            return run_rootless_elf_ptrace(
                instance_dir,
                loader_path,
                servicemgr_path,
                {"/system/bin/servicemanager", "--serve"},
                guest_root);
        });
        if (sm_pid > 0) {
            write_text(run_dir + "/servicemgr.pid", std::to_string(sm_pid));
            for (int i = 0; i < 50; ++i) {
                usleep(30000);
                std::string st;
                if (query_vbinder_stats(vbinder_sock, st) &&
                    st.find("context_mgr_pid=0") == std::string::npos &&
                    st.find("context_mgr_pid=") != std::string::npos) {
                    break;
                }
            }
        }
    }

    // 3. Start Milestone 3 guest Android system_server + zygote64 daemon (libparadox_system_server.so --serve)
    pid_t ss_pid = -1;
    if (!system_server_path.empty() && path_exists(system_server_path) && path_exists(vbinder_sock)) {
        unlink((run_dir + "/system_server.log").c_str());
        ss_pid = spawn_detached_process(run_dir + "/system_server.log", [&]() -> int {
            return run_rootless_elf_ptrace(
                instance_dir,
                loader_path,
                system_server_path,
                {"/system/bin/paradox_system_server", "--serve"},
                guest_root);
        });
        if (ss_pid > 0) {
            write_text(run_dir + "/system_server.pid", std::to_string(ss_pid));
            for (int i = 0; i < 50; ++i) {
                usleep(30000);
                if (read_text(run_dir + "/system_server.log").find("paradox_system_server: active") != std::string::npos) {
                    break;
                }
            }
        }
    }

    // 4. Synchronous preflight inside guest rootfs
    int pipefd[2];
    if (pipe(pipefd) != 0) return 4;
    pid_t check_pid = fork();
    if (check_pid == 0) {
        close(pipefd[0]);
        dup2(pipefd[1], STDOUT_FILENO);
        dup2(pipefd[1], STDERR_FILENO);
        close(pipefd[1]);
        int rc = run_rootless_shell_ptrace(
            instance_dir,
            loader_path,
            guest_root,
            "echo \"GUEST_UID=$(id -u)\"; echo \"GUEST_USER=$(whoami 2>/dev/null || echo unknown)\"; "
            "if [ -f /etc/os-release ]; then grep -m1 PRETTY_NAME /etc/os-release; fi; uname -a"
        );
        _exit(rc);
    }
    close(pipefd[1]);
    std::string preflight_out;
    char rbuf[512];
    ssize_t rn;
    while ((rn = read(pipefd[0], rbuf, sizeof(rbuf))) > 0) {
        preflight_out.append(rbuf, static_cast<size_t>(rn));
    }
    close(pipefd[0]);
    int check_status = 0;
    waitpid(check_pid, &check_status, 0);
    int preflight_rc = WIFEXITED(check_status)
        ? WEXITSTATUS(check_status)
        : (WIFSIGNALED(check_status) ? (128 + WTERMSIG(check_status)) : 1);

    if (preflight_rc != 0 || preflight_out.find("GUEST_UID=") == std::string::npos) {
        write_text(log_path, "[paradox-vmd] Rootless preflight failed (rc=" + std::to_string(preflight_rc) + ")\n" + preflight_out);
        std::cerr << "boot-rootless: guest preflight failed (rc=" << preflight_rc << "): " << preflight_out << "\n" << std::flush;
        stop_rootless_daemons(instance_dir, true);
        return 5;
    }

    std::ostringstream boot_log;
    boot_log << "[paradox-vmd] Paradox VM Milestone 3 booted (id=" << instance_id
             << ", host_uid=" << getuid()
             << ", guest_root=" << (guest_root ? "ON" : "OFF")
             << ", vbinder_pid=" << vbinder_pid
             << ", servicemgr_pid=" << sm_pid
             << ", system_server_pid=" << ss_pid << ")\n"
             << preflight_out;
    write_text(log_path, boot_log.str());

    // 5. Start detached rootless guest SurfaceFlinger compositor (or lightweight init loop)
    const bool use_guest_fb = !guest_fb_path.empty() && path_exists(guest_fb_path) && path_exists(run_dir + "/fb0.shm");
    pid_t sup_pid = spawn_detached_process(log_path, [&]() -> int {
        if (use_guest_fb) {
            return run_rootless_elf_ptrace(
                instance_dir,
                loader_path,
                guest_fb_path,
                {"/system/bin/surfaceflinger"},
                guest_root);
        }
        return run_rootless_shell_ptrace(instance_dir, loader_path, guest_root, "while true; do sleep 30; done");
    });

    if (sup_pid <= 0) {
        std::cerr << "boot-rootless: failed to spawn detached supervisor\n" << std::flush;
        stop_rootless_daemons(instance_dir, true);
        return 8;
    }

    write_text(run_dir + "/init.pid", std::to_string(sup_pid));
    write_text(run_dir + "/mode", "rootless_ptrace\n");

    usleep(180000);
    bool alive = (kill(sup_pid, 0) == 0);
    bool vb_alive = (vbinder_pid > 0 && kill(vbinder_pid, 0) == 0);
    bool sm_alive = (sm_pid > 0 && kill(sm_pid, 0) == 0);
    bool ss_alive = (ss_pid > 0 && kill(ss_pid, 0) == 0);
    long total_rss = read_proc_rss_kb(sup_pid)
        + (vb_alive ? read_proc_rss_kb(vbinder_pid) : 0)
        + (sm_alive ? read_proc_rss_kb(sm_pid) : 0)
        + (ss_alive ? read_proc_rss_kb(ss_pid) : 0);

    std::string guest_os = "Linux Rootless";
    size_t pn = preflight_out.find("PRETTY_NAME=");
    if (pn != std::string::npos) {
        size_t eol = preflight_out.find('\n', pn);
        guest_os = preflight_out.substr(pn + 12, eol == std::string::npos ? std::string::npos : (eol - pn - 12));
        while (!guest_os.empty() && (guest_os.front() == '"' || guest_os.front() == '\'')) guest_os.erase(guest_os.begin());
        while (!guest_os.empty() && (guest_os.back() == '"' || guest_os.back() == '\'' || guest_os.back() == '\r')) guest_os.pop_back();
    }

    std::cout << "booted=" << (alive ? 1 : 0) << "\n"
              << "pid=" << sup_pid << "\n"
              << "vbinder_pid=" << (vb_alive ? vbinder_pid : -1) << "\n"
              << "servicemgr_pid=" << (sm_alive ? sm_pid : -1) << "\n"
              << "system_server_pid=" << (ss_alive ? ss_pid : -1) << "\n"
              << "compositor=" << (use_guest_fb ? 1 : 0) << "\n"
              << "rss_kb=" << total_rss << "\n"
              << "mode=rootless_ptrace\n"
              << "guest_root=" << (guest_root ? 1 : 0) << "\n"
              << "guest_os=" << guest_os << "\n"
              << std::flush;
    return alive ? 0 : 9;
}

int cmd_status(const std::string& instance_dir) {
    const std::string run_dir = instance_dir + "/run";
    auto check_pid = [&](const std::string& f) -> pid_t {
        std::string s = read_text(f);
        pid_t p = s.empty() ? -1 : static_cast<pid_t>(atoi(s.c_str()));
        return (p > 1 && kill(p, 0) == 0) ? p : -1;
    };

    pid_t pid = check_pid(run_dir + "/init.pid");
    pid_t vb_pid = check_pid(run_dir + "/vbinder.pid");
    pid_t sm_pid = check_pid(run_dir + "/servicemgr.pid");
    pid_t ss_pid = check_pid(run_dir + "/system_server.pid");
    bool running = (pid > 1);
    bool vb_running = (vb_pid > 1);
    bool sm_running = (sm_pid > 1);
    bool ss_running = (ss_pid > 1);

    long rss_kb = 0;
    long threads = 0;
    if (running) {
        rss_kb += read_proc_rss_kb(pid);
        std::istringstream ss(read_text("/proc/" + std::to_string(pid) + "/status"));
        std::string line;
        while (std::getline(ss, line)) {
            if (str_starts_with(line, "Threads:")) {
                sscanf(line.c_str(), "Threads: %ld", &threads);
                break;
            }
        }
    }
    if (vb_running) rss_kb += read_proc_rss_kb(vb_pid);
    if (sm_running) rss_kb += read_proc_rss_kb(sm_pid);
    if (ss_running) rss_kb += read_proc_rss_kb(ss_pid);

    std::cout << "running=" << (running ? 1 : 0) << "\n"
              << "pid=" << (running ? pid : -1) << "\n"
              << "vbinder_running=" << (vb_running ? 1 : 0) << "\n"
              << "vbinder_pid=" << (vb_running ? vb_pid : -1) << "\n"
              << "servicemgr_running=" << (sm_running ? 1 : 0) << "\n"
              << "servicemgr_pid=" << (sm_running ? sm_pid : -1) << "\n"
              << "system_server_running=" << (ss_running ? 1 : 0) << "\n"
              << "system_server_pid=" << (ss_running ? ss_pid : -1) << "\n"
              << "rss_kb=" << rss_kb << "\n"
              << "threads=" << threads << "\n"
              << "mode=rootless_ptrace\n"
              << std::flush;
    return 0;
}

int cmd_stop(const std::string& instance_dir, bool force_kill) {
    stop_rootless_daemons(instance_dir, force_kill);
    std::cout << "stopped=1\n" << std::flush;
    return 0;
}

int cmd_reset(const std::string& instance_dir) {
    stop_rootless_daemons(instance_dir, true);
    remove_recursive(instance_dir + "/rootfs");
    mkdirs(instance_dir + "/rootfs", 0755);
    remove_recursive(instance_dir + "/run");
    mkdirs(instance_dir + "/run/s", 0755);
    std::cout << "reset=1\n" << std::flush;
    return 0;
}

int cmd_props_list(
    const std::string& instance_dir,
    const std::string& servicemgr_path,
    const std::string& system_server_path,
    bool guest_root
) {
    const std::string rootfs = instance_dir + "/rootfs";
    if (!path_exists(rootfs + "/system/build.prop")) {
        provision_guest_environment(rootfs, servicemgr_path, system_server_path, guest_root);
    }
    auto props = load_guest_props(rootfs);
    for (const auto& kv : props) {
        std::cout << kv.first << "=" << kv.second << "\n";
    }
    std::cout << std::flush;
    return 0;
}

int cmd_props_set(const std::string& instance_dir, const std::string& key, const std::string& val) {
    if (key.empty()) return 1;
    save_guest_prop_override(instance_dir + "/rootfs", key, val);
    std::cout << "set=1\n" << std::flush;
    return 0;
}

} // namespace

int main(int argc, char** argv) {
    install_host_sigsys_handler();
    if (argc < 2) {
        std::cerr << "Usage: paradox_vmd <probe|boot-rootless|exec-rootless|exec-elf-rootless|status|stop|reset|props-list|props-set> [options]\n";
        return 1;
    }

    std::string cmd = argv[1];
    std::string id, dir, loader, vbinderd, guest_fb, servicemgr, system_server, elf_path, shell_cmd, prop_key, prop_val;
    std::vector<std::string> elf_args;
    bool guest_root = true;
    bool force = false;

    for (int i = 2; i < argc; ++i) {
        std::string a = argv[i];
        auto next = [&]() -> std::string { return (i + 1 < argc) ? std::string(argv[++i]) : std::string(); };
        if (a == "--id") id = next();
        else if (a == "--dir") dir = next();
        else if (a == "--loader") loader = next();
        else if (a == "--vbinderd") vbinderd = next();
        else if (a == "--guest-fb") guest_fb = next();
        else if (a == "--servicemgr") servicemgr = next();
        else if (a == "--system-server") system_server = next();
        else if (a == "--elf") elf_path = next();
        else if (a == "--arg") elf_args.push_back(next());
        else if (a == "--cmd") shell_cmd = next();
        else if (a == "--key") prop_key = next();
        else if (a == "--val") prop_val = next();
        else if (a == "--guest-root") guest_root = (next() == "1");
        else if (a == "--force") force = true;
    }

    if (cmd == "probe") return cmd_probe(loader, vbinderd, guest_fb, servicemgr, system_server);
    if (cmd == "boot-rootless") return cmd_boot_rootless(id, dir, loader, vbinderd, guest_fb, servicemgr, system_server, guest_root);
    if (cmd == "exec-rootless") {
        const std::string rf = dir + "/rootfs";
        if (read_text(rf + "/etc/.paradox_m4_ver").find("7.0") == std::string::npos ||
            !path_exists(rf + "/usr/bin/wm") ||
            !path_exists(rf + "/etc/hosts") ||
            (!servicemgr.empty() && !path_exists(rf + "/system/bin/paradox_servicemgr")) ||
            (!system_server.empty() && !path_exists(rf + "/system/bin/paradox_system_server"))) {
            provision_guest_environment(rf, servicemgr, system_server, guest_root);
        }
        return run_rootless_shell_ptrace(dir, loader, guest_root, shell_cmd);
    }
    if (cmd == "exec-elf-rootless") {
        std::vector<std::string> argv_vec = {elf_path};
        for (const auto& x : elf_args) argv_vec.push_back(x);
        return run_rootless_elf_ptrace(dir, loader, elf_path, argv_vec, guest_root);
    }
    if (cmd == "status") return cmd_status(dir);
    if (cmd == "stop") return cmd_stop(dir, force);
    if (cmd == "reset") return cmd_reset(dir);
    if (cmd == "props-list") return cmd_props_list(dir, servicemgr, system_server, guest_root);
    if (cmd == "props-set") return cmd_props_set(dir, prop_key, prop_val);

    std::cerr << "Unknown command: " << cmd << "\n";
    return 1;
}
