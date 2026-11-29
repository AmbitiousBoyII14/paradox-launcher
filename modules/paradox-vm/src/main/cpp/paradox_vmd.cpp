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
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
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
#include <sys/mount.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysinfo.h>
#include <sys/sysmacros.h>
#include <sys/system_properties.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <unistd.h>
#include <vector>

namespace {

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
    char buf[PROP_VALUE_MAX] = {};
    __system_property_get(name, buf);
    return std::string(buf);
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
        << "ashmem_exists=" << (path_exists("/dev/ashmem") ? 1 : 0) << "\n";
    return 0;
}

int cmd_stop(const std::string& instance_dir, bool force_kill) {
    const std::string run_dir = instance_dir + "/run";
    const std::string pid_file = run_dir + "/init.pid";
    std::string pid_str = read_text(pid_file);
    pid_t pid = pid_str.empty() ? -1 : static_cast<pid_t>(atoi(pid_str.c_str()));

    if (pid > 1 && kill(pid, 0) == 0) {
        if (!force_kill) {
            kill(pid, SIGTERM);
            for (int i = 0; i < 40; ++i) {
                usleep(100000);
                if (kill(pid, 0) != 0) break;
            }
        }
        if (kill(pid, 0) == 0) {
            kill(pid, SIGKILL);
            usleep(150000);
        }
    }
    unlink(pid_file.c_str());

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
    cmd_stop(instance_dir, true);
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
    pid_t pid = pid_str.empty() ? -1 : static_cast<pid_t>(atoi(pid_str.c_str()));
    if (pid <= 1 || kill(pid, 0) != 0) {
        std::cout << "running=0\npid=-1\nrss_kb=0\nthreads=0\n";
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
              << "\nthreads=" << threads << "\nstate=" << state << "\n";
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

} // namespace

int main(int argc, char** argv) {
    if (argc < 2) {
        std::cerr << "Usage: paradox_vmd <probe|boot|status|stop|reset|exec|unsparse> [options]\n";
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
    if (cmd == "status") return cmd_status(dir);
    if (cmd == "stop") return cmd_stop(dir, force);
    if (cmd == "reset") return cmd_reset(dir);
    if (cmd == "exec") return cmd_exec(dir, exec_cmd);

    std::cerr << "Unknown command: " << cmd << "\n";
    return 1;
}
