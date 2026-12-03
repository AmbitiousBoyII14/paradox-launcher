/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * Shared wire protocol for:
 *   1. Shared-memory framebuffer (fb0.shm) between guest and host SurfaceView
 *   2. AF_UNIX touch/key input events (paradox_input)
 *   3. Userspace Binder IPC broker (vbinder.sock)
 *   4. 64-bit Linux Android /dev/binder kernel ioctl ABI emulation (Milestone 2)
 */
#ifndef PARADOX_PROTOCOL_H
#define PARADOX_PROTOCOL_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// ============================================================================
// 1. Shared-memory RGBA8888 Framebuffer (/dev/paradox_fb -> run/fb0.shm)
// ============================================================================
#define PARADOX_FB_MAGIC       0x50584642u  /* 'PXFB' */
#define PARADOX_FB_VERSION     1u
#define PARADOX_FB_HEADER_SIZE 64u

typedef struct ParadoxFbHeader {
    uint32_t magic;       /* PARADOX_FB_MAGIC */
    uint32_t version;     /* PARADOX_FB_VERSION */
    uint32_t width;       /* framebuffer width in pixels */
    uint32_t height;      /* framebuffer height in pixels */
    uint32_t stride;      /* bytes per row (width * 4) */
    uint32_t format;      /* 1 = RGBA_8888 */
    uint32_t frame_seq;   /* atomic release/acquire sequence counter */
    uint32_t guest_pid;   /* guest compositor PID */
    uint32_t guest_uid;   /* guest virtual UID (0 = root) */
    uint32_t flags;       /* bit0 = compositor active, bit1 = /dev/binder v8 ok */
    uint32_t reserved[6]; /* pad to exact 64 bytes */
} ParadoxFbHeader;

// ============================================================================
// 2. AF_UNIX Touch & Key Input Datagram (/dev/socket/paradox_input)
// ============================================================================
#define PARADOX_INPUT_MAGIC      0x5058494Eu /* 'PXIN' */
#define PARADOX_INPUT_TOUCH_DOWN 1u
#define PARADOX_INPUT_TOUCH_MOVE 2u
#define PARADOX_INPUT_TOUCH_UP   3u
#define PARADOX_INPUT_KEY_DOWN   4u
#define PARADOX_INPUT_KEY_UP     5u
#define PARADOX_INPUT_KEY_CHAR   6u /* Milestone 6: UTF-8/ASCII char in `code` (10=Enter, 8=BS) */

typedef struct ParadoxInputEvent {
    uint32_t magic;
    uint32_t type;
    int32_t  x;
    int32_t  y;
    uint32_t code;
    uint64_t timestamp_ms;
} ParadoxInputEvent;

// ============================================================================
// 3. Userspace Binder IPC Broker Wire Protocol (/dev/socket/vbinder.sock)
// ============================================================================
#define PARADOX_VBINDER_MAGIC       0x50585642u /* 'PXVB' */
#define PARADOX_VBINDER_MAX_NAME    128u
#define PARADOX_VBINDER_MAX_PAYLOAD 65536u

typedef enum ParadoxVbinderOp {
    VBINDER_OP_PING            = 1,
    VBINDER_OP_ADD_SERVICE     = 2,
    VBINDER_OP_GET_SERVICE     = 3,
    VBINDER_OP_LIST_SERVICES   = 4,
    VBINDER_OP_TRANSACT        = 5,
    VBINDER_OP_REPLY           = 6,
    VBINDER_OP_STATS           = 7,
    VBINDER_OP_SET_CONTEXT_MGR = 8, /* Milestone 2: claim Handle 0 (servicemanager) */
    VBINDER_OP_ERROR           = 255,
} ParadoxVbinderOp;

typedef struct ParadoxVbinderHeader {
    uint32_t magic;       /* PARADOX_VBINDER_MAGIC */
    uint32_t opcode;      /* ParadoxVbinderOp */
    uint32_t txn_id;      /* caller-assigned transaction ID */
    uint32_t handle;      /* service handle (0 = context_manager / servicemanager) */
    uint32_t code;        /* transaction method code */
    int32_t  status;      /* 0 = OK, negative = -errno */
    uint32_t sender_pid;  /* virtual guest PID */
    uint32_t sender_uid;  /* virtual guest UID */
    uint32_t name_len;    /* bytes of service name following header */
    uint32_t payload_len; /* bytes of parcel payload following name */
} ParadoxVbinderHeader;

// ============================================================================
// 4. Exact 64-bit Linux Android /dev/binder Kernel ABI (ARM64 & x86_64)
//    Matches <linux/android/binder.h> with BINDER_IPC_32BIT unset
// ============================================================================
#define PARADOX_BINDER_PROTOCOL_VERSION       8
#define PARADOX_BINDER_WRITE_READ             0xC0306201u
#define PARADOX_BINDER_SET_IDLE_TIMEOUT       0x40086203u
#define PARADOX_BINDER_SET_MAX_THREADS        0x40046205u
#define PARADOX_BINDER_SET_IDLE_PRIORITY      0x40046206u
#define PARADOX_BINDER_SET_CONTEXT_MGR        0x40046207u
#define PARADOX_BINDER_THREAD_EXIT            0x40046208u
#define PARADOX_BINDER_VERSION                0xC0046209u
#define PARADOX_BINDER_SET_CONTEXT_MGR_EXT    0x4018620Du
#define PARADOX_BINDER_ENABLE_ONEWAY_SPAM     0x40046210u

/* Binder Driver Commands (BC_*) */
#define PARADOX_BC_TRANSACTION                0x40406300u
#define PARADOX_BC_REPLY                      0x40406301u
#define PARADOX_BC_FREE_BUFFER                0x40086303u
#define PARADOX_BC_INCREFS                    0x40046304u
#define PARADOX_BC_ACQUIRE                    0x40046305u
#define PARADOX_BC_RELEASE                    0x40046306u
#define PARADOX_BC_DECREFS                    0x40046307u
#define PARADOX_BC_INCREFS_DONE               0x40106308u
#define PARADOX_BC_ACQUIRE_DONE               0x40106309u
#define PARADOX_BC_REGISTER_LOOPER            0x0000630Bu
#define PARADOX_BC_ENTER_LOOPER               0x0000630Cu
#define PARADOX_BC_EXIT_LOOPER                0x0000630Du
#define PARADOX_BC_REQUEST_DEATH_NOTIFICATION 0x400C630Eu
#define PARADOX_BC_CLEAR_DEATH_NOTIFICATION   0x400C630Fu
#define PARADOX_BC_DEAD_BINDER_DONE           0x40086310u
#define PARADOX_BC_TRANSACTION_SG             0x40486311u
#define PARADOX_BC_REPLY_SG                   0x40486312u

/* Binder Driver Returns (BR_*) */
#define PARADOX_BR_ERROR                      0x80047200u
#define PARADOX_BR_OK                         0x00007201u
#define PARADOX_BR_TRANSACTION                0x80407202u
#define PARADOX_BR_REPLY                      0x80407203u
#define PARADOX_BR_DEAD_REPLY                 0x00007205u
#define PARADOX_BR_TRANSACTION_COMPLETE       0x00007206u
#define PARADOX_BR_NOOP                       0x0000720Cu
#define PARADOX_BR_FAILED_REPLY               0x00007211u

#define PARADOX_TF_ONE_WAY                    0x01u

typedef struct ParadoxBinderWriteRead {
    uint64_t write_size;
    uint64_t write_consumed;
    uint64_t write_buffer;
    uint64_t read_size;
    uint64_t read_consumed;
    uint64_t read_buffer;
} ParadoxBinderWriteRead; /* exact 48 bytes */

typedef struct ParadoxBinderTransactionData {
    union {
        uint32_t handle;
        uint64_t ptr;
    } target;
    uint64_t cookie;
    uint32_t code;
    uint32_t flags;
    int32_t  sender_pid;
    uint32_t sender_euid;
    uint64_t data_size;
    uint64_t offsets_size;
    union {
        struct {
            uint64_t buffer;
            uint64_t offsets;
        } ptr;
        uint8_t buf[8];
    } data;
} ParadoxBinderTransactionData; /* exact 64 bytes */

/* Standard AOSP IServiceManager transaction codes (Handle 0) */
#define PARADOX_SM_GET_SERVICE   1u
#define PARADOX_SM_CHECK_SERVICE 2u
#define PARADOX_SM_ADD_SERVICE   3u
#define PARADOX_SM_LIST_SERVICES 4u
#define PARADOX_SM_PING          0x5F504E47u /* '_PNG' */

// ============================================================================
// 5. Milestone 3/4 Guest system_server & zygote64 /dev/binder Transaction Codes
// ============================================================================
#define PARADOX_SYS_PING         0x100u /* health/uptime/PID */
#define PARADOX_AM_START         0x101u /* start activity/component */
#define PARADOX_AM_PS            0x102u /* list running guest tasks */
#define PARADOX_AM_STOP          0x103u /* force-stop package */
#define PARADOX_PM_LIST          0x104u /* list installed guest packages */
#define PARADOX_PM_INSTALL       0x105u /* register package metadata */
#define PARADOX_WM_INFO          0x106u /* display geometry + focused activity */
#define PARADOX_DUMPSYS          0x107u /* full system_server diagnostic dump */
#define PARADOX_ZYGOTE_SPAWN     0x108u /* request zygote64 fork of guest process */
#define PARADOX_PM_UNINSTALL     0x109u /* Milestone 4: uninstall user package */
#define PARADOX_PM_INFO          0x10Au /* Milestone 4: inspect package details */
#define PARADOX_WM_OPEN          0x10Bu /* Milestone 5: open/focus guest window */
#define PARADOX_WM_CLOSE         0x10Cu /* Milestone 5: close guest window */
#define PARADOX_WM_LIST          0x10Du /* Milestone 5: list active windows */
#define PARADOX_NET_STATUS       0x10Eu /* Milestone 6: virtual network/DNS status */
#define PARADOX_WM_FOCUS         0x10Fu /* Milestone 6: switch focused window */

// ============================================================================
// 6. Milestone 3 Guest -> Host OpenGL ES 3.0 GPU Stream (/dev/socket/paradox_gpu)
// ============================================================================
#define PARADOX_GPU_MAGIC        0x5058474Cu /* 'PXGL' */
#define PARADOX_GPU_FLAG_ENABLE  (1u << 0)
#define PARADOX_GPU_FLAG_CUBE3D  (1u << 1)
#define PARADOX_GPU_FLAG_PLASMA  (1u << 2)

typedef struct ParadoxGpuCmd {
    uint32_t magic;       /* PARADOX_GPU_MAGIC */
    uint32_t flags;       /* PARADOX_GPU_FLAG_* */
    int32_t  vp_x;        /* overlay viewport x in guest fb coordinates */
    int32_t  vp_y;        /* overlay viewport y in guest fb coordinates */
    int32_t  vp_w;        /* overlay viewport width in guest fb coordinates */
    int32_t  vp_h;        /* overlay viewport height in guest fb coordinates */
    float    angle_x;     /* 3D rotation X (radians) */
    float    angle_y;     /* 3D rotation Y (radians) */
    float    time_sec;    /* shader animation clock */
    uint32_t accent_rgba; /* packed 0xAABBGGRR accent tint */
    uint32_t frame_seq;   /* sync frame sequence */
    uint32_t reserved;
} ParadoxGpuCmd; /* exact 48 bytes */

// ============================================================================
// 7. Milestone 5 Guest ART Window Surface (/dev/paradox_surface -> run/app_surface.shm)
//    Zero-copy mmap shared between dalvikvm64 (Java FileChannel.map) & SurfaceFlinger
// ============================================================================
#define PARADOX_SURFACE_MAGIC       0x50585346u /* 'PXSF' */
#define PARADOX_SURFACE_VERSION     1u
#define PARADOX_SURFACE_W           540u
#define PARADOX_SURFACE_H           850u        /* 960 - 64 status - 46 nav */
#define PARADOX_SURFACE_PIX_OFF     4096u       /* page-aligned RGBA8888 pixel offset */
#define PARADOX_SURFACE_FILE_SZ     (PARADOX_SURFACE_PIX_OFF + PARADOX_SURFACE_W * PARADOX_SURFACE_H * 4u)
#define PARADOX_SURFACE_EV_SLOTS    16u

#define PARADOX_SEV_TOUCH_DOWN      1u
#define PARADOX_SEV_TOUCH_MOVE      2u
#define PARADOX_SEV_TOUCH_UP        3u
#define PARADOX_SEV_KEY_BACK        4u
#define PARADOX_SEV_KEY_HOME        5u
#define PARADOX_SEV_KEY_RECENTS     6u
#define PARADOX_SEV_KEY_CHAR        7u /* Milestone 6: typed char in `x` (10=Enter, 8=BS) */

typedef struct ParadoxSurfaceEvent {
    uint32_t type; /* PARADOX_SEV_* */
    int32_t  x;    /* surface-local X [0..539] */
    int32_t  y;    /* surface-local Y [0..849] */
    uint32_t seq;  /* monotonic sequence */
} ParadoxSurfaceEvent; /* exact 16 bytes */

typedef struct ParadoxSurfaceHeader {
    uint32_t magic;        /*   0: PARADOX_SURFACE_MAGIC */
    uint32_t version;      /*   4: PARADOX_SURFACE_VERSION */
    uint32_t width;        /*   8: 540 */
    uint32_t height;       /*  12: 850 */
    uint32_t active;       /*  16: 1 = ART window visible, 0 = Home Launcher */
    uint32_t frame_seq;    /*  20: incremented by ART app after rendering frame */
    uint32_t owner_pid;    /*  24: PID of graphical guest ART app */
    uint32_t flags;        /*  28: bit0 = request GPU overlay */
    uint32_t ev_write_idx; /*  32: incremented by SurfaceFlinger on input */
    uint32_t ev_read_idx;  /*  36: incremented by ART app on consume */
    uint32_t shutdown_req; /*  40: set to 1 by SurfaceFlinger/host to close app */
    uint32_t launch_seq;   /*  44: incremented by SurfaceFlinger when user taps Home app icon */
    char     title[32];    /*  48..79: window title UTF-8 */
    char     launch_req[32]; /* 80..111: requested app key ("calc", "bench", "sysinfo", "notes") */
    ParadoxSurfaceEvent events[PARADOX_SURFACE_EV_SLOTS]; /* 112..367: 16x16 = 256B ring */
} ParadoxSurfaceHeader; /* exact 368 bytes */

#ifdef __cplusplus
static_assert(sizeof(ParadoxFbHeader) == PARADOX_FB_HEADER_SIZE, "ParadoxFbHeader must be 64 bytes");
static_assert(sizeof(ParadoxBinderWriteRead) == 48, "ParadoxBinderWriteRead must match Linux 64-bit ABI (48B)");
static_assert(sizeof(ParadoxBinderTransactionData) == 64, "ParadoxBinderTransactionData must match Linux 64-bit ABI (64B)");
static_assert(sizeof(ParadoxGpuCmd) == 48, "ParadoxGpuCmd must be 48 bytes");
static_assert(sizeof(ParadoxSurfaceEvent) == 16, "ParadoxSurfaceEvent must be 16 bytes");
static_assert(sizeof(ParadoxSurfaceHeader) == 368, "ParadoxSurfaceHeader must be 368 bytes");
}
#endif

#endif /* PARADOX_PROTOCOL_H */
