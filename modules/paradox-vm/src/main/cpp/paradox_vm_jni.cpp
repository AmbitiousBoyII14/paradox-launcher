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
 */

#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <jni.h>
#include <memory>
#include <mutex>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>

namespace {

constexpr const char* kTag = "ParadoxVmJni";

class SurfaceRenderer {
public:
    SurfaceRenderer(std::string fb_path, int width, int height)
        : fb_path_(std::move(fb_path)), width_(width), height_(height) {}

    ~SurfaceRenderer() {
        stop();
        set_window(nullptr);
    }

    void set_window(ANativeWindow* window) {
        std::lock_guard<std::mutex> lock(mu_);
        if (window_) {
            ANativeWindow_release(window_);
            window_ = nullptr;
        }
        if (window) {
            ANativeWindow_acquire(window);
            ANativeWindow_setBuffersGeometry(window, width_, height_, WINDOW_FORMAT_RGBA_8888);
            window_ = window;
        }
    }

    bool start() {
        if (running_.exchange(true)) return true;
        worker_ = std::thread([this]() { render_loop(); });
        return true;
    }

    void stop() {
        if (!running_.exchange(false)) return;
        if (worker_.joinable()) worker_.join();
        close_fb();
    }

private:
    bool open_fb_if_needed() {
        if (fb_map_ != nullptr) return true;
        int fd = open(fb_path_.c_str(), O_RDONLY | O_CLOEXEC);
        if (fd < 0) return false;
        struct stat st{};
        const size_t expected = static_cast<size_t>(width_) * static_cast<size_t>(height_) * 4ULL;
        if (fstat(fd, &st) != 0 || static_cast<size_t>(st.st_size) < expected) {
            close(fd);
            return false;
        }
        void* map = mmap(nullptr, expected, PROT_READ, MAP_SHARED, fd, 0);
        if (map == MAP_FAILED) {
            close(fd);
            return false;
        }
        fb_fd_ = fd;
        fb_map_ = static_cast<const uint8_t*>(map);
        fb_bytes_ = expected;
        return true;
    }

    void close_fb() {
        if (fb_map_ != nullptr) {
            munmap(const_cast<uint8_t*>(fb_map_), fb_bytes_);
            fb_map_ = nullptr;
            fb_bytes_ = 0;
        }
        if (fb_fd_ >= 0) {
            close(fb_fd_);
            fb_fd_ = -1;
        }
    }

    void render_loop() {
        const size_t row_bytes = static_cast<size_t>(width_) * 4ULL;
        while (running_.load()) {
            if (open_fb_if_needed()) {
                std::lock_guard<std::mutex> lock(mu_);
                if (window_) {
                    ANativeWindow_Buffer buf{};
                    if (ANativeWindow_lock(window_, &buf, nullptr) == 0) {
                        uint8_t* dst = static_cast<uint8_t*>(buf.bits);
                        const int copy_h = buf.height < height_ ? buf.height : height_;
                        const size_t copy_w_bytes = static_cast<size_t>(buf.width < width_ ? buf.width : width_) * 4ULL;
                        const size_t dst_stride = static_cast<size_t>(buf.stride) * 4ULL;
                        for (int y = 0; y < copy_h; ++y) {
                            memcpy(dst + y * dst_stride, fb_map_ + y * row_bytes, copy_w_bytes);
                        }
                        ANativeWindow_unlockAndPost(window_);
                    }
                }
            }
            // ~30 fps pacing keeps CPU & memory overhead minimal on 4 GB RAM devices
            std::this_thread::sleep_for(std::chrono::milliseconds(33));
        }
    }

    std::string fb_path_;
    int width_;
    int height_;
    std::mutex mu_;
    ANativeWindow* window_ = nullptr;
    int fb_fd_ = -1;
    const uint8_t* fb_map_ = nullptr;
    size_t fb_bytes_ = 0;
    std::atomic<bool> running_{false};
    std::thread worker_;
};

std::mutex g_renderers_mu;
std::unordered_map<std::string, std::unique_ptr<SurfaceRenderer>> g_renderers;

std::string j2s(JNIEnv* env, jstring js) {
    if (!js) return {};
    const char* chars = env->GetStringUTFChars(js, nullptr);
    std::string out(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(js, chars);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_app_lawnchair_paradox_vm_nativebridge_ParadoxVmJni_getNativeEngineVersion(JNIEnv* env, jobject) {
    return env->NewStringUTF("paradox-vm-native/1.0.0");
}

JNIEXPORT jboolean JNICALL
Java_app_lawnchair_paradox_vm_nativebridge_ParadoxVmJni_attachFramebufferSurface(
        JNIEnv* env,
        jobject,
        jstring j_instance_id,
        jstring j_fb_path,
        jint width,
        jint height,
        jobject surface) {
    if (!surface) return JNI_FALSE;
    ANativeWindow* win = ANativeWindow_fromSurface(env, surface);
    if (!win) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "ANativeWindow_fromSurface returned null");
        return JNI_FALSE;
    }
    const std::string id = j2s(env, j_instance_id);
    const std::string fb = j2s(env, j_fb_path);

    std::lock_guard<std::mutex> lock(g_renderers_mu);
    auto renderer = std::make_unique<SurfaceRenderer>(fb, static_cast<int>(width), static_cast<int>(height));
    renderer->set_window(win);
    ANativeWindow_release(win);
    renderer->start();
    g_renderers[id] = std::move(renderer);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_app_lawnchair_paradox_vm_nativebridge_ParadoxVmJni_detachFramebufferSurface(
        JNIEnv* env,
        jobject,
        jstring j_instance_id) {
    const std::string id = j2s(env, j_instance_id);
    std::lock_guard<std::mutex> lock(g_renderers_mu);
    g_renderers.erase(id);
}

} // extern "C"
