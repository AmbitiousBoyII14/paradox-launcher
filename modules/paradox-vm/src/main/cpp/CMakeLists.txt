cmake_minimum_required(VERSION 3.22.1)

project("paradox_vm" VERSION 1.0.0 LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# 1. Standalone PIE executable packaged as libparadox_vmd.so inside jniLibs/<abi>/
#    so Android 10-15 extracts it to nativeLibraryDir (W^X executable) and allows
#    Paradox RootCore (libsu uid 0) or rootless ptrace runtime execution.
add_executable(paradox_vmd
    paradox_vmd.cpp
)
set_target_properties(paradox_vmd PROPERTIES
    PREFIX "lib"
    OUTPUT_NAME "paradox_vmd"
    SUFFIX ".so"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
)
target_compile_options(paradox_vmd PRIVATE
    -Wall -Wextra -Wno-unused-parameter -fPIE -fstack-protector-strong
)
target_link_options(paradox_vmd PRIVATE -pie)
find_library(log-lib log)
target_link_libraries(paradox_vmd PRIVATE ${log-lib})

# 2. Clean-room anonymous ELF64 loader packaged as libparadox_loader.so inside jniLibs/<abi>/
#    so rootless guests execute ELF64 binaries without triggering Android 10-15 W^X app_data_file denies.
add_executable(paradox_loader
    paradox_loader.cpp
)
set_target_properties(paradox_loader PROPERTIES
    PREFIX "lib"
    OUTPUT_NAME "paradox_loader"
    SUFFIX ".so"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
)
target_compile_options(paradox_loader PRIVATE
    -Wall -Wextra -Wno-unused-parameter -fPIE -fstack-protector-strong
)
target_link_options(paradox_loader PRIVATE -pie)

# 3. In-process JNI library for hardware capability queries and ANativeWindow
#    framebuffer blitting from the guest shared-memory framebuffer.
add_library(paradox_vm_jni SHARED
    paradox_vm_jni.cpp
)
# Ensure AGP's CMake/Ninja build always builds both PIE binaries alongside paradox_vm_jni
add_dependencies(paradox_vm_jni paradox_vmd paradox_loader)

target_compile_options(paradox_vm_jni PRIVATE
    -Wall -Wextra -Wno-unused-parameter -fstack-protector-strong
)
find_library(android-lib android)
target_link_libraries(paradox_vm_jni PRIVATE
    ${log-lib}
    ${android-lib}
)
