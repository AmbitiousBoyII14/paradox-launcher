/*
 * Copyright (C) 2026 Paradox VM Contributors
 * Licensed under the Apache License, Version 2.0
 *
 * paradox_fbbridge — Milestone 3 Hardware-Accelerated EGL 1.4 / OpenGL ES 3.0
 * GPU Render Bridge, shared-memory SurfaceFlinger presenter, and AF_UNIX
 * touch/GPU command bridge for Paradox VM.
 */

#include "paradox_protocol.h"

#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <jni.h>
#include <mutex>
#include <string>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <thread>
#include <time.h>
#include <unistd.h>

#define LOG_TAG "ParadoxFbBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

static uint64_t now_ms() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000ULL + static_cast<uint64_t>(ts.tv_nsec) / 1000000ULL;
}

static GLuint compile_shader(GLenum type, const char* src) {
    GLuint sh = glCreateShader(type);
    if (!sh) return 0;
    glShaderSource(sh, 1, &src, nullptr);
    glCompileShader(sh);
    GLint ok = 0;
    glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log_buf[512] = {};
        glGetShaderInfoLog(sh, sizeof(log_buf) - 1, nullptr, log_buf);
        LOGE("Shader compile failed: %s", log_buf);
        glDeleteShader(sh);
        return 0;
    }
    return sh;
}

static GLuint link_program(const char* vs_src, const char* fs_src) {
    GLuint vs = compile_shader(GL_VERTEX_SHADER, vs_src);
    if (!vs) return 0;
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fs_src);
    if (!fs) {
        glDeleteShader(vs);
        return 0;
    }
    GLuint prog = glCreateProgram();
    glAttachShader(prog, vs);
    glAttachShader(prog, fs);
    glLinkProgram(prog);
    glDeleteShader(vs);
    glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(prog, GL_LINK_STATUS, &ok);
    if (!ok) {
        char log_buf[512] = {};
        glGetProgramInfoLog(prog, sizeof(log_buf) - 1, nullptr, log_buf);
        LOGE("Program link failed: %s", log_buf);
        glDeleteProgram(prog);
        return 0;
    }
    return prog;
}

// Pass 1: Guest SurfaceFlinger shared-memory texture blit shader (GLSL ES 3.00)
static const char* kQuadVS = R"(#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
)";

static const char* kQuadFS = R"(#version 300 es
precision mediump float;
in vec2 vUv;
uniform sampler2D uTex;
out vec4 fragColor;
void main() {
    fragColor = texture(uTex, vUv);
}
)";

// Pass 2: Guest-driven hardware OpenGL ES 3.0 3D lit cube shader (GLSL ES 3.00)
static const char* kCubeVS = R"(#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aCol;
uniform mat4 uMvp;
out vec3 vCol;
void main() {
    vCol = aCol;
    gl_Position = uMvp * vec4(aPos, 1.0);
}
)";

static const char* kCubeFS = R"(#version 300 es
precision mediump float;
in vec3 vCol;
uniform float uTime;
out vec4 fragColor;
void main() {
    float pulse = 0.88 + 0.12 * sin(uTime * 3.0);
    fragColor = vec4(vCol * pulse, 1.0);
}
)";

// 36 vertices (12 triangles) for a shaded 3D unit cube: (x, y, z, r, g, b)
static const float kCubeVerts[] = {
    // Front (+Z) — Paradox Cyan
    -0.55f,-0.55f, 0.55f,  0.22f,0.75f,0.98f,
     0.55f,-0.55f, 0.55f,  0.15f,0.62f,0.95f,
     0.55f, 0.55f, 0.55f,  0.34f,0.88f,1.00f,
    -0.55f,-0.55f, 0.55f,  0.22f,0.75f,0.98f,
     0.55f, 0.55f, 0.55f,  0.34f,0.88f,1.00f,
    -0.55f, 0.55f, 0.55f,  0.28f,0.82f,0.98f,
    // Back (-Z) — Paradox Emerald
     0.55f,-0.55f,-0.55f,  0.18f,0.82f,0.48f,
    -0.55f,-0.55f,-0.55f,  0.12f,0.68f,0.40f,
    -0.55f, 0.55f,-0.55f,  0.30f,0.92f,0.58f,
     0.55f,-0.55f,-0.55f,  0.18f,0.82f,0.48f,
    -0.55f, 0.55f,-0.55f,  0.30f,0.92f,0.58f,
     0.55f, 0.55f,-0.55f,  0.24f,0.88f,0.54f,
    // Left (-X) — Indigo Violet
    -0.55f,-0.55f,-0.55f,  0.54f,0.36f,0.96f,
    -0.55f,-0.55f, 0.55f,  0.46f,0.28f,0.90f,
    -0.55f, 0.55f, 0.55f,  0.66f,0.48f,1.00f,
    -0.55f,-0.55f,-0.55f,  0.54f,0.36f,0.96f,
    -0.55f, 0.55f, 0.55f,  0.66f,0.48f,1.00f,
    -0.55f, 0.55f,-0.55f,  0.60f,0.42f,0.98f,
    // Right (+X) — Amber Gold
     0.55f,-0.55f, 0.55f,  0.96f,0.68f,0.18f,
     0.55f,-0.55f,-0.55f,  0.86f,0.54f,0.12f,
     0.55f, 0.55f,-0.55f,  1.00f,0.80f,0.30f,
     0.55f,-0.55f, 0.55f,  0.96f,0.68f,0.18f,
     0.55f, 0.55f,-0.55f,  1.00f,0.80f,0.30f,
     0.55f, 0.55f, 0.55f,  0.98f,0.74f,0.24f,
    // Top (+Y) — Mint Ice
    -0.55f, 0.55f, 0.55f,  0.42f,0.96f,0.84f,
     0.55f, 0.55f, 0.55f,  0.34f,0.88f,0.78f,
     0.55f, 0.55f,-0.55f,  0.54f,1.00f,0.90f,
    -0.55f, 0.55f, 0.55f,  0.42f,0.96f,0.84f,
     0.55f, 0.55f,-0.55f,  0.54f,1.00f,0.90f,
    -0.55f, 0.55f,-0.55f,  0.48f,0.94f,0.86f,
    // Bottom (-Y) — Rose Coral
    -0.55f,-0.55f,-0.55f,  0.94f,0.32f,0.46f,
     0.55f,-0.55f,-0.55f,  0.84f,0.24f,0.38f,
     0.55f,-0.55f, 0.55f,  0.98f,0.42f,0.56f,
    -0.55f,-0.55f,-0.55f,  0.94f,0.32f,0.46f,
     0.55f,-0.55f, 0.55f,  0.98f,0.42f,0.56f,
    -0.55f,-0.55f, 0.55f,  0.92f,0.36f,0.50f,
};

static void mat4_mul(float out[16], const float a[16], const float b[16]) {
    float r[16];
    for (int col = 0; col < 4; ++col) {
        for (int row = 0; row < 4; ++row) {
            r[col * 4 + row] =
                a[0 * 4 + row] * b[col * 4 + 0] +
                a[1 * 4 + row] * b[col * 4 + 1] +
                a[2 * 4 + row] * b[col * 4 + 2] +
                a[3 * 4 + row] * b[col * 4 + 3];
        }
    }
    memcpy(out, r, sizeof(r));
}

static void build_cube_mvp(float out[16], float aspect, float ax, float ay) {
    // Perspective projection
    const float fov = 0.85f;
    const float f = 1.0f / tanf(fov * 0.5f);
    const float zn = 0.2f;
    const float zf = 20.0f;
    float proj[16] = {
        f / (aspect > 0.1f ? aspect : 1.0f), 0, 0, 0,
        0, f, 0, 0,
        0, 0, (zf + zn) / (zn - zf), -1.0f,
        0, 0, (2.0f * zf * zn) / (zn - zf), 0,
    };

    float trans[16] = {
        1, 0, 0, 0,
        0, 1, 0, 0,
        0, 0, 1, 0,
        0, 0, -2.85f, 1,
    };

    float cx = cosf(ax), sx = sinf(ax);
    float cy = cosf(ay), sy = sinf(ay);
    float rx[16] = {
        1, 0, 0, 0,
        0, cx, sx, 0,
        0, -sx, cx, 0,
        0, 0, 0, 1,
    };
    float ry[16] = {
        cy, 0, -sy, 0,
        0, 1, 0, 0,
        sy, 0, cy, 0,
        0, 0, 0, 1,
    };

    float rot[16], mv[16];
    mat4_mul(rot, ry, rx);
    mat4_mul(mv, trans, rot);
    mat4_mul(out, proj, mv);
}

struct SurfacePresenter {
    ANativeWindow* window = nullptr;
    int shm_fd = -1;
    uint8_t* shm_base = nullptr;
    size_t shm_size = 0;
    std::string gpu_sock_path;
    int gpu_sock_fd = -1;
    std::atomic<bool> running{false};
    std::atomic<bool> gles_active{false};
    std::atomic<uint32_t> fps{0};
    std::atomic<uint64_t> gpu_cmds{0};
    std::mutex info_mu;
    std::string gpu_renderer = "Software Fallback";
    std::string gpu_version = "CPU ANativeWindow";
    std::thread worker;
};

static int open_gpu_cmd_socket(const std::string& path) {
    if (path.empty() || path.size() >= sizeof(sockaddr_un::sun_path)) return -1;
    unlink(path.c_str());
    int fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path, path.c_str(), path.size() + 1);
    if (bind(fd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    chmod(path.c_str(), 0666);
    return fd;
}

static void software_presenter_loop(SurfacePresenter* ctx) {
    uint32_t last_seq = 0xFFFFFFFFu;
    const auto* hdr = reinterpret_cast<const ParadoxFbHeader*>(ctx->shm_base);
    const uint8_t* pixels = ctx->shm_base + PARADOX_FB_HEADER_SIZE;

    while (ctx->running.load(std::memory_order_acquire)) {
        if (hdr->magic == PARADOX_FB_MAGIC && hdr->width > 0 && hdr->height > 0) {
            uint32_t seq = __atomic_load_n(&hdr->frame_seq, __ATOMIC_ACQUIRE);
            if (seq != last_seq) {
                uint32_t w = hdr->width;
                uint32_t h = hdr->height;
                uint32_t stride = hdr->stride ? hdr->stride : (w * 4u);
                size_t needed = PARADOX_FB_HEADER_SIZE + static_cast<size_t>(stride) * h;

                if (needed <= ctx->shm_size) {
                    ANativeWindow_setBuffersGeometry(
                        ctx->window, static_cast<int32_t>(w), static_cast<int32_t>(h), WINDOW_FORMAT_RGBA_8888);
                    ANativeWindow_Buffer buf{};
                    if (ANativeWindow_lock(ctx->window, &buf, nullptr) == 0) {
                        uint8_t* dst = static_cast<uint8_t*>(buf.bits);
                        const uint32_t copy_rows = (static_cast<uint32_t>(buf.height) < h)
                            ? static_cast<uint32_t>(buf.height) : h;
                        const uint32_t copy_bytes = ((static_cast<uint32_t>(buf.width) < w)
                            ? static_cast<uint32_t>(buf.width) : w) * 4u;
                        const size_t dst_stride = static_cast<size_t>(buf.stride) * 4u;
                        for (uint32_t y = 0; y < copy_rows; ++y) {
                            memcpy(dst + y * dst_stride, pixels + static_cast<size_t>(y) * stride, copy_bytes);
                        }
                        ANativeWindow_unlockAndPost(ctx->window);
                        last_seq = seq;
                    }
                }
            }
        }
        usleep(16000);
    }
}

static void presenter_loop(SurfacePresenter* ctx) {
    // Bind host-side GPU command stream listener (/dev/socket/paradox_gpu inside guest)
    if (!ctx->gpu_sock_path.empty()) {
        ctx->gpu_sock_fd = open_gpu_cmd_socket(ctx->gpu_sock_path);
    }

    // Initialize real hardware EGL 1.4 + OpenGL ES 3.0 context on ANativeWindow
    EGLDisplay dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    EGLConfig cfg = nullptr;
    EGLContext egl_ctx = EGL_NO_CONTEXT;
    EGLSurface egl_surf = EGL_NO_SURFACE;
    bool egl_ok = false;

    if (dpy != EGL_NO_DISPLAY && eglInitialize(dpy, nullptr, nullptr) == EGL_TRUE) {
        const EGLint cfg_attribs[] = {
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL_RED_SIZE, 8,
            EGL_GREEN_SIZE, 8,
            EGL_BLUE_SIZE, 8,
            EGL_ALPHA_SIZE, 8,
            EGL_DEPTH_SIZE, 16,
            EGL_NONE,
        };
        EGLint num_cfg = 0;
        if (eglChooseConfig(dpy, cfg_attribs, &cfg, 1, &num_cfg) == EGL_TRUE && num_cfg > 0) {
            const EGLint ctx_attribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
            egl_ctx = eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, ctx_attribs);
            if (egl_ctx != EGL_NO_CONTEXT) {
                egl_surf = eglCreateWindowSurface(dpy, cfg, ctx->window, nullptr);
                if (egl_surf != EGL_NO_SURFACE && eglMakeCurrent(dpy, egl_surf, egl_surf, egl_ctx) == EGL_TRUE) {
                    egl_ok = true;
                }
            }
        }
    }

    if (!egl_ok) {
        LOGE("Hardware EGL/GLES3 init failed; falling back to software ANativeWindow presenter");
        if (egl_surf != EGL_NO_SURFACE) eglDestroySurface(dpy, egl_surf);
        if (egl_ctx != EGL_NO_CONTEXT) eglDestroyContext(dpy, egl_ctx);
        if (dpy != EGL_NO_DISPLAY) eglTerminate(dpy);
        software_presenter_loop(ctx);
        return;
    }

    eglSwapInterval(dpy, 1);

    const char* gl_vendor = reinterpret_cast<const char*>(glGetString(GL_VENDOR));
    const char* gl_renderer = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
    const char* gl_version = reinterpret_cast<const char*>(glGetString(GL_VERSION));
    {
        std::lock_guard<std::mutex> lk(ctx->info_mu);
        ctx->gpu_renderer = gl_renderer ? gl_renderer : (gl_vendor ? gl_vendor : "OpenGL ES 3.0 GPU");
        ctx->gpu_version = gl_version ? gl_version : "OpenGL ES 3.0";
    }
    ctx->gles_active.store(true, std::memory_order_release);
    LOGI("Hardware EGL/GLES3 Bridge Active: %s | %s", ctx->gpu_renderer.c_str(), ctx->gpu_version.c_str());

    GLuint quad_prog = link_program(kQuadVS, kQuadFS);
    GLuint cube_prog = link_program(kCubeVS, kCubeFS);
    if (!quad_prog || !cube_prog) {
        LOGE("GLES3 shader compilation failed; falling back to software presenter");
        if (quad_prog) glDeleteProgram(quad_prog);
        if (cube_prog) glDeleteProgram(cube_prog);
        eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(dpy, egl_surf);
        eglDestroyContext(dpy, egl_ctx);
        eglTerminate(dpy);
        ctx->gles_active.store(false, std::memory_order_release);
        software_presenter_loop(ctx);
        return;
    }

    // Full-screen quad VAO/VBO (flip V because guest fb0 is top-down RGBA)
    static const float kQuadVerts[] = {
        -1.0f, -1.0f, 0.0f, 1.0f,
         1.0f, -1.0f, 1.0f, 1.0f,
        -1.0f,  1.0f, 0.0f, 0.0f,
         1.0f,  1.0f, 1.0f, 0.0f,
    };
    GLuint quad_vao = 0, quad_vbo = 0;
    glGenVertexArrays(1, &quad_vao);
    glGenBuffers(1, &quad_vbo);
    glBindVertexArray(quad_vao);
    glBindBuffer(GL_ARRAY_BUFFER, quad_vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof(kQuadVerts), kQuadVerts, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<void*>(0));
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), reinterpret_cast<void*>(2 * sizeof(float)));

    GLuint cube_vao = 0, cube_vbo = 0;
    glGenVertexArrays(1, &cube_vao);
    glGenBuffers(1, &cube_vbo);
    glBindVertexArray(cube_vao);
    glBindBuffer(GL_ARRAY_BUFFER, cube_vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof(kCubeVerts), kCubeVerts, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, 6 * sizeof(float), reinterpret_cast<void*>(0));
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 3, GL_FLOAT, GL_FALSE, 6 * sizeof(float), reinterpret_cast<void*>(3 * sizeof(float)));
    glBindVertexArray(0);

    GLuint fb_tex = 0;
    glGenTextures(1, &fb_tex);
    glBindTexture(GL_TEXTURE_2D, fb_tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

    GLint loc_uTex = glGetUniformLocation(quad_prog, "uTex");
    GLint loc_uMvp = glGetUniformLocation(cube_prog, "uMvp");
    GLint loc_uTime = glGetUniformLocation(cube_prog, "uTime");

    uint32_t tex_w = 0, tex_h = 0;
    uint32_t last_seq = 0xFFFFFFFFu;
    const auto* hdr = reinterpret_cast<const ParadoxFbHeader*>(ctx->shm_base);
    const uint8_t* pixels = ctx->shm_base + PARADOX_FB_HEADER_SIZE;

    ParadoxGpuCmd active_gpu{};
    active_gpu.flags = 0;
    uint64_t fps_window_start = now_ms();
    uint32_t fps_frames = 0;

    while (ctx->running.load(std::memory_order_acquire)) {
        // Drain latest GPU command packets sent from guest SurfaceFlinger (/dev/socket/paradox_gpu)
        bool got_gpu_cmd = false;
        if (ctx->gpu_sock_fd >= 0) {
            ParadoxGpuCmd cmd{};
            while (recv(ctx->gpu_sock_fd, &cmd, sizeof(cmd), MSG_DONTWAIT) == static_cast<ssize_t>(sizeof(cmd))) {
                if (cmd.magic == PARADOX_GPU_MAGIC) {
                    active_gpu = cmd;
                    got_gpu_cmd = true;
                    ctx->gpu_cmds.fetch_add(1, std::memory_order_relaxed);
                }
            }
        }

        bool need_draw = got_gpu_cmd;
        uint32_t guest_w = 540, guest_h = 960;

        if (hdr->magic == PARADOX_FB_MAGIC && hdr->width > 0 && hdr->height > 0) {
            guest_w = hdr->width;
            guest_h = hdr->height;
            uint32_t seq = __atomic_load_n(&hdr->frame_seq, __ATOMIC_ACQUIRE);
            if (seq != last_seq) {
                uint32_t stride = hdr->stride ? hdr->stride : (guest_w * 4u);
                size_t needed = PARADOX_FB_HEADER_SIZE + static_cast<size_t>(stride) * guest_h;
                if (needed <= ctx->shm_size && stride == guest_w * 4u) {
                    glBindTexture(GL_TEXTURE_2D, fb_tex);
                    if (tex_w != guest_w || tex_h != guest_h) {
                        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
                        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, static_cast<GLsizei>(guest_w),
                                     static_cast<GLsizei>(guest_h), 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
                        tex_w = guest_w;
                        tex_h = guest_h;
                    } else {
                        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, static_cast<GLsizei>(guest_w),
                                        static_cast<GLsizei>(guest_h), GL_RGBA, GL_UNSIGNED_BYTE, pixels);
                    }
                    last_seq = seq;
                    need_draw = true;
                }
            }
        }

        bool gpu_3d_enabled = (active_gpu.flags & PARADOX_GPU_FLAG_ENABLE) != 0;
        if (gpu_3d_enabled) need_draw = true;

        if (need_draw && tex_w > 0 && tex_h > 0) {
            EGLint surf_w = 0, surf_h = 0;
            eglQuerySurface(dpy, egl_surf, EGL_WIDTH, &surf_w);
            eglQuerySurface(dpy, egl_surf, EGL_HEIGHT, &surf_h);
            if (surf_w > 0 && surf_h > 0) {
                // Pass 1: Composite guest SurfaceFlinger framebuffer texture
                glDisable(GL_SCISSOR_TEST);
                glDisable(GL_DEPTH_TEST);
                glViewport(0, 0, surf_w, surf_h);
                glClearColor(0.05f, 0.07f, 0.09f, 1.0f);
                glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);

                glUseProgram(quad_prog);
                glActiveTexture(GL_TEXTURE0);
                glBindTexture(GL_TEXTURE_2D, fb_tex);
                glUniform1i(loc_uTex, 0);
                glBindVertexArray(quad_vao);
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);

                // Pass 2: Guest-driven hardware OpenGL ES 3.0 3D cube viewport!
                if (gpu_3d_enabled && active_gpu.vp_w > 16 && active_gpu.vp_h > 16) {
                    const float sx = static_cast<float>(surf_w) / static_cast<float>(guest_w);
                    const float sy = static_cast<float>(surf_h) / static_cast<float>(guest_h);
                    const GLint vx = static_cast<GLint>(active_gpu.vp_x * sx);
                    const GLint vw = static_cast<GLint>(active_gpu.vp_w * sx);
                    const GLint vh = static_cast<GLint>(active_gpu.vp_h * sy);
                    // OpenGL Y=0 is bottom; guest fb0 Y=0 is top
                    const GLint vy = surf_h - static_cast<GLint>((active_gpu.vp_y + active_gpu.vp_h) * sy);

                    glEnable(GL_SCISSOR_TEST);
                    glScissor(vx, vy, vw, vh);
                    glViewport(vx, vy, vw, vh);
                    glClearColor(0.04f, 0.08f, 0.14f, 1.0f);
                    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);

                    glEnable(GL_DEPTH_TEST);
                    glEnable(GL_CULL_FACE);
                    glUseProgram(cube_prog);
                    float mvp[16];
                    build_cube_mvp(mvp, static_cast<float>(vw) / static_cast<float>(vh > 0 ? vh : 1),
                                   active_gpu.angle_x, active_gpu.angle_y);
                    glUniformMatrix4fv(loc_uMvp, 1, GL_FALSE, mvp);
                    glUniform1f(loc_uTime, active_gpu.time_sec);
                    glBindVertexArray(cube_vao);
                    glDrawArrays(GL_TRIANGLES, 0, 36);
                    glDisable(GL_CULL_FACE);
                    glDisable(GL_DEPTH_TEST);
                    glDisable(GL_SCISSOR_TEST);
                }

                glBindVertexArray(0);
                eglSwapBuffers(dpy, egl_surf);

                ++fps_frames;
                uint64_t now = now_ms();
                if (now - fps_window_start >= 1000ULL) {
                    ctx->fps.store(fps_frames, std::memory_order_relaxed);
                    fps_frames = 0;
                    fps_window_start = now;
                }
            }
        } else {
            usleep(12000);
        }
    }

    glDeleteTextures(1, &fb_tex);
    glDeleteBuffers(1, &quad_vbo);
    glDeleteVertexArrays(1, &quad_vao);
    glDeleteBuffers(1, &cube_vbo);
    glDeleteVertexArrays(1, &cube_vao);
    glDeleteProgram(quad_prog);
    glDeleteProgram(cube_prog);
    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(dpy, egl_surf);
    eglDestroyContext(dpy, egl_ctx);
    eglTerminate(dpy);
}

std::string jstring_to_std(JNIEnv* env, jstring js) {
    if (!js) return {};
    const char* c = env->GetStringUTFChars(js, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(js, c);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_paradox_vm_engine_VmFramebufferBridge_nativeInitFramebuffer(
    JNIEnv* env,
    jobject,
    jstring jShmPath,
    jint width,
    jint height
) {
    if (width <= 0 || height <= 0 || width > 2560 || height > 2560) return JNI_FALSE;
    std::string path = jstring_to_std(env, jShmPath);
    if (path.empty()) return JNI_FALSE;

    const size_t stride = static_cast<size_t>(width) * 4u;
    const size_t total_size = PARADOX_FB_HEADER_SIZE + stride * static_cast<size_t>(height);

    int fd = open(path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd < 0) {
        LOGE("initFramebuffer open(%s) failed: %s", path.c_str(), strerror(errno));
        return JNI_FALSE;
    }
    if (ftruncate(fd, static_cast<off_t>(total_size)) != 0) {
        LOGE("initFramebuffer ftruncate failed: %s", strerror(errno));
        close(fd);
        return JNI_FALSE;
    }

    void* mem = mmap(nullptr, total_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    close(fd);
    if (mem == MAP_FAILED) {
        LOGE("initFramebuffer mmap failed: %s", strerror(errno));
        return JNI_FALSE;
    }

    memset(mem, 0, total_size);
    auto* hdr = static_cast<ParadoxFbHeader*>(mem);
    hdr->magic = PARADOX_FB_MAGIC;
    hdr->version = PARADOX_FB_VERSION;
    hdr->width = static_cast<uint32_t>(width);
    hdr->height = static_cast<uint32_t>(height);
    hdr->stride = static_cast<uint32_t>(stride);
    hdr->format = 1;
    hdr->frame_seq = 0;
    hdr->guest_pid = 0;
    hdr->guest_uid = 0;
    hdr->flags = 0;

    uint32_t* px = reinterpret_cast<uint32_t*>(static_cast<uint8_t*>(mem) + PARADOX_FB_HEADER_SIZE);
    const size_t pixel_count = static_cast<size_t>(width) * static_cast<size_t>(height);
    const uint32_t bg = 0xFF17110Du;
    for (size_t i = 0; i < pixel_count; ++i) px[i] = bg;
    __atomic_store_n(&hdr->frame_seq, 1u, __ATOMIC_RELEASE);

    munmap(mem, total_size);
    LOGI("Initialized shm framebuffer %s (%dx%d, %zu bytes)", path.c_str(), width, height, total_size);
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL
Java_com_paradox_vm_engine_VmFramebufferBridge_nativeAttachSurface(
    JNIEnv* env,
    jobject,
    jobject surface,
    jstring jShmPath,
    jstring jGpuSockPath
) {
    if (!surface) return 0;
    std::string path = jstring_to_std(env, jShmPath);
    std::string gpu_sock = jstring_to_std(env, jGpuSockPath);
    if (path.empty()) return 0;

    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        LOGE("attachSurface open(%s) failed: %s", path.c_str(), strerror(errno));
        return 0;
    }
    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size < static_cast<off_t>(PARADOX_FB_HEADER_SIZE)) {
        close(fd);
        return 0;
    }
    void* mem = mmap(nullptr, static_cast<size_t>(st.st_size), PROT_READ, MAP_SHARED, fd, 0);
    if (mem == MAP_FAILED) {
        close(fd);
        return 0;
    }

    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (!window) {
        munmap(mem, static_cast<size_t>(st.st_size));
        close(fd);
        return 0;
    }

    auto* ctx = new SurfacePresenter();
    ctx->window = window;
    ctx->shm_fd = fd;
    ctx->shm_base = static_cast<uint8_t*>(mem);
    ctx->shm_size = static_cast<size_t>(st.st_size);
    ctx->gpu_sock_path = gpu_sock;
    ctx->running.store(true, std::memory_order_release);
    ctx->worker = std::thread(presenter_loop, ctx);
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_com_paradox_vm_engine_VmFramebufferBridge_nativeDetachSurface(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<SurfacePresenter*>(handle);
    ctx->running.store(false, std::memory_order_release);
    if (ctx->worker.joinable()) ctx->worker.join();
    if (ctx->gpu_sock_fd >= 0) close(ctx->gpu_sock_fd);
    if (!ctx->gpu_sock_path.empty()) unlink(ctx->gpu_sock_path.c_str());
    if (ctx->window) ANativeWindow_release(ctx->window);
    if (ctx->shm_base && ctx->shm_size > 0) munmap(ctx->shm_base, ctx->shm_size);
    if (ctx->shm_fd >= 0) close(ctx->shm_fd);
    delete ctx;
}

JNIEXPORT jboolean JNICALL
Java_com_paradox_vm_engine_VmFramebufferBridge_nativeSendInput(
    JNIEnv* env,
    jobject,
    jstring jInputSockPath,
    jint type,
    jint x,
    jint y,
    jint code
) {
    std::string sock_path = jstring_to_std(env, jInputSockPath);
    if (sock_path.empty() || sock_path.size() >= sizeof(sockaddr_un::sun_path)) return JNI_FALSE;

    int fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return JNI_FALSE;

    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path, sock_path.c_str(), sock_path.size() + 1);

    ParadoxInputEvent ev{};
    ev.magic = PARADOX_INPUT_MAGIC;
    ev.type = static_cast<uint32_t>(type);
    ev.x = static_cast<int32_t>(x);
    ev.y = static_cast<int32_t>(y);
    ev.code = static_cast<uint32_t>(code);
    ev.timestamp_ms = 0;

    ssize_t sent = sendto(fd, &ev, sizeof(ev), MSG_NOSIGNAL,
                          reinterpret_cast<const struct sockaddr*>(&addr), sizeof(addr));
    close(fd);
    return (sent == static_cast<ssize_t>(sizeof(ev))) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlongArray JNICALL
Java_com_paradox_vm_engine_VmFramebufferBridge_nativeReadTelemetry(
    JNIEnv* env,
    jobject,
    jstring jShmPath
) {
    jlong values[4] = {0, 0, 0, 0}; // frame_seq, guest_pid, guest_uid, flags
    std::string path = jstring_to_std(env, jShmPath);
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
        ParadoxFbHeader hdr{};
        if (pread(fd, &hdr, sizeof(hdr), 0) == static_cast<ssize_t>(sizeof(hdr)) &&
            hdr.magic == PARADOX_FB_MAGIC) {
            values[0] = static_cast<jlong>(hdr.frame_seq);
            values[1] = static_cast<jlong>(hdr.guest_pid);
            values[2] = static_cast<jlong>(hdr.guest_uid);
            values[3] = static_cast<jlong>(hdr.flags);
        }
        close(fd);
    }
    jlongArray out = env->NewLongArray(4);
    if (out) env->SetLongArrayRegion(out, 0, 4, values);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_paradox_vm_engine_VmFramebufferBridge_nativeGetPresenterInfo(
    JNIEnv* env,
    jobject,
    jlong handle
) {
    if (handle == 0) return env->NewStringUTF("gles_ok=0\nrenderer=Inactive\nversion=None\nfps=0\ngpu_cmds=0\n");
    auto* ctx = reinterpret_cast<SurfacePresenter*>(handle);
    std::string rend, ver;
    {
        std::lock_guard<std::mutex> lk(ctx->info_mu);
        rend = ctx->gpu_renderer;
        ver = ctx->gpu_version;
    }
    std::string out = "gles_ok=" + std::string(ctx->gles_active.load() ? "1" : "0") +
                      "\nrenderer=" + rend +
                      "\nversion=" + ver +
                      "\nfps=" + std::to_string(ctx->fps.load()) +
                      "\ngpu_cmds=" + std::to_string(ctx->gpu_cmds.load()) + "\n";
    return env->NewStringUTF(out.c_str());
}

// Headless EGL 1.4 / OpenGL ES 3.0 probe using a 1x1 PBuffer so Dashboard & Self-Test can verify
// real hardware GPU acceleration even before the Display SurfaceView is opened.
JNIEXPORT jstring JNICALL
Java_com_paradox_vm_engine_VmFramebufferBridge_nativeProbeEglGles3(
    JNIEnv* env,
    jobject
) {
    EGLDisplay dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (dpy == EGL_NO_DISPLAY || eglInitialize(dpy, nullptr, nullptr) != EGL_TRUE) {
        return env->NewStringUTF("gles3_ok=0\nerror=eglInitialize failed\n");
    }
    const EGLint cfg_attribs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_NONE,
    };
    EGLConfig cfg = nullptr;
    EGLint num_cfg = 0;
    if (eglChooseConfig(dpy, cfg_attribs, &cfg, 1, &num_cfg) != EGL_TRUE || num_cfg <= 0) {
        eglTerminate(dpy);
        return env->NewStringUTF("gles3_ok=0\nerror=no GLES3 EGLConfig\n");
    }
    const EGLint pb_attribs[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
    EGLSurface pb = eglCreatePbufferSurface(dpy, cfg, pb_attribs);
    const EGLint ctx_attribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    EGLContext ctx = eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, ctx_attribs);
    if (pb == EGL_NO_SURFACE || ctx == EGL_NO_CONTEXT || eglMakeCurrent(dpy, pb, pb, ctx) != EGL_TRUE) {
        if (pb != EGL_NO_SURFACE) eglDestroySurface(dpy, pb);
        if (ctx != EGL_NO_CONTEXT) eglDestroyContext(dpy, ctx);
        eglTerminate(dpy);
        return env->NewStringUTF("gles3_ok=0\nerror=eglMakeCurrent failed\n");
    }

    const char* vendor = reinterpret_cast<const char*>(glGetString(GL_VENDOR));
    const char* renderer = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
    const char* version = reinterpret_cast<const char*>(glGetString(GL_VERSION));
    std::string out = "gles3_ok=1\nvendor=" + std::string(vendor ? vendor : "unknown") +
                      "\nrenderer=" + std::string(renderer ? renderer : "unknown") +
                      "\nversion=" + std::string(version ? version : "OpenGL ES 3.0") + "\n";

    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(dpy, pb);
    eglDestroyContext(dpy, ctx);
    eglTerminate(dpy);
    return env->NewStringUTF(out.c_str());
}

} // extern "C"
