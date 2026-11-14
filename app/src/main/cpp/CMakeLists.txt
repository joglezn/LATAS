# NOTE: This file is intentionally unused.
# The native libraries are built as two standalone CMake projects
# (llama_subproject/ and whisper_subproject/) orchestrated directly from
# app/build.gradle.kts, because both vendored trees bundle their own copy of
# ggml with colliding CMake target names and cannot share one CMake project.
# The Gradle tasks copy the resulting .so files into a jniLibs source dir so
# AGP packages them into the APK.

cmake_minimum_required(VERSION 3.22.1)
project("latas_native_unused")

set(LLAMA_SO_PATH "${CMAKE_CURRENT_BINARY_DIR}/llama_build/liblatas_llama.so")
set(WHISPER_SO_PATH "${CMAKE_CURRENT_BINARY_DIR}/whisper_build/liblatas_whisper.so")

set(SUBPROJECT_CMAKE_ARGS
    -G${CMAKE_GENERATOR}
    -DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM}
    -DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}
    -DCMAKE_AR=${CMAKE_AR}
    -DANDROID_ABI=${ANDROID_ABI}
    -DANDROID_PLATFORM=${ANDROID_PLATFORM}
    -DANDROID_STL=${ANDROID_STL}
    -DCMAKE_BUILD_TYPE=${CMAKE_BUILD_TYPE}
)

ExternalProject_Add(latas_llama_ext
    SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/llama_subproject"
    BINARY_DIR "${CMAKE_CURRENT_BINARY_DIR}/llama_build"
    CMAKE_ARGS ${SUBPROJECT_CMAKE_ARGS}
    INSTALL_COMMAND ""
    BUILD_BYPRODUCTS "${LLAMA_SO_PATH}"
)

ExternalProject_Add(latas_whisper_ext
    SOURCE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/whisper_subproject"
    BINARY_DIR "${CMAKE_CURRENT_BINARY_DIR}/whisper_build"
    CMAKE_ARGS ${SUBPROJECT_CMAKE_ARGS}
    INSTALL_COMMAND ""
    BUILD_BYPRODUCTS "${WHISPER_SO_PATH}"
)

add_library(latas_llama UNKNOWN IMPORTED)
set_target_properties(latas_llama PROPERTIES IMPORTED_LOCATION "${LLAMA_SO_PATH}")
add_dependencies(latas_llama latas_llama_ext)

add_library(latas_whisper UNKNOWN IMPORTED)
set_target_properties(latas_whisper PROPERTIES IMPORTED_LOCATION "${WHISPER_SO_PATH}")
add_dependencies(latas_whisper latas_whisper_ext)
