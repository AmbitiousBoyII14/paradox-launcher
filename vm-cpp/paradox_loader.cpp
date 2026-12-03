/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * paradox_loader — Clean-room W^X-safe anonymous ELF64 loader packaged as
 * libparadox_loader.so inside jniLibs/<abi>/ for Android 10-15 execution.
 * Loads both static/freestanding ELF64 binaries and dynamically linked
 * PT_INTERP binaries (musl, Bionic) into anonymous memory and hands control
 * to the guest entrypoint after signaling the ptrace supervisor via PRDX prctl.
 */

#include <alloca.h>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <elf.h>
#include <fcntl.h>
#include <string>
#include <sys/auxv.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>
#include <utility>
#include <vector>

#ifndef MAP_FIXED_NOREPLACE
#define MAP_FIXED_NOREPLACE 0x100000
#endif

#if defined(__aarch64__) || defined(__x86_64__) || defined(__arm__)

namespace {

#if defined(__arm__)
using PxElfEhdr = Elf32_Ehdr;
using PxElfPhdr = Elf32_Phdr;
constexpr unsigned char kPxElfClass = ELFCLASS32;
#else
using PxElfEhdr = Elf64_Ehdr;
using PxElfPhdr = Elf64_Phdr;
constexpr unsigned char kPxElfClass = ELFCLASS64;
#endif

constexpr int kParadoxHandshakePrctl = 0x50524458; // 'PRDX'

size_t page_size() {
    static size_t ps = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    return ps ? ps : 4096;
}

uintptr_t page_down(uintptr_t v) { return v & ~(page_size() - 1); }
uintptr_t page_up(uintptr_t v) { return (v + page_size() - 1) & ~(page_size() - 1); }

// Exact AOSP Bionic algorithm (libc/bionic/pthread_internal.cpp):
// Read field 28 (startstack = kernel mm->start_stack) from /proc/self/stat.
uintptr_t get_main_stack_startstack() {
    int fd = open("/proc/self/stat", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    char buf[4096];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return 0;
    buf[n] = '\0';
    char* rp = strrchr(buf, ')');
    if (!rp) return 0;
    char* p = rp + 1;
    int field = 3;
    while (*p) {
        while (*p == ' ') ++p;
        if (!*p) break;
        if (field == 28) {
            return static_cast<uintptr_t>(strtoull(p, nullptr, 10));
        }
        while (*p && *p != ' ') ++p;
        ++field;
    }
    return 0;
}

bool find_vma_containing(uintptr_t addr, uintptr_t& lo, uintptr_t& hi) {
    if (addr == 0) return false;
    FILE* fp = fopen("/proc/self/maps", "r");
    if (!fp) return false;
    char line[512];
    bool found = false;
    while (fgets(line, sizeof(line), fp)) {
        unsigned long long a = 0, b = 0;
        if (sscanf(line, "%llx-%llx", &a, &b) == 2) {
            if (addr >= static_cast<uintptr_t>(a) && addr < static_cast<uintptr_t>(b)) {
                lo = static_cast<uintptr_t>(a);
                hi = static_cast<uintptr_t>(b);
                found = true;
                break;
            }
        }
    }
    fclose(fp);
    return found;
}

// Grow the real kernel [stack] VMA downward with hardware SP genuinely below every
// faulted page so VM_GROWSDOWN expands cleanly across all Linux ARM64/x86_64 kernels.
__attribute__((noinline))
void grow_real_stack(size_t bytes) {
    const size_t ps = page_size();
    volatile uint8_t* p = static_cast<volatile uint8_t*>(alloca(bytes));
    for (size_t off = 0; off < bytes; off += ps) {
        p[off] = 0;
    }
    if (bytes > 0) p[bytes - 1] = 0;
}

struct LoadedElf {
    uintptr_t base = 0;
    uintptr_t entry = 0;
    uintptr_t phdr_addr = 0;
    uint16_t phent = 0;
    uint16_t phnum = 0;
    std::string interp;
};

bool load_elf64_anon(const std::string& path, LoadedElf& out) {
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        fprintf(stderr, "paradox_loader: open(%s) failed: %s\n", path.c_str(), strerror(errno));
        return false;
    }

    PxElfEhdr ehdr{};
    if (pread(fd, &ehdr, sizeof(ehdr), 0) != static_cast<ssize_t>(sizeof(ehdr))) {
        close(fd);
        return false;
    }
    if (memcmp(ehdr.e_ident, ELFMAG, SELFMAG) != 0 || ehdr.e_ident[EI_CLASS] != kPxElfClass) {
        fprintf(stderr, "paradox_loader: unsupported ELF class for host ABI: %s\n", path.c_str());
        close(fd);
        return false;
    }

    std::vector<PxElfPhdr> phdrs(ehdr.e_phnum);
    if (pread(fd, phdrs.data(), phdrs.size() * sizeof(PxElfPhdr), static_cast<off_t>(ehdr.e_phoff)) !=
        static_cast<ssize_t>(phdrs.size() * sizeof(PxElfPhdr))) {
        close(fd);
        return false;
    }

    uintptr_t min_vaddr = UINTPTR_MAX;
    uintptr_t max_vaddr = 0;
    for (const auto& ph : phdrs) {
        if (ph.p_type == PT_LOAD && ph.p_memsz > 0) {
            if (ph.p_vaddr < min_vaddr) min_vaddr = ph.p_vaddr;
            if (ph.p_vaddr + ph.p_memsz > max_vaddr) max_vaddr = ph.p_vaddr + ph.p_memsz;
        } else if (ph.p_type == PT_INTERP && ph.p_filesz > 0 && ph.p_filesz < 256) {
            std::string interp_buf(ph.p_filesz, '\0');
            if (pread(fd, interp_buf.data(), ph.p_filesz, static_cast<off_t>(ph.p_offset)) ==
                static_cast<ssize_t>(ph.p_filesz)) {
                out.interp = std::string(interp_buf.c_str());
            }
        }
    }

    if (min_vaddr == UINTPTR_MAX || max_vaddr <= min_vaddr) {
        close(fd);
        return false;
    }

    const uintptr_t map_start = page_down(min_vaddr);
    const size_t total_size = page_up(max_vaddr) - map_start;
    const bool is_pie = (ehdr.e_type == ET_DYN);

    void* hint = is_pie ? nullptr : reinterpret_cast<void*>(map_start);
    int flags = MAP_PRIVATE | MAP_ANONYMOUS | (is_pie ? 0 : MAP_FIXED);
    void* mem = mmap(hint, total_size, PROT_READ | PROT_WRITE, flags, -1, 0);
    if (mem == MAP_FAILED) {
        fprintf(stderr, "paradox_loader: mmap(%s) failed: %s\n", path.c_str(), strerror(errno));
        close(fd);
        return false;
    }

    const uintptr_t load_bias = reinterpret_cast<uintptr_t>(mem) - map_start;

    for (const auto& ph : phdrs) {
        if (ph.p_type != PT_LOAD) continue;
        uint8_t* dst = reinterpret_cast<uint8_t*>(load_bias + ph.p_vaddr);
        size_t done = 0;
        while (done < ph.p_filesz) {
            ssize_t n = pread(fd, dst + done, ph.p_filesz - done, static_cast<off_t>(ph.p_offset + done));
            if (n <= 0) {
                close(fd);
                return false;
            }
            done += static_cast<size_t>(n);
        }
        if (ph.p_memsz > ph.p_filesz) {
            memset(dst + ph.p_filesz, 0, ph.p_memsz - ph.p_filesz);
        }
    }

    // Apply per-page OR-merged W^X permissions across all PT_LOAD segments so adjacent
    // segments sharing a page boundary (common in Android Bionic/RELRO ELFs) never strip PF_X or PF_W.
    const size_t ps = page_size();
    const size_t num_pages = total_size / ps;
    std::vector<int> page_prots(num_pages, 0);
    for (const auto& ph : phdrs) {
        if (ph.p_type != PT_LOAD || ph.p_memsz == 0) continue;
        int prot = 0;
        if (ph.p_flags & PF_R) prot |= PROT_READ;
        if (ph.p_flags & PF_W) prot |= PROT_WRITE;
        if (ph.p_flags & PF_X) prot |= PROT_EXEC;
        uintptr_t seg_start = page_down(ph.p_vaddr);
        uintptr_t seg_end = page_up(ph.p_vaddr + ph.p_memsz);
        size_t first_p = (seg_start - map_start) / ps;
        size_t last_p = (seg_end - map_start) / ps;
        if (last_p > num_pages) last_p = num_pages;
        for (size_t p = first_p; p < last_p; ++p) {
            page_prots[p] |= prot;
        }
    }
    for (size_t p = 0; p < num_pages; ) {
        int prot = page_prots[p];
        size_t q = p + 1;
        while (q < num_pages && page_prots[q] == prot) ++q;
        uintptr_t run_start = reinterpret_cast<uintptr_t>(mem) + p * ps;
        size_t run_len = (q - p) * ps;
        if (mprotect(reinterpret_cast<void*>(run_start), run_len, prot) != 0) {
            fprintf(stderr, "paradox_loader: mprotect(prot=%d) failed: %s\n", prot, strerror(errno));
            close(fd);
            return false;
        }
        if (prot & PROT_EXEC) {
            __builtin___clear_cache(reinterpret_cast<char*>(run_start),
                                    reinterpret_cast<char*>(run_start + run_len));
        }
        p = q;
    }

    close(fd);
    out.base = load_bias;
    out.entry = load_bias + ehdr.e_entry;
    out.phent = ehdr.e_phentsize;
    out.phnum = ehdr.e_phnum;
    out.phdr_addr = 0;
    for (const auto& ph : phdrs) {
        if (ph.p_type == PT_PHDR) {
            out.phdr_addr = load_bias + ph.p_vaddr;
            break;
        }
        if (ph.p_type == PT_LOAD && ehdr.e_phoff >= ph.p_offset && ehdr.e_phoff < ph.p_offset + ph.p_filesz) {
            out.phdr_addr = load_bias + ph.p_vaddr + (ehdr.e_phoff - ph.p_offset);
        }
    }
    return true;
}

[[noreturn]] void jump_to_entry(uintptr_t sp, uintptr_t entry) {
#if defined(__aarch64__)
    asm volatile(
        "mov sp, %0\n"
        "mov x0, #0\n"
        "br %1\n"
        :
        : "r"(sp), "r"(entry)
        : "x0", "memory");
#elif defined(__x86_64__)
    asm volatile(
        "mov %0, %%rsp\n"
        "xor %%rdx, %%rdx\n"
        "jmp *%1\n"
        :
        : "r"(sp), "r"(entry)
        : "rdx", "memory");
#elif defined(__arm__)
    asm volatile(
        "mov sp, %0\n"
        "mov r0, #0\n"
        "bx %1\n"
        :
        : "r"(sp), "r"(entry)
        : "r0", "memory");
#endif
    _exit(127);
}

} // namespace

// Usage: libparadox_loader.so <rootfs_dir> <host_elf_path> <guest_root_0_or_1> <argv0> [args...]
int main(int argc, char** argv, char** envp) {
    if (argc < 5) {
        fprintf(stderr, "Usage: paradox_loader <rootfs> <host_elf_path> <guest_root> <argv0> [args...]\n");
        return 126;
    }

    const std::string rootfs = argv[1];
    const std::string host_elf = argv[2];
    const bool guest_root = (strcmp(argv[3], "1") == 0);

    LoadedElf main_elf{};
    if (!load_elf64_anon(host_elf, main_elf)) {
        return 127;
    }

    LoadedElf interp_elf{};
    uintptr_t jump_addr = main_elf.entry;
    if (!main_elf.interp.empty()) {
        std::string host_interp = rootfs + main_elf.interp;
        struct stat ist{};
        if (stat(host_interp.c_str(), &ist) != 0) {
            // Milestone 2: Fall back to read-only Android Bionic linker/linker64 when running Android binaries
            if (stat(main_elf.interp.c_str(), &ist) == 0) {
                host_interp = main_elf.interp;
            } else if (main_elf.interp == "/system/bin/linker64" &&
                       stat("/apex/com.android.runtime/bin/linker64", &ist) == 0) {
                host_interp = "/apex/com.android.runtime/bin/linker64";
            } else if (main_elf.interp == "/system/bin/linker" &&
                       stat("/apex/com.android.runtime/bin/linker", &ist) == 0) {
                host_interp = "/apex/com.android.runtime/bin/linker";
            }
        }
        if (!load_elf64_anon(host_interp, interp_elf)) {
            fprintf(stderr, "paradox_loader: failed loading PT_INTERP %s\n", host_interp.c_str());
            return 127;
        }
        jump_addr = interp_elf.entry;
    }

    // Dedicated 512 KB tracer scratch buffer (64 x 8 KB per-thread isolated slots for multi-threaded guests like ART)
    const size_t scratch_sz = 524288;
    void* scratch_mem = mmap(nullptr, scratch_sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (scratch_mem == MAP_FAILED) return 127;

    // Android 14 Bionic + ART Real-Kernel-[stack] Layout (v0.4.1):
    //   Android Bionic's pthread_getattr_np(pthread_self()) reads field 28 (startstack)
    //   from /proc/self/stat, finds the kernel [stack] VMA [stack_lo, stack_hi) in
    //   /proc/self/maps, and returns stack_base = stack_hi - RLIMIT_STACK.
    //   ART's Thread::InstallImplicitProtection() then walks from CPU SP down to
    //   pregion = stack_base + guard_size, calls mprotect(pregion, 4096, PROT_NONE),
    //   and asserts CHECK_GT(SP, stack_end).
    //   Therefore:
    //     1. Clamp RLIMIT_STACK to 8 MB so stack_hi - RLIMIT_STACK is deterministic.
    //     2. Build the guest initial stack (argc/argv/envp/auxv) DIRECTLY on the real
    //        kernel [stack] VMA (64 KB below loader's own main() frame after growing
    //        [stack] via grow_real_stack()), keeping CPU SP inside [stack] so
    //        startstack, [stack], and SP all agree 100%.
    //     3. Pre-map [stack_hi - RLIMIT_STACK - 64 KB, stack_lo) with demand-zero
    //        anonymous RW memory (0 bytes physical RSS, atomic MAP_FIXED_NOREPLACE)
    //        so mprotect(pregion, 4096, PROT_NONE) ALWAYS succeeds (never ENOMEM).
    size_t rlim_stack = 8 * 1024 * 1024;
    struct rlimit rl{};
    if (getrlimit(RLIMIT_STACK, &rl) == 0) {
        if (rl.rlim_cur == RLIM_INFINITY || rl.rlim_cur > rlim_stack) {
            rl.rlim_cur = rlim_stack;
            if (rl.rlim_max != RLIM_INFINITY && rl.rlim_cur > rl.rlim_max) {
                rl.rlim_cur = rl.rlim_max;
            }
            if (setrlimit(RLIMIT_STACK, &rl) == 0) {
                rlim_stack = static_cast<size_t>(rl.rlim_cur);
            }
        } else if (rl.rlim_cur >= 256 * 1024) {
            rlim_stack = static_cast<size_t>(rl.rlim_cur);
        }
    }

    // Android 14 Bionic linker64 selects linkerconfig namespace from AT_EXECFN, so always pass
    // an absolute guest path (e.g. /system/bin/toybox) when argv[0] is a bare name.
    std::string execfn_str = (argc > 4 && argv[4][0] == '/') ? std::string(argv[4]) : std::string();
    if (execfn_str.empty()) {
        if (host_elf.rfind(rootfs, 0) == 0 && host_elf.size() > rootfs.size()) {
            execfn_str = host_elf.substr(rootfs.size());
        } else if (!host_elf.empty() && host_elf[0] == '/') {
            execfn_str = host_elf;
        } else {
            execfn_str = "/bin/sh";
        }
    }

    // Measure exact initial guest stack payload bytes before choosing stack top.
    size_t payload_bytes = 16 + execfn_str.size() + 1;
    size_t env_count = 0;
    for (int i = 4; i < argc; ++i) payload_bytes += strlen(argv[i]) + 1;
    for (char** ep = envp; ep && *ep; ++ep) {
        payload_bytes += strlen(*ep) + 1;
        ++env_count;
    }
    const size_t approx_words = 1 + static_cast<size_t>(argc - 4) + 1 + env_count + 1 + 48;
    const size_t frame_reserve = page_up(payload_bytes + approx_words * sizeof(uintptr_t) + 4096);

    volatile int stack_anchor = 0;
    const uintptr_t cur_sp = reinterpret_cast<uintptr_t>(&stack_anchor);
    uintptr_t startstack = get_main_stack_startstack();
    if (startstack == 0) startstack = cur_sp;

    uintptr_t sp = 0;
    uintptr_t stack_lo = 0, stack_hi = 0;
    const size_t frame_gap = 65536; // 64 KB strictly below paradox_loader's main() frame
    if (find_vma_containing(startstack, stack_lo, stack_hi) &&
        cur_sp >= stack_lo && cur_sp < stack_hi &&
        frame_gap + frame_reserve + 16384 < rlim_stack / 2) {
        grow_real_stack(frame_gap + frame_reserve + 16384);
        if (find_vma_containing(startstack, stack_lo, stack_hi)) {
            uintptr_t candidate_top = page_down(cur_sp - frame_gap);
            if (candidate_top > stack_lo + frame_reserve && candidate_top <= stack_hi) {
                sp = candidate_top;
                // Pre-map [stack_hi - rlim_stack - 64 KB, stack_lo) with demand-zero RW pages
                if (stack_hi > rlim_stack + 65536ULL) {
                    uintptr_t premap_lo = page_down(stack_hi - rlim_stack - 65536ULL);
                    if (stack_lo > premap_lo) {
                        size_t premap_sz = static_cast<size_t>(stack_lo - premap_lo);
                        void* pm = mmap(reinterpret_cast<void*>(premap_lo), premap_sz,
                                        PROT_READ | PROT_WRITE,
                                        MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE,
                                        -1, 0);
                        (void)pm;
                    }
                }
            }
        }
    }

    if (sp == 0) {
        // Fallback only if /proc/self/maps was inaccessible
        const size_t fallback_sz = rlim_stack + 2 * 1024 * 1024;
        uint8_t* stack_region = static_cast<uint8_t*>(
            mmap(nullptr, fallback_sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
        if (stack_region == MAP_FAILED) return 127;
        sp = reinterpret_cast<uintptr_t>(stack_region + fallback_sz);
    }

    auto push_bytes = [&](const void* data, size_t len) -> uintptr_t {
        sp -= len;
        memcpy(reinterpret_cast<void*>(sp), data, len);
        return sp;
    };
    auto push_str = [&](const char* s) -> uintptr_t {
        return push_bytes(s, strlen(s) + 1);
    };

    uint8_t rand_bytes[16] = {
        0x50, 0x41, 0x52, 0x41, 0x44, 0x4f, 0x58, 0x56,
        0x4d, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37,
    };
    int urnd = open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (urnd >= 0) {
        ssize_t n = read(urnd, rand_bytes, sizeof(rand_bytes));
        (void)n;
        close(urnd);
    }
    uintptr_t rand_ptr = push_bytes(rand_bytes, sizeof(rand_bytes));

    std::vector<uintptr_t> arg_ptrs;
    for (int i = 4; i < argc; ++i) {
        arg_ptrs.push_back(push_str(argv[i]));
    }
    std::vector<uintptr_t> env_ptrs;
    for (char** ep = envp; ep && *ep; ++ep) {
        env_ptrs.push_back(push_str(*ep));
    }
    uintptr_t execfn_ptr = push_str(execfn_str.c_str());

    std::vector<std::pair<uintptr_t, uintptr_t>> auxv;
    auxv.emplace_back(AT_PHDR, main_elf.phdr_addr);
    auxv.emplace_back(AT_PHENT, main_elf.phent);
    auxv.emplace_back(AT_PHNUM, main_elf.phnum);
    auxv.emplace_back(AT_PAGESZ, page_size());
    auxv.emplace_back(AT_BASE, interp_elf.base);
    auxv.emplace_back(AT_FLAGS, 0);
    auxv.emplace_back(AT_ENTRY, main_elf.entry);
    auxv.emplace_back(AT_UID, guest_root ? 0 : getuid());
    auxv.emplace_back(AT_EUID, guest_root ? 0 : geteuid());
    auxv.emplace_back(AT_GID, guest_root ? 0 : getgid());
    auxv.emplace_back(AT_EGID, guest_root ? 0 : getegid());
    auxv.emplace_back(AT_SECURE, 0);
    auxv.emplace_back(AT_RANDOM, rand_ptr);
    auxv.emplace_back(AT_EXECFN, execfn_ptr);
    unsigned long hwcap = getauxval(AT_HWCAP);
    if (hwcap != 0) auxv.emplace_back(AT_HWCAP, hwcap);
#ifdef AT_HWCAP2
    unsigned long hwcap2 = getauxval(AT_HWCAP2);
    if (hwcap2 != 0) auxv.emplace_back(AT_HWCAP2, hwcap2);
#endif
#ifdef AT_SYSINFO_EHDR
    unsigned long vdso = getauxval(AT_SYSINFO_EHDR);
    if (vdso != 0) auxv.emplace_back(AT_SYSINFO_EHDR, vdso);
#endif
    auxv.emplace_back(AT_NULL, 0);

    const size_t total_words = 1 + arg_ptrs.size() + 1 + env_ptrs.size() + 1 + auxv.size() * 2;
    sp &= ~static_cast<uintptr_t>(15);
    if ((total_words & 1) != 0) sp -= sizeof(uintptr_t);
    sp -= total_words * sizeof(uintptr_t);

    uintptr_t* cursor = reinterpret_cast<uintptr_t*>(sp);
    *cursor++ = arg_ptrs.size();
    for (uintptr_t p : arg_ptrs) *cursor++ = p;
    *cursor++ = 0;
    for (uintptr_t p : env_ptrs) *cursor++ = p;
    *cursor++ = 0;
    for (const auto& kv : auxv) {
        *cursor++ = kv.first;
        *cursor++ = kv.second;
    }

    // Signal ptrace supervisor: host linker bootstrap complete; engage guest syscall virtualization
    prctl(kParadoxHandshakePrctl,
          reinterpret_cast<unsigned long>(scratch_mem),
          static_cast<unsigned long>(scratch_sz),
          0,
          0);

    jump_to_entry(sp, jump_addr);
}

#else

int main() {
    fprintf(stderr, "paradox_loader: 64-bit CPU (ARM64 or x86_64) required\n");
    return 126;
}

#endif
