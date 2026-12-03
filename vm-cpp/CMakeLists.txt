cmake_minimum_required(VERSION 3.22.1)
project(paradox_vm_native C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

# 1. libparadox_vmd.so — Rootless ARM64/x86_64 ptrace container hypervisor (PIE executable)
add_executable(paradox_vmd paradox_vmd.cpp)
set_target_properties(paradox_vmd PROPERTIES
    PREFIX "lib"
    SUFFIX ".so"
    OUTPUT_NAME "paradox_vmd"
)
target_compile_options(paradox_vmd PRIVATE -O2 -fPIE -Wall -Wextra -Werror)
target_link_options(paradox_vmd PRIVATE -fPIE -pie)

# 2. libparadox_loader.so — W^X-safe anonymous ELF64 loader (PIE executable)
add_executable(paradox_loader paradox_loader.cpp)
set_target_properties(paradox_loader PROPERTIES
    PREFIX "lib"
    SUFFIX ".so"
    OUTPUT_NAME "paradox_loader"
)
target_compile_options(paradox_loader PRIVATE -O2 -fPIE -Wall -Wextra -Werror)
target_link_options(paradox_loader PRIVATE -fPIE -pie)

# 3. libparadox_vbinderd.so — Clean-room userspace Binder IPC broker daemon (PIE executable)
add_executable(paradox_vbinderd paradox_vbinderd.cpp)
set_target_properties(paradox_vbinderd PROPERTIES
    PREFIX "lib"
    SUFFIX ".so"
    OUTPUT_NAME "paradox_vbinderd"
)
target_compile_options(paradox_vbinderd PRIVATE -O2 -fPIE -Wall -Wextra -Werror)
target_link_options(paradox_vbinderd PRIVATE -fPIE -pie)

# 4. libparadox_guest_fb.so — Zero-dependency (-nostdlib, ET_EXEC) guest ARM64/ARM32/x86_64 framebuffer compositor
#    Has NO PT_INTERP, NO libc.so, and ZERO dynamic relocations so it runs identically inside Alpine, AOSP, or minimal rootfs!
set(PARADOX_FREESTANDING_FLAGS -O2 -fno-pie -ffreestanding -fno-stack-protector -fno-builtin -Wall -Wextra -Werror)
if(ANDROID_ABI STREQUAL "armeabi-v7a")
    list(APPEND PARADOX_FREESTANDING_FLAGS -marm -fomit-frame-pointer)
endif()

add_executable(paradox_guest_fb paradox_guest_fb.c)
set_target_properties(paradox_guest_fb PROPERTIES
    PREFIX "lib"
    SUFFIX ".so"
    OUTPUT_NAME "paradox_guest_fb"
)
target_compile_options(paradox_guest_fb PRIVATE ${PARADOX_FREESTANDING_FLAGS})
target_link_options(paradox_guest_fb PRIVATE
    -nostdlib -static -no-pie -Wl,-T,${CMAKE_CURRENT_SOURCE_DIR}/paradox_guest_fb.ld -Wl,--build-id=none -Wl,-e,_start
)

# 5. libparadox_servicemgr.so — Zero-dependency (-nostdlib, ET_EXEC) guest Android Binder Handle 0 ServiceManager
#    Implements real /dev/binder kernel ABI v8 ioctl(BINDER_SET_CONTEXT_MGR + BINDER_WRITE_READ) server & client
add_executable(paradox_servicemgr paradox_servicemgr.c)
set_target_properties(paradox_servicemgr PROPERTIES
    PREFIX "lib"
    SUFFIX ".so"
    OUTPUT_NAME "paradox_servicemgr"
)
target_compile_options(paradox_servicemgr PRIVATE ${PARADOX_FREESTANDING_FLAGS})
target_link_options(paradox_servicemgr PRIVATE
    -nostdlib -static -no-pie -Wl,-T,${CMAKE_CURRENT_SOURCE_DIR}/paradox_servicemgr.ld -Wl,--build-id=none -Wl,-e,_start
)

# 6. libparadox_system_server.so — Zero-dependency (-nostdlib, ET_EXEC) guest Android system_server + zygote
#    Registers activity, package, window, power, and zygote with Handle 0 ServiceManager over real /dev/binder ioctl(),
#    handles am/pm/wm/dumpsys Binder RPCs, and forks real guest child processes via SYS_CLONE
add_executable(paradox_system_server paradox_system_server.c)
set_target_properties(paradox_system_server PROPERTIES
    PREFIX "lib"
    SUFFIX ".so"
    OUTPUT_NAME "paradox_system_server"
)
target_compile_options(paradox_system_server PRIVATE ${PARADOX_FREESTANDING_FLAGS})
target_link_options(paradox_system_server PRIVATE
    -nostdlib -static -no-pie -Wl,-T,${CMAKE_CURRENT_SOURCE_DIR}/paradox_system_server.ld -Wl,--build-id=none -Wl,-e,_start
)

# 7. libparadox_fbbridge.so — Hardware EGL 1.4 / OpenGL ES 3.0 GPU Render Bridge + SurfaceView presenter & input bridge
add_library(paradox_fbbridge SHARED paradox_fbbridge.cpp)
target_compile_options(paradox_fbbridge PRIVATE -O2 -Wall -Wextra -Werror)
target_link_libraries(paradox_fbbridge PRIVATE android EGL GLESv3 log)

# 8. libparadox_su.so — Rootless Virtual-Root Multi-Call Binary (su / sudo / id / whoami -> uid=0)
add_executable(paradox_su paradox_su.c)
set_target_properties(paradox_su PROPERTIES
    PREFIX "lib"
    SUFFIX ".so"
    OUTPUT_NAME "paradox_su"
)
target_compile_options(paradox_su PRIVATE -O2 -fPIE -Wall -Wextra -Werror)
target_link_options(paradox_su PRIVATE -fPIE -pie)

# 9. libparadox_io.so — Zero-dependency ELF GOT/PLT Native I/O Path Virtualizer (W^X / PAC / BTI safe)
add_library(paradox_io SHARED paradox_io.cpp)
target_compile_options(paradox_io PRIVATE -O2 -Wall -Wextra -Werror)
target_link_libraries(paradox_io PRIVATE log dl)
