/*
 * Paradox VM freestanding ET_EXEC linker script (0x22000000) for libparadox_system_server.so.
 * Produces compact W^X-clean ELF64 binaries (< 32 KB, zero dynamic relocations)
 * identically under both LLVM lld (Android NDK) and GNU ld (Linux host).
 */
ENTRY(_start)

PHDRS {
    text PT_LOAD FLAGS(5) FILEHDR PHDRS; /* PF_R | PF_X */
    data PT_LOAD FLAGS(6);               /* PF_R | PF_W */
}

SECTIONS {
    . = 0x22000000 + SIZEOF_HEADERS;

    .text : {
        *(.text .text.*)
    } :text

    .rodata : ALIGN(16) {
        *(.rodata .rodata.*)
    } :text

    . = ALIGN(4096);

    .data : {
        *(.data .data.*)
    } :data

    .bss : ALIGN(16) {
        *(.bss .bss.* COMMON)
    } :data

    /DISCARD/ : {
        *(.comment)
        *(.note.*)
        *(.eh_frame*)
        *(.ARM.exidx*)
    }
}
