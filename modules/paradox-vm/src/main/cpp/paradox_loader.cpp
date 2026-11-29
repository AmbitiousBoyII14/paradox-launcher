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
 * paradox_loader — Clean-room anonymous ELF64 loader packaged as libparadox_loader.so
 * inside jniLibs/<abi>/ so Android 10-15 W^X SELinux allows executing it from
 * nativeLibraryDir while mapping guest ELF binaries & PT_INTERP into anonymous memory.
 */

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
#include <sys/stat.h>
#include <unistd.h>
#include <utility>
#include <vector>

#if defined(__aarch64__) || defined(__x86_64__)

namespace {

constexpr int kParadoxHandshakePrctl = 0x50524458; // 'PRDX'

size_t page_size() {
    static size_t ps = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    return ps ? ps : 4096;
}

uintptr_t page_down(uintptr_t v) { return v & ~(page_size() - 1); }
uintptr_t page_up(uintptr_t v) { return (v + page_size() - 1) & ~(page_size() - 1); }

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

    Elf64_Ehdr ehdr{};
    if (pread(fd, &ehdr, sizeof(ehdr), 0) != static_cast<ssize_t>(sizeof(ehdr))) {
        close(fd);
        return false;
    }
    if (memcmp(ehdr.e_ident, ELFMAG, SELFMAG) != 0 || ehdr.e_ident[EI_CLASS] != ELFCLASS64) {
        fprintf(stderr, "paradox_loader: not an ELF64 binary: %s\n", path.c_str());
        close(fd);
        return false;
    }

    std::vector<Elf64_Phdr> phdrs(ehdr.e_phnum);
    if (pread(fd, phdrs.data(), phdrs.size() * sizeof(Elf64_Phdr), static_cast<off_t>(ehdr.e_phoff)) !=
        static_cast<ssize_t>(phdrs.size() * sizeof(Elf64_Phdr))) {
        close(fd);
        return false;
    }

    uintptr_t min_vaddr = UINTPTR_MAX;
    uintptr_t max_vaddr = 0;
    for (const auto& ph : phdrs) {
        if (ph.p_type == PT_LOAD) {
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

    // Apply per-segment permissions on anonymous mappings (W^X safe on Android 10-15)
    for (const auto& ph : phdrs) {
        if (ph.p_type != PT_LOAD) continue;
        int prot = 0;
        if (ph.p_flags & PF_R) prot |= PROT_READ;
        if (ph.p_flags & PF_W) prot |= PROT_WRITE;
        if (ph.p_flags & PF_X) prot |= PROT_EXEC;
        uintptr_t seg_start = page_down(load_bias + ph.p_vaddr);
        uintptr_t seg_end = page_up(load_bias + ph.p_vaddr + ph.p_memsz);
        if (mprotect(reinterpret_cast<void*>(seg_start), seg_end - seg_start, prot) != 0) {
            fprintf(stderr, "paradox_loader: mprotect(prot=%d) failed: %s\n", prot, strerror(errno));
            close(fd);
            return false;
        }
        if (ph.p_flags & PF_X) {
            __builtin___clear_cache(reinterpret_cast<char*>(seg_start), reinterpret_cast<char*>(seg_end));
        }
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
        if (!load_elf64_anon(host_interp, interp_elf)) {
            fprintf(stderr, "paradox_loader: failed loading PT_INTERP %s\n", host_interp.c_str());
            return 127;
        }
        jump_addr = interp_elf.entry;
    }

    // Dedicated 64 KB tracer scratch buffer owned by the ptrace supervisor
    const size_t scratch_sz = 65536;
    void* scratch_mem = mmap(nullptr, scratch_sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (scratch_mem == MAP_FAILED) return 127;

    // 2 MB clean anonymous guest stack
    const size_t stack_sz = 2 * 1024 * 1024;
    uint8_t* stack_mem = static_cast<uint8_t*>(
        mmap(nullptr, stack_sz, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (stack_mem == MAP_FAILED) return 127;

    uintptr_t sp = reinterpret_cast<uintptr_t>(stack_mem + stack_sz);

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
    for (char** e = envp; e && *e; ++e) {
        env_ptrs.push_back(push_str(*e));
    }

    sp &= ~static_cast<uintptr_t>(15);

    std::vector<std::pair<uint64_t, uint64_t>> auxv = {
        {AT_PHDR, main_elf.phdr_addr},
        {AT_PHENT, main_elf.phent},
        {AT_PHNUM, main_elf.phnum},
        {AT_PAGESZ, page_size()},
        {AT_BASE, interp_elf.base},
        {AT_FLAGS, 0},
        {AT_ENTRY, main_elf.entry},
        {AT_UID, guest_root ? 0ULL : static_cast<uint64_t>(getuid())},
        {AT_EUID, guest_root ? 0ULL : static_cast<uint64_t>(geteuid())},
        {AT_GID, guest_root ? 0ULL : static_cast<uint64_t>(getgid())},
        {AT_EGID, guest_root ? 0ULL : static_cast<uint64_t>(getegid())},
        {AT_SECURE, 0},
        {AT_RANDOM, rand_ptr},
        {AT_NULL, 0},
    };

    size_t words = 1 + arg_ptrs.size() + 1 + env_ptrs.size() + 1 + auxv.size() * 2;
    if ((words % 2) != 0) sp -= 8;

    auto push_u64 = [&](uint64_t v) {
        sp -= 8;
        *reinterpret_cast<uint64_t*>(sp) = v;
    };

    for (auto it = auxv.rbegin(); it != auxv.rend(); ++it) {
        push_u64(it->second);
        push_u64(it->first);
    }
    push_u64(0);
    for (auto it = env_ptrs.rbegin(); it != env_ptrs.rend(); ++it) push_u64(*it);
    push_u64(0);
    for (auto it = arg_ptrs.rbegin(); it != arg_ptrs.rend(); ++it) push_u64(*it);
    push_u64(static_cast<uint64_t>(arg_ptrs.size()));

    // Handshake with paradox_vmd ptrace supervisor: host bootstrap done, activate guest path/UID virtualization.
    prctl(kParadoxHandshakePrctl, reinterpret_cast<unsigned long>(scratch_mem), scratch_sz, 0, 0);

    jump_to_entry(sp, jump_addr);
}

#else

int main(int, char**) {
    fprintf(stderr, "paradox_loader: rootless ELF64 loader requires a 64-bit (ARM64 or x86_64) CPU.\n");
    return 126;
}

#endif
