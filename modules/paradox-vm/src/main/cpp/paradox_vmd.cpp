/*
 * Copyright (C) 2026 Paradox Launcher Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * paradox_vmd — Clean-room Linux namespace Android container runtime binary.
 * Packaged as libparadox_vmd.so inside jniLibs/<abi>/ for Android 10-15 W^X execution.
 */

#include <cerrno>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <elf.h>
#include <fcntl.h>
#include <fstream>
#include <iostream>
#include <linux/ioctl.h>
#include <linux/loop.h>
#include <sched.h>
#include <signal.h>
#include <sstream>
#include <string>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysinfo.h>
#include <sys/sysmacros.h>
#ifdef __ANDROID__
#include <sys/system_properties.h>
#endif
#include <sys/uio.h>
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

void write_stderr_literal(const char* s) {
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
    write_stderr_literal("paradox_vmd: host SIGSYS (seccomp trapped syscall ");
    write_stderr_int(si ? si->si_syscall : -1);
    write_stderr_literal(")\n");
    _exit(128 + SIGSYS);
}

void install_host_sigsys_handler() {
    struct sigaction sa{};
    sa.sa_sigaction = paradox_host_sigsys_handler;
    sa.sa_flags = SA_SIGINFO;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGSYS, &sa, nullptr);
}

// Portable Linux UAPI binderfs_device definition (works across all NDK API headers)
struct ParadoxBinderfsDevice {
    char name[256];
    uint32_t major;
    uint32_t minor;
};

constexpr unsigned long kBinderCtlAdd = _IOWR('b', 1, ParadoxBinderfsDevice);

// Android sparse image constants (AOSP libsparse wire format)
constexpr uint32_t kSparseHeaderMagic = 0xED26FF3A;
constexpr uint16_t kChunkTypeRaw = 0xCAC1;
constexpr uint16_t kChunkTypeFill = 0xCAC2;
constexpr uint16_t kChunkTypeDontCare = 0xCAC3;
constexpr uint16_t kChunkTypeCrc32 = 0xCAC4;

struct SparseHeader {
    uint32_t magic;
    uint16_t major_version;
    uint16_t minor_version;
    uint16_t file_hdr_sz;
    uint16_t chunk_hdr_sz;
    uint32_t blk_sz;
    uint32_t total_blks;
    uint32_t total_chunks;
    uint32_t image_checksum;
};

struct ChunkHeader {
    uint16_t chunk_type;
    uint16_t reserved1;
    uint32_t chunk_sz;
    uint32_t total_sz;
};

int do_pivot_root(const char* new_root, const char* put_old) {
    return static_cast<int>(syscall(SYS_pivot_root, new_root, put_old));
}

bool path_exists(const std::string& p) {
    struct stat st{};
    return stat(p.c_str(), &st) == 0;
}

bool is_dir(const std::string& p) {
    struct stat st{};
    return stat(p.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

bool mkdirs(const std::string& path, mode_t mode = 0755) {
    if (path.empty()) return false;
    if (is_dir(path)) return true;
    std::string cur;
    for (size_t i = 0; i < path.size(); ++i) {
        cur.push_back(path[i]);
        if (path[i] == '/' && cur.size() > 1) {
            if (mkdir(cur.c_str(), mode) != 0 && errno != EEXIST) {
                return false;
            }
        }
    }
    return mkdir(path.c_str(), mode) == 0 || errno == EEXIST;
}

std::string read_text(const std::string& path) {
    std::ifstream ifs(path, std::ios::in | std::ios::binary);
    if (!ifs.is_open()) return {};
    std::ostringstream ss;
    ss << ifs.rdbuf();
    return ss.str();
}

bool write_text(const std::string& path, const std::string& content, mode_t mode = 0644) {
    int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, mode);
    if (fd < 0) return false;
    const char* ptr = content.data();
    size_t left = content.size();
    while (left > 0) {
        ssize_t n = write(fd, ptr, left);
        if (n <= 0) {
            close(fd);
            return false;
        }
        ptr += n;
        left -= static_cast<size_t>(n);
    }
    close(fd);
    return true;
}

void remove_recursive(const std::string& path) {
    struct stat st{};
    if (lstat(path.c_str(), &st) != 0) return;
    if (S_ISDIR(st.st_mode)) {
        DIR* dir = opendir(path.c_str());
        if (dir) {
            struct dirent* ent;
            while ((ent = readdir(dir)) != nullptr) {
                if (strcmp(ent->d_name, ".") == 0 || strcmp(ent->d_name, "..") == 0) continue;
                remove_recursive(path + "/" + ent->d_name);
            }
            closedir(dir);
        }
        rmdir(path.c_str());
    } else {
        unlink(path.c_str());
    }
}

std::string get_prop(const char* name) {
#ifdef __ANDROID__
    char buf[PROP_VALUE_MAX] = {};
    __system_property_get(name, buf);
    return std::string(buf);
#else
    (void)name;
    return {};
#endif
}

struct RootlessProbeResult {
    bool ptrace_ok = false;
    int ptrace_errno = 0;
    bool execmem_ok = false;
    int execmem_errno = 0;
    bool rwx_anon_ok = false;
};

RootlessProbeResult probe_rootless_capabilities() {
    RootlessProbeResult out{};

    // 1. Empirical ptrace self-test (PTRACE_TRACEME on a short-lived child)
    int pipefd[2];
    if (pipe(pipefd) == 0) {
        pid_t child = fork();
        if (child == 0) {
            close(pipefd[0]);
            int err = 0;
            if (ptrace(PTRACE_TRACEME, 0, nullptr, nullptr) != 0) {
                err = errno;
                ssize_t w = write(pipefd[1], &err, sizeof(err));
                (void)w;
                close(pipefd[1]);
                _exit(1);
            }
            close(pipefd[1]);
            raise(SIGSTOP);
            _exit(0);
        } else if (child > 0) {
            close(pipefd[1]);
            int st = 0;
            waitpid(child, &st, 0);
            if (WIFSTOPPED(st)) {
                out.ptrace_ok = true;
                ptrace(PTRACE_KILL, child, nullptr, nullptr);
                waitpid(child, &st, 0);
            } else {
                int child_err = EPERM;
                ssize_t n = read(pipefd[0], &child_err, sizeof(child_err));
                out.ptrace_errno = (n == static_cast<ssize_t>(sizeof(child_err))) ? child_err : EPERM;
            }
            close(pipefd[0]);
        } else {
            out.ptrace_errno = errno;
            close(pipefd[0]);
            close(pipefd[1]);
        }
    }

    // 2. Empirical anonymous RW -> RX execmem test (W^X safe ELF64 loader prerequisite)
    void* mem = mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem != MAP_FAILED) {
        if (mprotect(mem, 4096, PROT_READ | PROT_EXEC) == 0) {
            out.execmem_ok = true;
        } else {
            out.execmem_errno = errno;
        }
        munmap(mem, 4096);
    } else {
        out.execmem_errno = errno;
    }

    // 3. Anonymous RWX test (used for shared-library PROT_EXEC mmap emulation under strict W^X)
    void* rwx = mmap(nullptr, 4096, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (rwx != MAP_FAILED) {
        out.rwx_anon_ok = true;
        munmap(rwx, 4096);
    }
    return out;
}

bool host_supports_aarch32() {
    if (!get_prop("ro.product.cpu.abilist32").empty()) return true;
    if (get_prop("ro.product.cpu.abilist").find("armeabi") != std::string::npos) return true;
    if (path_exists("/proc/sys/abi/swp_emulation") ||
        path_exists("/proc/sys/abi/cp15_barrier_emulation") ||
        path_exists("/proc/sys/abi/setend_emulation")) {
        return true;
    }
    std::string cpuinfo = read_text("/proc/cpuinfo");
    return cpuinfo.find("aarch32_el0") != std::string::npos;
}

struct NsProbeResult {
    bool unshare_ok = false;
    int unshare_errno = 0;
    bool mount_ok = false;
    int mount_errno = 0;
};

NsProbeResult run_ns_probe(int flags, bool test_mount) {
    NsProbeResult out{};
    int pipefd[2];
    if (pipe(pipefd) != 0) return out;
    pid_t pid = fork();
    if (pid < 0) {
        close(pipefd[0]);
        close(pipefd[1]);
        return out;
    }
    if (pid == 0) {
        close(pipefd[0]);
        int wire[4] = {0, 0, 0, 0};
        if (unshare(flags) == 0) {
            wire[0] = 1;
            if (test_mount) {
                if (mount("none", "/", nullptr, MS_REC | MS_PRIVATE, nullptr) == 0) {
                    wire[2] = 1;
                } else {
                    wire[3] = errno;
                }
            }
        } else {
            wire[1] = errno;
        }
        ssize_t written = write(pipefd[1], wire, sizeof(wire));
        (void)written;
        close(pipefd[1]);
        _exit(0);
    }
    close(pipefd[1]);
    int wire[4] = {0, 0, 0, 0};
    ssize_t n = read(pipefd[0], wire, sizeof(wire));
    close(pipefd[0]);
    waitpid(pid, nullptr, 0);
    if (n == static_cast<ssize_t>(sizeof(wire))) {
        out.unshare_ok = wire[0] != 0;
        out.unshare_errno = wire[1];
        out.mount_ok = wire[2] != 0;
        out.mount_errno = wire[3];
    }
    return out;
}

bool read_exact(int fd, void* buf, size_t len) {
    uint8_t* ptr = static_cast<uint8_t*>(buf);
    size_t left = len;
    while (left > 0) {
        ssize_t n = read(fd, ptr, left);
        if (n <= 0) return false;
        ptr += n;
        left -= static_cast<size_t>(n);
    }
    return true;
}

bool write_exact(int fd, const void* buf, size_t len) {
    const uint8_t* ptr = static_cast<const uint8_t*>(buf);
    size_t left = len;
    while (left > 0) {
        ssize_t n = write(fd, ptr, left);
        if (n <= 0) return false;
        ptr += n;
        left -= static_cast<size_t>(n);
    }
    return true;
}

bool is_sparse_image(const std::string& path) {
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    uint32_t magic = 0;
    bool ok = read_exact(fd, &magic, sizeof(magic));
    close(fd);
    return ok && magic == kSparseHeaderMagic;
}

bool unsparse_image(const std::string& src_path, const std::string& dst_path) {
    int in_fd = open(src_path.c_str(), O_RDONLY | O_CLOEXEC);
    if (in_fd < 0) {
        std::cerr << "unsparse: open(" << src_path << ") failed: " << strerror(errno) << "\n";
        return false;
    }
    SparseHeader hdr{};
    if (!read_exact(in_fd, &hdr, sizeof(hdr)) || hdr.magic != kSparseHeaderMagic) {
        close(in_fd);
        return false;
    }
    if (hdr.file_hdr_sz > sizeof(hdr)) {
        lseek(in_fd, static_cast<off_t>(hdr.file_hdr_sz - sizeof(hdr)), SEEK_CUR);
    }

    int out_fd = open(dst_path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (out_fd < 0) {
        std::cerr << "unsparse: open(" << dst_path << ") failed: " << strerror(errno) << "\n";
        close(in_fd);
        return false;
    }

    const uint64_t total_out_bytes = static_cast<uint64_t>(hdr.blk_sz) * hdr.total_blks;
    std::vector<uint8_t> buf(256 * 1024);

    for (uint32_t c = 0; c < hdr.total_chunks; ++c) {
        ChunkHeader ch{};
        if (!read_exact(in_fd, &ch, sizeof(ch))) {
            close(in_fd);
            close(out_fd);
            return false;
        }
        if (hdr.chunk_hdr_sz > sizeof(ch)) {
            lseek(in_fd, static_cast<off_t>(hdr.chunk_hdr_sz - sizeof(ch)), SEEK_CUR);
        }
        const uint64_t chunk_data_bytes = static_cast<uint64_t>(ch.chunk_sz) * hdr.blk_sz;
        const uint64_t payload_bytes = ch.total_sz >= hdr.chunk_hdr_sz
            ? static_cast<uint64_t>(ch.total_sz - hdr.chunk_hdr_sz)
            : 0ULL;

        if (ch.chunk_type == kChunkTypeRaw) {
            uint64_t left = chunk_data_bytes;
            while (left > 0) {
                size_t step = static_cast<size_t>(std::min<uint64_t>(left, buf.size()));
                if (!read_exact(in_fd, buf.data(), step) || !write_exact(out_fd, buf.data(), step)) {
                    close(in_fd);
                    close(out_fd);
                    return false;
                }
                left -= step;
            }
        } else if (ch.chunk_type == kChunkTypeFill) {
            uint32_t fill_val = 0;
            if (!read_exact(in_fd, &fill_val, sizeof(fill_val))) {
                close(in_fd);
                close(out_fd);
                return false;
            }
            uint32_t* wbuf = reinterpret_cast<uint32_t*>(buf.data());
            const size_t words = buf.size() / sizeof(uint32_t);
            for (size_t i = 0; i < words; ++i) wbuf[i] = fill_val;
            uint64_t left = chunk_data_bytes;
            while (left > 0) {
                size_t step = static_cast<size_t>(std::min<uint64_t>(left, buf.size()));
                if (!write_exact(out_fd, buf.data(), step)) {
                    close(in_fd);
                    close(out_fd);
                    return false;
                }
                left -= step;
            }
        } else if (ch.chunk_type == kChunkTypeDontCare) {
            if (lseek(out_fd, static_cast<off_t>(chunk_data_bytes), SEEK_CUR) < 0) {
                close(in_fd);
                close(out_fd);
                return false;
            }
        } else if (ch.chunk_type == kChunkTypeCrc32) {
            if (payload_bytes > 0) {
                lseek(in_fd, static_cast<off_t>(payload_bytes), SEEK_CUR);
            }
        } else {
            std::cerr << "unsparse: unknown chunk type 0x" << std::hex << ch.chunk_type << "\n";
            close(in_fd);
            close(out_fd);
            return false;
        }
    }

    if (ftruncate(out_fd, static_cast<off_t>(total_out_bytes)) != 0) {
        std::cerr << "unsparse: ftruncate failed: " << strerror(errno) << "\n";
    }
    close(in_fd);
    close(out_fd);
    return true;
}

std::string resolve_loop_device_path(int loop_num) {
    std::string android_path = "/dev/block/loop" + std::to_string(loop_num);
    if (path_exists(android_path)) return android_path;
    std::string linux_path = "/dev/loop" + std::to_string(loop_num);
    if (path_exists(linux_path)) return linux_path;
    // Try creating /dev/block/loopN if parent dir exists
    if (is_dir("/dev/block")) {
        if (mknod(android_path.c_str(), S_IFBLK | 0600, makedev(7, static_cast<unsigned int>(loop_num))) == 0) {
            return android_path;
        }
    }
    mknod(linux_path.c_str(), S_IFBLK | 0600, makedev(7, static_cast<unsigned int>(loop_num)));
    return linux_path;
}

bool loop_mount_image(const std::string& image_path, const std::string& mount_point, bool read_only, std::string& out_loop_dev) {
    mkdirs(mount_point);
    int ctl_fd = open("/dev/loop-control", O_RDWR | O_CLOEXEC);
    if (ctl_fd < 0) {
        std::cerr << "open(/dev/loop-control) failed: " << strerror(errno) << "\n";
        return false;
    }
    int loop_num = ioctl(ctl_fd, LOOP_CTL_GET_FREE);
    close(ctl_fd);
    if (loop_num < 0) {
        std::cerr << "LOOP_CTL_GET_FREE failed: " << strerror(errno) << "\n";
        return false;
    }

    std::string loop_dev = resolve_loop_device_path(loop_num);
    int open_flags = (read_only ? O_RDONLY : O_RDWR) | O_CLOEXEC;
    int img_fd = open(image_path.c_str(), open_flags);
    if (img_fd < 0 && !read_only) {
        img_fd = open(image_path.c_str(), O_RDONLY | O_CLOEXEC);
        read_only = true;
    }
    if (img_fd < 0) {
        std::cerr << "open(" << image_path << ") failed: " << strerror(errno) << "\n";
        return false;
    }

    int loop_fd = open(loop_dev.c_str(), (read_only ? O_RDONLY : O_RDWR) | O_CLOEXEC);
    if (loop_fd < 0) {
        loop_fd = open(loop_dev.c_str(), O_RDWR | O_CLOEXEC);
    }
    if (loop_fd < 0) {
        std::cerr << "open(" << loop_dev << ") failed: " << strerror(errno) << "\n";
        close(img_fd);
        return false;
    }

    if (ioctl(loop_fd, LOOP_SET_FD, img_fd) < 0) {
        std::cerr << "LOOP_SET_FD(" << loop_dev << ") failed: " << strerror(errno) << "\n";
        close(loop_fd);
        close(img_fd);
        return false;
    }
    close(img_fd);

    struct loop_info64 li{};
    li.lo_flags = LO_FLAGS_AUTOCLEAR | (read_only ? LO_FLAGS_READ_ONLY : 0);
    ioctl(loop_fd, LOOP_SET_STATUS64, &li);
    close(loop_fd);

    unsigned long mflags = MS_RELATIME | (read_only ? MS_RDONLY : 0);
    const char* fs_types[] = {"ext4", "erofs", "squashfs"};
    bool mounted = false;
    for (const char* fs : fs_types) {
        const char* opts = (strcmp(fs, "ext4") == 0 && !read_only) ? "errors=remount-ro" : nullptr;
        if (mount(loop_dev.c_str(), mount_point.c_str(), fs, mflags, opts) == 0) {
            mounted = true;
            break;
        }
    }
    if (!mounted) {
        std::cerr << "mount(" << loop_dev << " -> " << mount_point << ") failed: " << strerror(errno) << "\n";
        int fd = open(loop_dev.c_str(), O_RDWR | O_CLOEXEC);
        if (fd >= 0) {
            ioctl(fd, LOOP_CLR_FD, 0);
            close(fd);
        }
        return false;
    }
    out_loop_dev = loop_dev;
    return true;
}

bool allocate_binderfs_node(const std::string& node_name, std::string& out_host_path) {
    int ctl_fd = open("/dev/binderfs/binder-control", O_RDONLY | O_CLOEXEC);
    if (ctl_fd < 0) return false;
    ParadoxBinderfsDevice dev{};
    snprintf(dev.name, sizeof(dev.name), "%s", node_name.c_str());
    int rc = ioctl(ctl_fd, kBinderCtlAdd, &dev);
    close(ctl_fd);
    if (rc < 0 && errno != EEXIST) return false;
    out_host_path = "/dev/binderfs/" + node_name;
    chmod(out_host_path.c_str(), 0666);
    return path_exists(out_host_path);
}

bool create_virtual_framebuffer(const std::string& fb_path, int width, int height) {
    if (width <= 0) width = 720;
    if (height <= 0) height = 1280;
    const size_t byte_size = static_cast<size_t>(width) * static_cast<size_t>(height) * 4ULL;
    int fd = open(fb_path.c_str(), O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0666);
    if (fd < 0) return false;
    if (ftruncate(fd, static_cast<off_t>(byte_size)) != 0) {
        close(fd);
        return false;
    }
    // Paint an initial dark slate frame (RGBA8888: 0xFF14181F) so the Surface shows a valid frame while guest boots
    std::vector<uint32_t> row(static_cast<size_t>(width), 0xFF1F1814u);
    for (int y = 0; y < height; ++y) {
        if (!write_exact(fd, row.data(), row.size() * sizeof(uint32_t))) break;
    }
    chmod(fb_path.c_str(), 0666);
    close(fd);
    return true;
}

void setup_guest_root_overlay(const std::string& overlay_upper, bool enabled) {
    const std::string xbin_dir = overlay_upper + "/system/xbin";
    const std::string bin_dir = overlay_upper + "/system/bin";
    const std::string su_xbin = xbin_dir + "/su";
    const std::string su_paradox = bin_dir + "/paradox-su";
    const std::string prop_marker = overlay_upper + "/system/paradox_guest_root.prop";

    if (!enabled) {
        unlink(su_xbin.c_str());
        unlink(su_paradox.c_str());
        unlink(prop_marker.c_str());
        return;
    }

    mkdirs(xbin_dir, 0755);
    mkdirs(bin_dir, 0755);

    // Self-contained guest-scoped root shim inside the container overlay ONLY.
    // Operates solely within the container's own PID/mount namespace; does not touch host OS.
    const std::string su_script =
        "#!/system/bin/sh\n"
        "# Paradox Guest Root Helper (guest-container scoped)\n"
        "export PATH=/system/bin:/system/xbin:/vendor/bin\n"
        "if [ \"$1\" = \"-c\" ]; then\n"
        "  shift\n"
        "  exec /system/bin/sh -c \"$*\"\n"
        "elif [ \"$1\" = \"-v\" ] || [ \"$1\" = \"--version\" ]; then\n"
        "  echo \"ParadoxGuestSU 1.0 (guest-only)\"\n"
        "  exit 0\n"
        "elif [ $# -eq 0 ]; then\n"
        "  exec /system/bin/sh\n"
        "else\n"
        "  exec /system/bin/sh -c \"$*\"\n"
        "fi\n";

    write_text(su_xbin, su_script, 0755);
    chmod(su_xbin.c_str(), 0755);
    write_text(su_paradox, su_script, 0755);
    chmod(su_paradox.c_str(), 0755);
    write_text(prop_marker, "ro.paradox.guest_root=1\nro.debuggable=1\n", 0644);
}

bool apply_cgroups(const std::string& short_id, pid_t init_pid, int ram_mb, int cpu_cores, const std::string& run_dir) {
    if (init_pid <= 0) return false;
    const std::string pid_str = std::to_string(init_pid);
    const std::string tag = "paradox-vm-" + short_id;
    std::vector<std::string> applied_dirs;

    if (path_exists("/sys/fs/cgroup/cgroup.controllers")) {
        const std::string cg = "/sys/fs/cgroup/" + tag;
        if (mkdirs(cg)) {
            if (ram_mb > 0) {
                write_text(cg + "/memory.max", std::to_string(static_cast<uint64_t>(ram_mb) * 1024ULL * 1024ULL));
            }
            if (cpu_cores > 0) {
                const long period = 100000;
                write_text(cg + "/cpu.max", std::to_string(period * cpu_cores) + " " + std::to_string(period));
            }
            if (write_text(cg + "/cgroup.procs", pid_str)) {
                applied_dirs.push_back(cg);
            }
        }
    } else {
        if (ram_mb > 0 && is_dir("/sys/fs/cgroup/memory")) {
            const std::string cg = "/sys/fs/cgroup/memory/" + tag;
            if (mkdirs(cg) &&
                write_text(cg + "/memory.limit_in_bytes", std::to_string(static_cast<uint64_t>(ram_mb) * 1024ULL * 1024ULL)) &&
                write_text(cg + "/tasks", pid_str)) {
                applied_dirs.push_back(cg);
            }
        }
        if (cpu_cores > 0 && is_dir("/sys/fs/cgroup/cpu")) {
            const std::string cg = "/sys/fs/cgroup/cpu/" + tag;
            const long period = 100000;
            if (mkdirs(cg) &&
                write_text(cg + "/cpu.cfs_period_us", std::to_string(period)) &&
                write_text(cg + "/cpu.cfs_quota_us", std::to_string(period * cpu_cores)) &&
                write_text(cg + "/tasks", pid_str)) {
                applied_dirs.push_back(cg);
            }
        }
    }

    if (!applied_dirs.empty()) {
        std::ostringstream ss;
        for (const auto& d : applied_dirs) ss << d << "\n";
        write_text(run_dir + "/cgroups", ss.str());
        return true;
    }
    return false;
}

int cmd_probe() {
    struct utsname uts{};
    uname(&uts);

    struct sysinfo si{};
    long total_ram_mb = -1;
    long avail_ram_mb = -1;
    if (sysinfo(&si) == 0) {
        total_ram_mb = static_cast<long>((static_cast<uint64_t>(si.totalram) * si.mem_unit) / (1024ULL * 1024ULL));
        avail_ram_mb = static_cast<long>((static_cast<uint64_t>(si.freeram) * si.mem_unit) / (1024ULL * 1024ULL));
    }
    // Refine available RAM from /proc/meminfo MemAvailable when readable
    std::string meminfo = read_text("/proc/meminfo");
    size_t pos = meminfo.find("MemAvailable:");
    if (pos != std::string::npos) {
        unsigned long kb = 0;
        if (sscanf(meminfo.c_str() + pos, "MemAvailable:%lu", &kb) == 1) {
            avail_ram_mb = static_cast<long>(kb / 1024UL);
        }
    }

    int loop_fd = open("/dev/loop-control", O_RDWR | O_CLOEXEC);
    int loop_ok = loop_fd >= 0 ? 1 : 0;
    int loop_err = loop_fd >= 0 ? 0 : errno;
    if (loop_fd >= 0) close(loop_fd);

    int binder_fd = open("/dev/binderfs/binder-control", O_RDONLY | O_CLOEXEC);
    int binder_ok = binder_fd >= 0 ? 1 : 0;
    int binder_err = binder_fd >= 0 ? 0 : errno;
    if (binder_fd >= 0) close(binder_fd);

    std::string filesystems = read_text("/proc/filesystems");
    int overlayfs_ok = filesystems.find("overlay") != std::string::npos ? 1 : 0;
    int erofs_ok = filesystems.find("erofs") != std::string::npos ? 1 : 0;

    int cgroup_v2 = path_exists("/sys/fs/cgroup/cgroup.controllers") ? 1 : 0;
    int cgroup_v1 = is_dir("/sys/fs/cgroup/memory") ? 1 : 0;

    NsProbeResult priv_ns = run_ns_probe(CLONE_NEWNS | CLONE_NEWPID | CLONE_NEWUTS | CLONE_NEWIPC, true);
    NsProbeResult user_ns = run_ns_probe(CLONE_NEWUSER | CLONE_NEWNS | CLONE_NEWPID, false);

    int kvm_exists = path_exists("/dev/kvm") ? 1 : 0;
    int kvm_rw = access("/dev/kvm", R_OK | W_OK) == 0 ? 1 : 0;

    std::string selinux = read_text("/sys/fs/selinux/enforce");
    int selinux_enforcing = (!selinux.empty() && selinux[0] == '1') ? 1 : 0;

    std::string avf_vm = get_prop("ro.boot.hypervisor.vm.supported");
    std::string avf_pvm = get_prop("ro.boot.hypervisor.protected_vm.supported");
    RootlessProbeResult rootless = probe_rootless_capabilities();

    std::cout
        << "uid=" << getuid() << "\n"
        << "euid=" << geteuid() << "\n"
        << "arch=" << uts.machine << "\n"
        << "kernel=" << uts.release << "\n"
        << "cpu_cores=" << sysconf(_SC_NPROCESSORS_ONLN) << "\n"
        << "total_ram_mb=" << total_ram_mb << "\n"
        << "avail_ram_mb=" << avail_ram_mb << "\n"
        << "aarch32=" << (host_supports_aarch32() ? 1 : 0) << "\n"
        << "loop_ok=" << loop_ok << "\n"
        << "loop_errno=" << loop_err << "\n"
        << "loop_prefix=" << (is_dir("/dev/block") ? "/dev/block/loop" : "/dev/loop") << "\n"
        << "binderfs_ok=" << binder_ok << "\n"
        << "binderfs_errno=" << binder_err << "\n"
        << "overlayfs_ok=" << overlayfs_ok << "\n"
        << "erofs_ok=" << erofs_ok << "\n"
        << "cgroup_v2=" << cgroup_v2 << "\n"
        << "cgroup_v1=" << cgroup_v1 << "\n"
        << "unshare_priv_ok=" << (priv_ns.unshare_ok ? 1 : 0) << "\n"
        << "unshare_priv_errno=" << priv_ns.unshare_errno << "\n"
        << "mount_priv_ok=" << (priv_ns.mount_ok ? 1 : 0) << "\n"
        << "mount_priv_errno=" << priv_ns.mount_errno << "\n"
        << "unshare_userns_ok=" << (user_ns.unshare_ok ? 1 : 0) << "\n"
        << "unshare_userns_errno=" << user_ns.unshare_errno << "\n"
        << "kvm_exists=" << kvm_exists << "\n"
        << "kvm_rw=" << kvm_rw << "\n"
        << "avf_vm=" << (avf_vm == "1" || avf_vm == "true" ? 1 : 0) << "\n"
        << "avf_pvm=" << (avf_pvm == "1" || avf_pvm == "true" ? 1 : 0) << "\n"
        << "selinux_enforcing=" << selinux_enforcing << "\n"
        << "ashmem_exists=" << (path_exists("/dev/ashmem") ? 1 : 0) << "\n"
        << "ptrace_ok=" << (rootless.ptrace_ok ? 1 : 0) << "\n"
        << "ptrace_errno=" << rootless.ptrace_errno << "\n"
        << "execmem_ok=" << (rootless.execmem_ok ? 1 : 0) << "\n"
        << "execmem_errno=" << rootless.execmem_errno << "\n"
        << "rwx_anon_ok=" << (rootless.rwx_anon_ok ? 1 : 0) << "\n";
    return 0;
}

void stop_rootless_supervisor(const std::string& instance_dir, bool force_kill) {
    const std::string run_dir = instance_dir + "/run";
    const std::string pid_file = run_dir + "/init.pid";
    std::string pid_str = read_text(pid_file);
    pid_t pid = pid_str.empty() ? -1 : static_cast<pid_t>(atoi(pid_str.c_str()));

    if (pid > 1 && kill(pid, 0) == 0) {
        if (!force_kill) {
            kill(-pid, SIGTERM);
            kill(pid, SIGTERM);
            for (int i = 0; i < 40; ++i) {
                usleep(50000);
                if (kill(pid, 0) != 0) break;
            }
        }
        if (kill(pid, 0) == 0) {
            kill(-pid, SIGKILL);
            kill(pid, SIGKILL);
            usleep(100000);
        }
    }
    unlink(pid_file.c_str());
}

int cmd_stop(const std::string& instance_dir, bool force_kill) {
    const std::string run_dir = instance_dir + "/run";
    const std::string pid_file = run_dir + "/init.pid";
    const std::string mode_str = read_text(run_dir + "/mode");
    // Unprivileged hosts (getuid() != 0) run under Android's app seccomp-BPF filter which
    // traps umount2() with SIGSYS (exit 159), so never enter container mount teardown unless uid 0.
    const bool is_rootless = (mode_str.find("rootless") != std::string::npos) || (getuid() != 0);
    std::string pid_str = read_text(pid_file);
    pid_t pid = pid_str.empty() ? -1 : static_cast<pid_t>(atoi(pid_str.c_str()));

    if (pid > 1 && kill(pid, 0) == 0) {
        if (!force_kill) {
            if (is_rootless) kill(-pid, SIGTERM);
            kill(pid, SIGTERM);
            for (int i = 0; i < 40; ++i) {
                usleep(50000);
                if (kill(pid, 0) != 0) break;
            }
        }
        if (kill(pid, 0) == 0) {
            if (is_rootless) kill(-pid, SIGKILL);
            kill(pid, SIGKILL);
            usleep(100000);
        }
    }
    unlink(pid_file.c_str());

    if (is_rootless) {
        std::cout << "stopped=1\n" << std::flush;
        return 0;
    }

    // Tear down cgroups
    std::istringstream cg_ss(read_text(run_dir + "/cgroups"));
    std::string cg_line;
    while (std::getline(cg_ss, cg_line)) {
        if (!cg_line.empty()) rmdir(cg_line.c_str());
    }
    unlink((run_dir + "/cgroups").c_str());

    // Tear down mounts in reverse order
    const std::string rootfs = instance_dir + "/rootfs";
    const char* submounts[] = {
        "/dev/graphics/fb0", "/dev/binder", "/dev/hwbinder", "/dev/vndbinder", "/dev/ashmem",
        "/dev/pts", "/dev/shm", "/dev", "/sys/fs/cgroup", "/sys", "/proc", "/tmp",
        "/data", "/vendor",
    };
    for (const char* sub : submounts) {
        umount2((rootfs + sub).c_str(), MNT_DETACH);
    }
    umount2(rootfs.c_str(), MNT_DETACH);
    umount2((instance_dir + "/mnt/vendor_ro").c_str(), MNT_DETACH);
    umount2((instance_dir + "/mnt/system_ro").c_str(), MNT_DETACH);

    // Detach any recorded loop devices
    std::istringstream loop_ss(read_text(run_dir + "/loops"));
    std::string loop_dev;
    while (std::getline(loop_ss, loop_dev)) {
        if (!loop_dev.empty()) {
            int lfd = open(loop_dev.c_str(), O_RDWR | O_CLOEXEC);
            if (lfd >= 0) {
                ioctl(lfd, LOOP_CLR_FD, 0);
                close(lfd);
            }
        }
    }
    unlink((run_dir + "/loops").c_str());

    // Remove per-instance BinderFS nodes
    std::istringstream b_ss(read_text(run_dir + "/binder_nodes"));
    std::string b_node;
    while (std::getline(b_ss, b_node)) {
        if (!b_node.empty()) unlink(b_node.c_str());
    }
    unlink((run_dir + "/binder_nodes").c_str());

    std::cout << "stopped=1\n";
    return 0;
}

int cmd_reset(const std::string& instance_dir) {
    const std::string mode_str = read_text(instance_dir + "/run/mode");
    const bool is_rootless = (mode_str.find("rootless") != std::string::npos);
    cmd_stop(instance_dir, true);
    if (is_rootless) {
        remove_recursive(instance_dir + "/rootfs");
        mkdirs(instance_dir + "/rootfs", 0755);
    }
    remove_recursive(instance_dir + "/data");
    remove_recursive(instance_dir + "/overlay");
    remove_recursive(instance_dir + "/run");
    mkdirs(instance_dir + "/data", 0771);
    mkdirs(instance_dir + "/overlay/upper", 0755);
    mkdirs(instance_dir + "/overlay/work", 0755);
    mkdirs(instance_dir + "/run", 0755);
    std::cout << "reset=1\n";
    return 0;
}

int cmd_status(const std::string& instance_dir) {
    const std::string pid_str = read_text(instance_dir + "/run/init.pid");
    std::string mode_str = read_text(instance_dir + "/run/mode");
    while (!mode_str.empty() && (mode_str.back() == '\n' || mode_str.back() == '\r')) mode_str.pop_back();
    if (mode_str.empty()) mode_str = "container";
    pid_t pid = pid_str.empty() ? -1 : static_cast<pid_t>(atoi(pid_str.c_str()));
    if (pid <= 1 || kill(pid, 0) != 0) {
        std::cout << "running=0\npid=-1\nrss_kb=0\nthreads=0\nmode=" << mode_str << "\n";
        return 0;
    }

    std::string status = read_text("/proc/" + std::to_string(pid) + "/status");
    long rss_kb = 0;
    int threads = 0;
    std::string state = "unknown";
    std::istringstream ss(status);
    std::string line;
    while (std::getline(ss, line)) {
        if (line.rfind("VmRSS:", 0) == 0) {
            sscanf(line.c_str(), "VmRSS:%ld", &rss_kb);
        } else if (line.rfind("Threads:", 0) == 0) {
            sscanf(line.c_str(), "Threads:%d", &threads);
        } else if (line.rfind("State:", 0) == 0) {
            state = line.substr(6);
        }
    }
    std::cout << "running=1\npid=" << pid << "\nrss_kb=" << rss_kb
              << "\nthreads=" << threads << "\nstate=" << state
              << "\nmode=" << mode_str << "\n";
    return 0;
}

int cmd_exec(const std::string& instance_dir, const std::string& shell_cmd) {
    const std::string pid_str = read_text(instance_dir + "/run/init.pid");
    pid_t target_pid = pid_str.empty() ? -1 : static_cast<pid_t>(atoi(pid_str.c_str()));
    if (target_pid <= 1 || kill(target_pid, 0) != 0) {
        std::cerr << "Guest instance is not running\n";
        return 2;
    }

    const std::string ns_base = "/proc/" + std::to_string(target_pid) + "/ns/";
    const char* ns_names[] = {"ipc", "uts", "pid", "mnt"};
    std::vector<int> ns_fds;
    for (const char* name : ns_names) {
        int fd = open((ns_base + name).c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            std::cerr << "open(" << ns_base << name << ") failed: " << strerror(errno) << "\n";
            for (int f : ns_fds) close(f);
            return 3;
        }
        ns_fds.push_back(fd);
    }

    for (int fd : ns_fds) {
        if (setns(fd, 0) != 0) {
            std::cerr << "setns failed: " << strerror(errno) << "\n";
            for (int f : ns_fds) close(f);
            return 4;
        }
        close(fd);
    }

    // Fork is required after setns(CLONE_NEWPID) so the child enters the guest PID namespace
    pid_t child = fork();
    if (child < 0) {
        std::cerr << "fork failed: " << strerror(errno) << "\n";
        return 5;
    }
    if (child == 0) {
        chdir("/");
        const char* shell = path_exists("/system/bin/sh") ? "/system/bin/sh" : "/bin/sh";
        const char* envp[] = {
            "PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/bin",
            "ANDROID_ROOT=/system",
            "ANDROID_DATA=/data",
            "HOME=/data/local/tmp",
            nullptr,
        };
        const char* argv[] = {shell, "-c", shell_cmd.c_str(), nullptr};
        execve(shell, const_cast<char* const*>(argv), const_cast<char* const*>(envp));
        std::cerr << "execve(" << shell << ") failed: " << strerror(errno) << "\n";
        _exit(127);
    }

    int st = 0;
    waitpid(child, &st, 0);
    return WIFEXITED(st) ? WEXITSTATUS(st) : 1;
}

struct BootArgs {
    std::string id;
    std::string dir;
    std::string system_img;
    std::string vendor_img;
    int ram_mb = 1024;
    int cpu_cores = 2;
    int storage_mb = 4096;
    bool guest_root = false;
    int width = 720;
    int height = 1280;
};

int cmd_boot(const BootArgs& args) {
    if (args.id.empty() || args.dir.empty() || args.system_img.empty()) {
        std::cerr << "boot: missing required --id, --dir, or --system\n";
        return 1;
    }
    if (!path_exists(args.system_img)) {
        std::cerr << "boot: system image does not exist: " << args.system_img << "\n";
        return 2;
    }

    // Clean any stale mounts from a prior crash
    cmd_stop(args.dir, true);

    const std::string short_id = args.id.size() > 8 ? args.id.substr(0, 8) : args.id;
    const std::string mnt_sys = args.dir + "/mnt/system_ro";
    const std::string mnt_vnd = args.dir + "/mnt/vendor_ro";
    const std::string rootfs = args.dir + "/rootfs";
    const std::string upper = args.dir + "/overlay/upper";
    const std::string work = args.dir + "/overlay/work";
    const std::string data_dir = args.dir + "/data";
    const std::string run_dir = args.dir + "/run";

    mkdirs(mnt_sys);
    mkdirs(mnt_vnd);
    mkdirs(rootfs);
    mkdirs(upper);
    mkdirs(work);
    mkdirs(data_dir, 0771);
    mkdirs(data_dir + "/local/tmp", 0777);
    mkdirs(run_dir);

    // Handle Android sparse images cleanly before loop mounting
    std::string effective_sys = args.system_img;
    if (is_sparse_image(args.system_img)) {
        std::string raw_sys = args.dir + "/system_raw.img";
        if (!path_exists(raw_sys)) {
            std::cout << "unsparsing_system=1\n";
            if (!unsparse_image(args.system_img, raw_sys)) {
                std::cerr << "boot: failed to convert sparse system image\n";
                return 3;
            }
        }
        effective_sys = raw_sys;
    }

    std::vector<std::string> loop_devs;
    std::string sys_loop;
    if (!loop_mount_image(effective_sys, mnt_sys, true, sys_loop)) {
        std::cerr << "boot: failed to loop-mount system image (requires root / CAP_SYS_ADMIN)\n";
        return 4;
    }
    loop_devs.push_back(sys_loop);

    // Configure guest-only root overlay (strictly isolated inside this container)
    setup_guest_root_overlay(upper, args.guest_root);

    // Mount OverlayFS over read-only system image so base ROM stays pristine
    std::string ovl_opts = "lowerdir=" + mnt_sys + ",upperdir=" + upper + ",workdir=" + work;
    if (mount("overlay", rootfs.c_str(), "overlay", 0, ovl_opts.c_str()) != 0) {
        std::cerr << "boot: overlayfs mount failed (" << strerror(errno) << "), falling back to bind mount\n";
        if (mount(mnt_sys.c_str(), rootfs.c_str(), nullptr, MS_BIND, nullptr) != 0) {
            std::cerr << "boot: rootfs bind-mount fallback failed: " << strerror(errno) << "\n";
            cmd_stop(args.dir, true);
            return 5;
        }
    }

    // Optional vendor image (standard on Waydroid / Android 10+ Treble images)
    if (!args.vendor_img.empty() && path_exists(args.vendor_img)) {
        std::string effective_vnd = args.vendor_img;
        if (is_sparse_image(args.vendor_img)) {
            std::string raw_vnd = args.dir + "/vendor_raw.img";
            if (!path_exists(raw_vnd)) {
                unsparse_image(args.vendor_img, raw_vnd);
            }
            if (path_exists(raw_vnd)) effective_vnd = raw_vnd;
        }
        std::string vnd_loop;
        if (loop_mount_image(effective_vnd, mnt_vnd, true, vnd_loop)) {
            loop_devs.push_back(vnd_loop);
            mkdirs(rootfs + "/vendor");
            mount(mnt_vnd.c_str(), (rootfs + "/vendor").c_str(), nullptr, MS_BIND, nullptr);
        }
    }

    {
        std::ostringstream ls;
        for (const auto& l : loop_devs) ls << l << "\n";
        write_text(run_dir + "/loops", ls.str());
    }

    // Bind writable persistent /data
    mkdirs(rootfs + "/data", 0771);
    if (mount(data_dir.c_str(), (rootfs + "/data").c_str(), nullptr, MS_BIND, nullptr) != 0) {
        std::cerr << "boot: bind-mount /data failed: " << strerror(errno) << "\n";
    }

    // Prepare virtual /dev inside rootfs
    mkdirs(rootfs + "/dev");
    mount("tmpfs", (rootfs + "/dev").c_str(), "tmpfs", MS_NOSUID, "size=65536k,mode=755");
    mkdirs(rootfs + "/dev/pts");
    mount("devpts", (rootfs + "/dev/pts").c_str(), "devpts", MS_NOEXEC | MS_NOSUID, "newinstance,ptmxmode=0666,mode=0620");
    mkdirs(rootfs + "/dev/shm");
    mount("tmpfs", (rootfs + "/dev/shm").c_str(), "tmpfs", MS_NOSUID | MS_NODEV, "size=65536k");
    mkdirs(rootfs + "/tmp");
    mount("tmpfs", (rootfs + "/tmp").c_str(), "tmpfs", MS_NOSUID | MS_NODEV, "size=32768k,mode=1777");
    mkdirs(rootfs + "/sys");
    mount("sysfs", (rootfs + "/sys").c_str(), "sysfs", MS_NODEV | MS_NOEXEC | MS_NOSUID, nullptr);

    struct DevNode { const char* name; mode_t mode; dev_t rdev; };
    const DevNode nodes[] = {
        {"null", S_IFCHR | 0666, makedev(1, 3)},
        {"zero", S_IFCHR | 0666, makedev(1, 5)},
        {"full", S_IFCHR | 0666, makedev(1, 7)},
        {"random", S_IFCHR | 0666, makedev(1, 8)},
        {"urandom", S_IFCHR | 0666, makedev(1, 9)},
        {"tty", S_IFCHR | 0666, makedev(5, 0)},
        {"console", S_IFCHR | 0600, makedev(5, 1)},
        {"ptmx", S_IFCHR | 0666, makedev(5, 2)},
    };
    for (const auto& n : nodes) {
        mknod((rootfs + "/dev/" + n.name).c_str(), n.mode, n.rdev);
    }

    // Allocate isolated per-instance BinderFS nodes (critical for Android 11-15 GKI hosts)
    std::vector<std::string> allocated_binders;
    const char* binder_targets[3][2] = {
        {"binder", "/dev/binder"},
        {"hwbinder", "/dev/hwbinder"},
        {"vndbinder", "/dev/vndbinder"},
    };
    for (const auto& pair : binder_targets) {
        std::string host_node;
        const std::string node_name = std::string("paradox-") + pair[0] + "-" + short_id;
        std::string guest_node = rootfs + pair[1];
        int fd = open(guest_node.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0666);
        if (fd >= 0) close(fd);
        if (allocate_binderfs_node(node_name, host_node)) {
            allocated_binders.push_back(host_node);
            mount(host_node.c_str(), guest_node.c_str(), nullptr, MS_BIND, nullptr);
        } else if (path_exists(pair[1])) {
            mount(pair[1], guest_node.c_str(), nullptr, MS_BIND, nullptr);
        }
    }
    if (!allocated_binders.empty()) {
        std::ostringstream bs;
        for (const auto& b : allocated_binders) bs << b << "\n";
        write_text(run_dir + "/binder_nodes", bs.str());
    }

    if (path_exists("/dev/ashmem")) {
        std::string guest_ashmem = rootfs + "/dev/ashmem";
        int afd = open(guest_ashmem.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0666);
        if (afd >= 0) close(afd);
        mount("/dev/ashmem", guest_ashmem.c_str(), nullptr, MS_BIND, nullptr);
    }

    // Create shared-memory virtual framebuffer for ANativeWindow host bridge
    const std::string fb_host = run_dir + "/fb0";
    if (create_virtual_framebuffer(fb_host, args.width, args.height)) {
        mkdirs(rootfs + "/dev/graphics");
        std::string fb_guest = rootfs + "/dev/graphics/fb0";
        int ffd = open(fb_guest.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0666);
        if (ffd >= 0) close(ffd);
        mount(fb_host.c_str(), fb_guest.c_str(), nullptr, MS_BIND, nullptr);
    }

    // Locate Android init (supports both legacy /init and Android 10-15 System-As-Root /system/bin/init)
    std::string init_rel;
    if (path_exists(rootfs + "/init")) {
        init_rel = "/init";
    } else if (path_exists(rootfs + "/system/bin/init")) {
        init_rel = "/system/bin/init";
    } else {
        std::cerr << "boot: no Android /init or /system/bin/init found in image\n";
        cmd_stop(args.dir, true);
        return 6;
    }

    // Pipe to receive the true guest PID-1's host-side PID from the double-fork
    int pid_pipe[2];
    if (pipe(pid_pipe) != 0) {
        cmd_stop(args.dir, true);
        return 7;
    }

    const std::string log_path = run_dir + "/boot.log";
    pid_t outer = fork();
    if (outer < 0) {
        close(pid_pipe[0]);
        close(pid_pipe[1]);
        cmd_stop(args.dir, true);
        return 8;
    }

    if (outer == 0) {
        close(pid_pipe[0]);
        setsid();

        struct rlimit rl{20, 20};
        setrlimit(RLIMIT_NICE, &rl);

        if (unshare(CLONE_NEWPID | CLONE_NEWNS | CLONE_NEWUTS | CLONE_NEWIPC) != 0) {
            pid_t err_pid = -errno;
            ssize_t w = write(pid_pipe[1], &err_pid, sizeof(err_pid));
            (void)w;
            close(pid_pipe[1]);
            _exit(1);
        }

        // Second fork: THIS child becomes true PID 1 inside the new PID namespace!
        pid_t guest_init = fork();
        if (guest_init < 0) {
            pid_t err_pid = -errno;
            ssize_t w = write(pid_pipe[1], &err_pid, sizeof(err_pid));
            (void)w;
            close(pid_pipe[1]);
            _exit(1);
        }
        if (guest_init > 0) {
            // Outer helper sends guest_init's host PID back to parent and exits cleanly
            ssize_t w = write(pid_pipe[1], &guest_init, sizeof(guest_init));
            (void)w;
            close(pid_pipe[1]);
            _exit(0);
        }

        close(pid_pipe[1]);

        const std::string hostname = "paradox-" + short_id;
        sethostname(hostname.c_str(), hostname.size());
        mount("none", "/", nullptr, MS_REC | MS_PRIVATE, nullptr);

        // Mount isolated /proc INSIDE the new PID namespace so PID 1 is guest init
        mkdirs(rootfs + "/proc");
        mount("proc", (rootfs + "/proc").c_str(), "proc", MS_NODEV | MS_NOEXEC | MS_NOSUID, nullptr);

        // Redirect guest init stdout/stderr to boot.log before switching root
        int log_fd = open(log_path.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (log_fd >= 0) {
            dup2(log_fd, STDOUT_FILENO);
            dup2(log_fd, STDERR_FILENO);
            if (log_fd > 2) close(log_fd);
        }

        const std::string put_old = rootfs + "/.paradox_oldroot";
        mkdirs(put_old);
        if (do_pivot_root(rootfs.c_str(), put_old.c_str()) == 0) {
            chdir("/");
            umount2("/.paradox_oldroot", MNT_DETACH);
            rmdir("/.paradox_oldroot");
        } else {
            if (chroot(rootfs.c_str()) != 0) {
                fprintf(stderr, "paradox_vmd: chroot failed: %s\n", strerror(errno));
                _exit(1);
            }
            chdir("/");
        }

        const char* envp[] = {
            "PATH=/system/bin:/system/xbin:/vendor/bin",
            "ANDROID_ROOT=/system",
            "ANDROID_DATA=/data",
            nullptr,
        };
        const char* argv[] = {
            init_rel.c_str(),
            "androidboot.selinux=permissive",
            "androidboot.hardware=waydroid",
            nullptr,
        };
        execve(init_rel.c_str(), const_cast<char* const*>(argv), const_cast<char* const*>(envp));
        fprintf(stderr, "paradox_vmd: execve(%s) failed: %s\n", init_rel.c_str(), strerror(errno));
        _exit(127);
    }

    close(pid_pipe[1]);
    pid_t guest_host_pid = 0;
    ssize_t rn = read(pid_pipe[0], &guest_host_pid, sizeof(guest_host_pid));
    close(pid_pipe[0]);
    waitpid(outer, nullptr, 0);

    if (rn != static_cast<ssize_t>(sizeof(guest_host_pid)) || guest_host_pid <= 0) {
        int err = guest_host_pid < 0 ? -guest_host_pid : EPERM;
        std::cerr << "boot: unshare/fork failed: " << strerror(err) << " (errno=" << err << ")\n";
        cmd_stop(args.dir, true);
        return 9;
    }

    write_text(run_dir + "/init.pid", std::to_string(guest_host_pid));
    write_text(run_dir + "/mode", "container\n");
    bool cg_ok = apply_cgroups(short_id, guest_host_pid, args.ram_mb, args.cpu_cores, run_dir);

    // Wait briefly (300ms) to verify guest init didn't immediately crash on execve
    usleep(300000);
    bool alive = kill(guest_host_pid, 0) == 0;

    std::cout << "booted=" << (alive ? 1 : 0) << "\n"
              << "pid=" << guest_host_pid << "\n"
              << "init_path=" << init_rel << "\n"
              << "binderfs_nodes=" << allocated_binders.size() << "\n"
              << "cgroups_applied=" << (cg_ok ? 1 : 0) << "\n"
              << "guest_root=" << (args.guest_root ? 1 : 0) << "\n";
    return alive ? 0 : 10;
}

// ============================================================================
// Rootless Userspace Runtime (ptrace syscall virtualization + libparadox_loader.so)
// Enables genuine Linux rootfs execution with optional virtual guest uid=0 on
// unrooted Android 10-15 ARM64/x86_64 devices without unshare/mount/loop/KVM.
// ============================================================================

#if defined(__aarch64__) || defined(__x86_64__)

constexpr uint64_t kParadoxHandshakePrctl = 0x50524458ULL;

#if defined(__aarch64__)
using PtRegs = struct user_pt_regs;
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
#elif defined(__x86_64__)
using PtRegs = struct user_regs_struct;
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
    uint8_t* dst = static_cast<uint8_t*>(out);
    size_t i = 0;
    while (i < len) {
        uint64_t aligned = (addr + i) & ~7ULL;
        size_t off = static_cast<size_t>((addr + i) - aligned);
        errno = 0;
        long word = ptrace(PTRACE_PEEKDATA, pid, reinterpret_cast<void*>(aligned), nullptr);
        if (word == -1 && errno != 0) return false;
        size_t chunk = std::min(sizeof(long) - off, len - i);
        memcpy(dst + i, reinterpret_cast<const uint8_t*>(&word) + off, chunk);
        i += chunk;
    }
    return true;
}

bool pt_write_mem(pid_t pid, uint64_t addr, const void* data, size_t len) {
    // Use /proc/<pid>/mem (openat + pwrite64, 100% Android seccomp allowlisted) for bulk writes,
    // avoiding process_vm_writev in case an OEM seccomp/SELinux policy restricts it.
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
    size_t i = 0;
    while (i < len) {
        uint64_t aligned = (addr + i) & ~7ULL;
        size_t off = static_cast<size_t>((addr + i) - aligned);
        size_t chunk = std::min(sizeof(long) - off, len - i);
        long word = 0;
        if (off != 0 || chunk != sizeof(long)) {
            errno = 0;
            word = ptrace(PTRACE_PEEKDATA, pid, reinterpret_cast<void*>(aligned), nullptr);
            if (word == -1 && errno != 0) return false;
        }
        memcpy(reinterpret_cast<uint8_t*>(&word) + off, src + i, chunk);
        if (ptrace(PTRACE_POKEDATA, pid, reinterpret_cast<void*>(aligned), reinterpret_cast<void*>(word)) != 0) {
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
        long word = ptrace(PTRACE_PEEKDATA, pid, reinterpret_cast<void*>(addr + i), nullptr);
        if (word == -1 && errno != 0) break;
        const char* p = reinterpret_cast<const char*>(&word);
        for (size_t j = 0; j < sizeof(long); ++j) {
            if (p[j] == '\0') return out;
            out.push_back(p[j]);
        }
    }
    return out;
}

bool str_starts_with(const std::string& s, const std::string& p) {
    return s.size() >= p.size() && s.compare(0, p.size(), p) == 0;
}

bool is_virtual_host_fs(const std::string& p) {
    return p == "/proc" || str_starts_with(p, "/proc/") ||
           p == "/dev" || str_starts_with(p, "/dev/") ||
           p == "/sys" || str_starts_with(p, "/sys/");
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

bool rootless_should_passthrough(const std::string& p, const std::string& rootfs, const std::string& loader_path) {
    if (p.empty() || p[0] != '/') return true;
    if (p == loader_path) return true;
    if (str_starts_with(p, rootfs)) return true;
    if (is_virtual_host_fs(p)) return true;
    return false;
}

std::string resolve_in_rootfs(const std::string& rootfs, const std::string& guest_path, bool follow_final_symlink) {
    std::string cur = normalize_guest_path(guest_path);
    for (int depth = 0; depth < 16; ++depth) {
        if (is_virtual_host_fs(cur)) return cur;

        // Split components and resolve intermediate directory symlinks inside rootfs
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
            return rootfs + cur;
        }
    }
    return is_virtual_host_fs(cur) ? cur : (rootfs + cur);
}

// Syscalls missing from Android 8-15 app seccomp-BPF allowlists that musl/glibc/Go/Rust
// try opportunistically and cleanly fall back from when returning -ENOSYS.
// Explicit numeric literals ensure NDK API 26 headers still catch Linux 5.x/6.x syscalls.
bool is_android_seccomp_enosys_syscall(uint64_t nr) {
    // Unified Linux >= 4.18 syscall numbers (identical on ARM64 & x86_64)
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
           nr == 283 /* membarrier */ ||
           nr == 291 /* statx */ ||
           nr == 293 /* rseq */;
#elif defined(__x86_64__)
    return nr == 273 /* set_robust_list */ ||
           nr == 274 /* get_robust_list */ ||
           nr == 324 /* membarrier */ ||
           nr == 332 /* statx */ ||
           nr == 334 /* rseq */;
#else
    (void)nr;
    return false;
#endif
}

// Credential/ownership syscalls blocked by Android SECCOMP_BLOCKLIST_APP.TXT
bool is_android_seccomp_cred_syscall(uint64_t nr) {
    return nr == __NR_setuid || nr == __NR_setgid ||
           nr == __NR_setreuid || nr == __NR_setregid ||
           nr == __NR_setresuid || nr == __NR_setresgid ||
           nr == __NR_setgroups ||
           nr == __NR_fchownat || nr == __NR_fchown
#ifdef __NR_chown
           || nr == __NR_chown
#endif
#ifdef __NR_lchown
           || nr == __NR_lchown
#endif
        ;
}

// Privileged kernel/mount syscalls blocked by Android SECCOMP_BLOCKLIST_APP.TXT -> return -EPERM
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

struct RootlessTracee {
    bool guest_active = false;
    bool waiting_for_parent = false;
    uint64_t scratch_base = 0;
    uint64_t scratch_size = 0;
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
};

int run_rootless_ptrace(
    const std::string& rootfs,
    const std::string& loader_path,
    bool guest_root,
    const std::string& shell_cmd
) {
    if (!path_exists(loader_path)) {
        std::cerr << "rootless: loader binary not found at " << loader_path << "\n" << std::flush;
        return 126;
    }
    std::string init_elf = resolve_in_rootfs(rootfs, "/bin/sh", true);
    if (!path_exists(init_elf)) {
        init_elf = resolve_in_rootfs(rootfs, "/bin/busybox", true);
    }
    if (!path_exists(init_elf)) {
        std::cerr << "rootless: neither /bin/sh nor /bin/busybox exists in " << rootfs << "\n" << std::flush;
        return 127;
    }

    std::string init_guest_exe = "/bin/sh";
    if (str_starts_with(init_elf, rootfs) && init_elf.size() > rootfs.size()) {
        init_guest_exe = init_elf.substr(rootfs.size());
    }

    pid_t child = fork();
    if (child < 0) {
        std::cerr << "rootless: fork failed: " << strerror(errno) << "\n" << std::flush;
        return 1;
    }
    if (child == 0) {
        if (chdir(rootfs.c_str()) != 0) _exit(126);
        if (ptrace(PTRACE_TRACEME, 0, nullptr, nullptr) != 0) _exit(126);
        raise(SIGSTOP);
        const char* envp[] = {
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "HOME=/root",
            "PWD=/",
            "TERM=xterm-256color",
            guest_root ? "USER=root" : "USER=paradox",
            nullptr,
        };
        const char* argv[] = {
            loader_path.c_str(),
            rootfs.c_str(),
            init_elf.c_str(),
            guest_root ? "1" : "0",
            "/bin/sh",
            "-c",
            shell_cmd.c_str(),
            nullptr,
        };
        execve(loader_path.c_str(), const_cast<char* const*>(argv), const_cast<char* const*>(envp));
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
    tracees[child] = RootlessTracee{};
    tracees[child].guest_exe_path = init_guest_exe;
    int final_exit = 0;

    while (!tracees.empty()) {
        pid_t tid = waitpid(-1, &status, __WALL);
        if (tid < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (WIFEXITED(status) || WIFSIGNALED(status)) {
            if (tid == child) {
                final_exit = WIFEXITED(status) ? WEXITSTATUS(status) : (128 + WTERMSIG(status));
            }
            tracees.erase(tid);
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
                t.fix_getcwd = false;
                t.fix_readlink_exe = false;
                t.emulate_mmap = false;

                uint64_t nr = t.sysno;

                // Helper: cancel a syscall safely under Android seccomp-BPF by rewriting sysno to
                // __NR_getpid (always allowlisted on every Android ABI/version, unlike -1 which
                // triggers SECCOMP_RET_TRAP -> SIGSYS on Android 8-15).
                auto cancel_with_getpid = [&]() {
                    pt_set_sysno(tid, regs, __NR_getpid);
                    pt_set_regs(tid, regs);
                };

                // Loader PRDX handshake: host linker bootstrap complete, enable guest virtualization
                if (nr == __NR_prctl && pt_get_arg(regs, 0) == kParadoxHandshakePrctl) {
                    t.scratch_base = pt_get_arg(regs, 1);
                    t.scratch_size = pt_get_arg(regs, 2);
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

                // Intercept syscalls blocked/missing in Android's app seccomp-BPF BEFORE seccomp runs
                if (is_android_seccomp_enosys_syscall(nr)) {
                    cancel_with_getpid();
                    t.fake_enosys = true;
                    ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
                    continue;
                }
                if (is_android_seccomp_cred_syscall(nr)) {
                    cancel_with_getpid();
                    if (guest_root) {
                        t.fake_zero = true;
                    } else {
                        t.fake_eperm = true;
                    }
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
                // Android x86_64 app seccomp blocks fork(2); rewrite to clone(SIGCHLD, 0, 0, 0, 0)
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

                uint64_t scratch = t.scratch_base;
                auto alloc_scratch = [&](size_t bytes) -> uint64_t {
                    uint64_t aligned = (scratch + 15ULL) & ~15ULL;
                    if (aligned + bytes > t.scratch_base + t.scratch_size) return 0;
                    scratch = aligned + bytes;
                    return aligned;
                };

                auto resolve_guest_at = [&](int dirfd, const std::string& p, bool follow_symlink, bool& need_at_fdcwd) -> std::string {
                    need_at_fdcwd = false;
                    if (p.empty()) return {};
                    if (p[0] == '/') {
                        if (rootless_should_passthrough(p, rootfs, loader_path)) return {};
                        return resolve_in_rootfs(rootfs, p, follow_symlink);
                    }
                    // Relative path: resolve against tracee's cwd or dirfd when inside rootfs so
                    // symlinks with absolute targets (e.g. ./id -> /bin/busybox) stay inside rootfs.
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
                    std::string resolved = resolve_in_rootfs(rootfs, full_guest, follow_symlink);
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

                if (nr == __NR_newfstatat) {
                    // On ARM64, stat() lowers to newfstatat(dirfd, path, st, 0) while lstat() passes
                    // AT_SYMLINK_NOFOLLOW. Follow symlinks inside rootfs whenever AT_SYMLINK_NOFOLLOW
                    // is clear so Alpine applets (/bin/grep -> /bin/busybox, /usr/bin/id -> /bin/busybox)
                    // resolve inside rootfs instead of escaping to host /.
                    uint64_t flags = pt_get_arg(regs, 3);
                    bool follow = ((flags & static_cast<uint64_t>(AT_SYMLINK_NOFOLLOW)) == 0);
                    rewrite_at_arg(0, 1, follow);
                } else if (nr == __NR_openat) {
                    uint64_t flags = pt_get_arg(regs, 2);
                    bool nofollow = (flags & static_cast<uint64_t>(O_NOFOLLOW)) != 0;
                    bool creat_excl = (flags & static_cast<uint64_t>(O_CREAT | O_EXCL)) == static_cast<uint64_t>(O_CREAT | O_EXCL);
                    rewrite_at_arg(0, 1, !nofollow && !creat_excl);
                } else if (nr == __NR_faccessat || nr == __NR_fchmodat) {
                    rewrite_at_arg(0, 1, true);
                } else if (nr == __NR_utimensat) {
                    uint64_t flags = pt_get_arg(regs, 3);
                    bool follow = ((flags & static_cast<uint64_t>(AT_SYMLINK_NOFOLLOW)) == 0);
                    rewrite_at_arg(0, 1, follow);
                } else if (nr == __NR_mkdirat || nr == __NR_unlinkat || nr == __NR_mknodat) {
                    rewrite_at_arg(0, 1, false);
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
                } else if (nr == __NR_mmap) {
                    uint64_t len = pt_get_arg(regs, 1);
                    uint64_t prot = pt_get_arg(regs, 2);
                    uint64_t flags = pt_get_arg(regs, 3);
                    int fd = static_cast<int>(static_cast<int64_t>(pt_get_arg(regs, 4)));
                    uint64_t off = pt_get_arg(regs, 5);
                    // Emulate file-backed PROT_EXEC mmap via anonymous RWX mmap + /proc/tid/fd copy
                    // so shared libraries (e.g. libapk/libcrypto) obey Android 10-15 W^X app_data_file rules.
                    if (fd >= 0 && (prot & PROT_EXEC) != 0 && (flags & MAP_ANONYMOUS) == 0 &&
                        len > 0 && len <= 64ULL * 1024 * 1024) {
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
#ifdef __NR_linkat
                } else if (nr == __NR_linkat) {
                    bool old_follow = ((pt_get_arg(regs, 4) & static_cast<uint64_t>(AT_SYMLINK_FOLLOW)) != 0);
                    rewrite_at_arg(0, 1, old_follow);
                    rewrite_at_arg(2, 3, false);
#endif
#ifdef __NR_symlinkat
                } else if (nr == __NR_symlinkat) {
                    rewrite_at_arg(1, 2, false);
#endif
#ifdef __NR_open
                } else if (nr == __NR_open || nr == __NR_stat || nr == __NR_lstat ||
                           nr == __NR_access || nr == __NR_mkdir || nr == __NR_unlink) {
                    rewrite_at_arg(-1, 0, nr != __NR_lstat && nr != __NR_unlink);
#endif
                } else if (nr == __NR_execve) {
                    std::string p = pt_read_cstr(tid, pt_get_arg(regs, 0));
                    if (p == "/proc/self/exe") {
                        p = t.guest_exe_path;
                    }
                    if (p != loader_path && !p.empty()) {
                        bool unused_fdcwd = false;
                        std::string host_target = resolve_guest_at(AT_FDCWD, p, true, unused_fdcwd);
                        if (host_target.empty()) {
                            host_target = p;
                        }

                        std::vector<std::string> orig_argv;
                        uint64_t argv_ptr = pt_get_arg(regs, 1);
                        for (int i = 0; i < 128 && argv_ptr != 0; ++i) {
                            uint64_t a = 0;
                            if (!pt_read_mem(tid, argv_ptr + i * 8ULL, &a, 8) || a == 0) break;
                            orig_argv.push_back(pt_read_cstr(tid, a));
                        }
                        if (orig_argv.empty()) orig_argv.push_back(p);

                        // Handle #! shebang scripts inside rootfs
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
                                    host_target = resolve_in_rootfs(rootfs, interp, true);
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
                        uint64_t argv_arr = alloc_scratch((ptrs.size() + 1) * 8ULL);
                        if (argv_arr != 0 && !ptrs.empty()) {
                            for (size_t i = 0; i < ptrs.size(); ++i) {
                                pt_write_mem(tid, argv_arr + i * 8ULL, &ptrs[i], 8);
                            }
                            uint64_t zero = 0;
                            pt_write_mem(tid, argv_arr + ptrs.size() * 8ULL, &zero, 8);
                            pt_set_arg(regs, 0, ptrs[0]);
                            pt_set_arg(regs, 1, argv_arr);
                            pt_set_regs(tid, regs);
                        }
                    }
                } else if (guest_root && (
                    nr == __NR_getuid || nr == __NR_geteuid || nr == __NR_getgid || nr == __NR_getegid)) {
                    t.fake_uid = true;
                } else if (guest_root && (nr == __NR_getresuid || nr == __NR_getresgid)) {
                    t.fake_resuid = true;
                    t.resuid_ptrs[0] = pt_get_arg(regs, 0);
                    t.resuid_ptrs[1] = pt_get_arg(regs, 1);
                    t.resuid_ptrs[2] = pt_get_arg(regs, 2);
                }

                if (t.restore_regs) {
                    pt_set_regs(tid, regs);
                }
            } else {
                t.in_syscall = false;
                bool dirty = false;
                if (t.restore_regs) {
                    uint64_t ret = pt_get_ret(regs);
                    regs = t.saved_regs;
                    pt_set_ret(regs, ret);
                    dirty = true;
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
                    auto& child_state = tracees[np];
                    child_state.guest_active = tracees[tid].guest_active;
                    child_state.scratch_base = tracees[tid].scratch_base;
                    child_state.scratch_size = tracees[tid].scratch_size;
                    child_state.guest_exe_path = tracees[tid].guest_exe_path;
                    if (child_state.waiting_for_parent) {
                        child_state.waiting_for_parent = false;
                        ptrace(PTRACE_SYSCALL, np, nullptr, nullptr);
                    }
                }
            } else if (evt == PTRACE_EVENT_EXEC) {
                auto& t = tracees[tid];
                t.guest_active = false;
                t.scratch_base = 0;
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
                t.fix_getcwd = false;
                t.fix_readlink_exe = false;
                t.emulate_mmap = false;
            }
            ptrace(PTRACE_SYSCALL, tid, nullptr, nullptr);
        } else if (sig == SIGSYS) {
            // Catch-all Android seccomp-BPF SECCOMP_RET_TRAP safety net:
            // translate any unforeseen seccomp trap into clean -ENOSYS so guest tools fall back
            // gracefully instead of dying with SIGSYS (exit 159).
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
                        t.fix_getcwd = false;
                        t.fix_readlink_exe = false;
                        t.emulate_mmap = false;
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

#else

int run_rootless_ptrace(const std::string&, const std::string&, bool, const std::string&) {
    std::cerr << "rootless: 64-bit CPU (ARM64 or x86_64) required for userspace ELF64 virtualization\n";
    return 126;
}

#endif

int cmd_exec_rootless(
    const std::string& instance_dir,
    const std::string& loader_path,
    bool guest_root,
    const std::string& shell_cmd
) {
    const std::string rootfs = instance_dir + "/rootfs";
    if (!is_dir(rootfs)) {
        std::cerr << "exec-rootless: rootfs not extracted at " << rootfs << "\n";
        return 2;
    }
    return run_rootless_ptrace(rootfs, loader_path, guest_root, shell_cmd);
}

int cmd_boot_rootless(
    const std::string& instance_id,
    const std::string& instance_dir,
    const std::string& loader_path,
    bool guest_root
) {
    const std::string rootfs = instance_dir + "/rootfs";
    const std::string run_dir = instance_dir + "/run";
    mkdirs(run_dir);

    if (!is_dir(rootfs)) {
        std::cerr << "boot-rootless: rootfs directory missing at " << rootfs << "\n";
        return 2;
    }
    if (!path_exists(loader_path)) {
        std::cerr << "boot-rootless: libparadox_loader.so missing at " << loader_path << "\n";
        return 3;
    }

    // Stop any existing rootless supervisor cleanly before starting fresh (never calls umount2)
    stop_rootless_supervisor(instance_dir, true);

    // Ensure guest /tmp, /root, and DNS resolver (/etc/resolv.conf) are ready for apk/networking
    mkdirs(rootfs + "/tmp", 0777);
    mkdirs(rootfs + "/root", 0755);
    mkdirs(rootfs + "/etc", 0755);
    const std::string resolv_path = rootfs + "/etc/resolv.conf";
    if (read_text(resolv_path).empty()) {
        write_text(resolv_path, "nameserver 1.1.1.1\nnameserver 8.8.8.8\n");
    }

    // Synchronous preflight inside the real guest rootfs to verify execution + read OS identity
    const std::string log_path = run_dir + "/boot.log";
    int pipefd[2];
    if (pipe(pipefd) != 0) return 4;
    pid_t check_pid = fork();
    if (check_pid == 0) {
        close(pipefd[0]);
        dup2(pipefd[1], STDOUT_FILENO);
        dup2(pipefd[1], STDERR_FILENO);
        close(pipefd[1]);
        int rc = run_rootless_ptrace(
            rootfs,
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
        return 5;
    }

    std::ostringstream boot_log;
    boot_log << "[paradox-vmd] Rootless userspace guest booted (id=" << instance_id
             << ", host_uid=" << getuid()
             << ", guest_root=" << (guest_root ? "ON" : "OFF") << ")\n"
             << "[paradox-vmd] Runtime: ptrace syscall virtualization + W^X-safe libparadox_loader.so\n"
             << preflight_out;
    write_text(log_path, boot_log.str());

    // Double-fork a detached session leader so the rootless guest supervisor stays genuinely alive
    int pid_pipe[2];
    if (pipe(pid_pipe) != 0) return 6;
    pid_t outer = fork();
    if (outer < 0) {
        close(pid_pipe[0]);
        close(pid_pipe[1]);
        return 7;
    }
    if (outer == 0) {
        close(pid_pipe[0]);
        pid_t sup = fork();
        if (sup < 0) {
            pid_t err = -errno;
            ssize_t w = write(pid_pipe[1], &err, sizeof(err));
            (void)w;
            close(pid_pipe[1]);
            _exit(1);
        }
        if (sup > 0) {
            ssize_t w = write(pid_pipe[1], &sup, sizeof(sup));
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
        int rc = run_rootless_ptrace(rootfs, loader_path, guest_root, "while true; do sleep 30; done");
        _exit(rc);
    }

    close(pid_pipe[1]);
    pid_t sup_pid = 0;
    ssize_t pr = read(pid_pipe[0], &sup_pid, sizeof(sup_pid));
    close(pid_pipe[0]);
    waitpid(outer, nullptr, 0);

    if (pr != static_cast<ssize_t>(sizeof(sup_pid)) || sup_pid <= 0) {
        std::cerr << "boot-rootless: failed to spawn detached supervisor\n";
        return 8;
    }

    write_text(run_dir + "/init.pid", std::to_string(sup_pid));
    write_text(run_dir + "/mode", "rootless_ptrace\n");

    usleep(150000);
    bool alive = (kill(sup_pid, 0) == 0);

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
              << "mode=rootless_ptrace\n"
              << "guest_root=" << (guest_root ? 1 : 0) << "\n"
              << "guest_os=" << guest_os << "\n"
              << std::flush;
    return alive ? 0 : 9;
}

} // namespace

int main(int argc, char** argv) {
    install_host_sigsys_handler();
    if (argc < 2) {
        std::cerr << "Usage: paradox_vmd <probe|boot|boot-rootless|status|stop|reset|exec|exec-rootless|unsparse> [options]\n";
        return 1;
    }

    std::string cmd = argv[1];
    if (cmd == "probe") {
        return cmd_probe();
    }

    if (cmd == "unsparse" && argc >= 4) {
        return unsparse_image(argv[2], argv[3]) ? 0 : 1;
    }

    std::string dir;
    std::string exec_cmd;
    std::string loader_path;
    bool force = false;
    BootArgs boot_args;

    for (int i = 2; i < argc; ++i) {
        std::string a = argv[i];
        auto next = [&]() -> std::string {
            return (i + 1 < argc) ? std::string(argv[++i]) : std::string();
        };
        if (a == "--dir") {
            dir = next();
            boot_args.dir = dir;
        } else if (a == "--id") {
            boot_args.id = next();
        } else if (a == "--system") {
            boot_args.system_img = next();
        } else if (a == "--vendor") {
            boot_args.vendor_img = next();
        } else if (a == "--loader") {
            loader_path = next();
        } else if (a == "--ram") {
            boot_args.ram_mb = atoi(next().c_str());
        } else if (a == "--cpu") {
            boot_args.cpu_cores = atoi(next().c_str());
        } else if (a == "--storage") {
            boot_args.storage_mb = atoi(next().c_str());
        } else if (a == "--guest-root") {
            boot_args.guest_root = (next() == "1");
        } else if (a == "--width") {
            boot_args.width = atoi(next().c_str());
        } else if (a == "--height") {
            boot_args.height = atoi(next().c_str());
        } else if (a == "--cmd") {
            exec_cmd = next();
        } else if (a == "--force") {
            force = true;
        }
    }

    if (cmd == "boot") return cmd_boot(boot_args);
    if (cmd == "boot-rootless") return cmd_boot_rootless(boot_args.id, dir, loader_path, boot_args.guest_root);
    if (cmd == "status") return cmd_status(dir);
    if (cmd == "stop") return cmd_stop(dir, force);
    if (cmd == "reset") return cmd_reset(dir);
    if (cmd == "exec") return cmd_exec(dir, exec_cmd);
    if (cmd == "exec-rootless") return cmd_exec_rootless(dir, loader_path, boot_args.guest_root, exec_cmd);

    std::cerr << "Unknown command: " << cmd << "\n";
    return 1;
}
