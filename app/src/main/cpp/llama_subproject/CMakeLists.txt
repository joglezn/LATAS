cmake_minimum_required(VERSION 3.22.1)
project("latas_llama_sub")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
# Static archives are linked into a shared JNI library.
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Vendored llama.cpp release. v1.0.0 (b12359) is needed for current model
# architectures such as Qwen3-VL and Gemma 4; the previous b5650 snapshot
# rejected them with "unknown model architecture" and the server never started.
set(LATAS_LLAMA_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../llama.cpp-1.0.0")

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
# Target modern phones (Cortex-A710/X3 and newer: Snapdragon 8 Gen 2+, Dimensity 9200+,
# Tensor G3+, Exynos 2400). dotprod + fp16 + i8mm enable the fast int8 kernels and
# Q4 weight repacking. SVE is left off: Qualcomm disables it on its cores.
# LlamaApiClient checks these features at runtime before loading the library.
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16+i8mm" CACHE STRING "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_UI OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS OFF CACHE BOOL "" FORCE)
set(LLAMA_ALL_WARNINGS OFF CACHE BOOL "" FORCE)
# Build only the multimodal (vision) library from tools/.
set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE)
set(MTMD_VIDEO OFF CACHE BOOL "" FORCE)

# OpenCL (Adreno GPU) backend. The NDK ships no OpenCL, so a stub libOpenCL.so is built from the
# Khronos ICD loader only to link against. It is not packaged: at run time the phone's own
# libOpenCL.so is used (declared in the manifest with uses-native-library).
set(LATAS_OPENCL_HEADERS "${CMAKE_CURRENT_SOURCE_DIR}/../opencl_deps/OpenCL-Headers")
set(OPENCL_ICD_LOADER_HEADERS_DIR "${LATAS_OPENCL_HEADERS}" CACHE PATH "" FORCE)
set(OPENCL_ICD_LOADER_BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(OPENCL_ICD_LOADER_BUILD_TESTING OFF CACHE BOOL "" FORCE)
add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/../opencl_deps/OpenCL-ICD-Loader" opencl_icd)
# Android has libOpenCL.so, not libOpenCL.so.1. The stub's symbol-export script is dropped:
# its path is passed unquoted and this project path contains spaces.
set_target_properties(OpenCL PROPERTIES VERSION "" SOVERSION "" LINK_FLAGS "")

set(OpenCL_LIBRARIES OpenCL CACHE STRING "" FORCE)
set(OpenCL_INCLUDE_DIRS "${LATAS_OPENCL_HEADERS}" CACHE PATH "" FORCE)
set(GGML_OPENCL ON CACHE BOOL "" FORCE)
set(GGML_OPENCL_EMBED_KERNELS ON CACHE BOOL "" FORCE)
set(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE BOOL "" FORCE)

# NPU (Hexagon) backend for the text model. Optional: needs the Qualcomm Hexagon SDK
# (6.4+, e.g. 6.7.0.0) on the build machine, passed as -DHEXAGON_SDK_ROOT=<...>. It also
# builds the NPU-side kernels (libggml-htp-v73..v85.so) with the SDK's Hexagon compiler,
# which runs on Linux x86-64 (or a Linux container / WSL). Gradle copies them into the APK.
set(HEXAGON_SDK_ROOT "" CACHE PATH "Qualcomm Hexagon SDK root; empty = no NPU backend")
if(HEXAGON_SDK_ROOT AND EXISTS "${HEXAGON_SDK_ROOT}/hexagon_sdk.json")
    message(STATUS "LATAS: Hexagon NPU backend enabled (SDK at ${HEXAGON_SDK_ROOT})")
    set(GGML_HEXAGON ON CACHE BOOL "" FORCE)
    # The SDK's hexagon_fun.cmake (included by ggml-hexagon for the Android host side) reads
    # this; llama.cpp's own Snapdragon preset sets the same value.
    set(PREBUILT_LIB_DIR "android_aarch64" CACHE STRING "" FORCE)
    # Do not register the Hexagon backend at start-up (see ggml-backend-reg.cpp); the app does it on demand.
    add_compile_definitions(GGML_HEXAGON_LAZY_REGISTER)
    set(LATAS_HEXAGON ON)
else()
    message(STATUS "LATAS: Hexagon NPU backend disabled (HEXAGON_SDK_ROOT not set)")
    set(GGML_HEXAGON OFF CACHE BOOL "" FORCE)
    set(LATAS_HEXAGON OFF)
endif()

add_subdirectory("${LATAS_LLAMA_DIR}" llama_local_bin)

find_library(log-lib log)

add_library(latas_llama SHARED
    llama_engine.cpp
    ../llama_jni.cpp
)

target_include_directories(latas_llama PRIVATE
    "${LATAS_LLAMA_DIR}/include"
    "${LATAS_LLAMA_DIR}/ggml/include"
    "${LATAS_LLAMA_DIR}/tools/mtmd"
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

# Vision support was previously never compiled in (LATAS_HAS_MTMD was not defined).
target_compile_definitions(latas_llama PRIVATE LATAS_HAS_MTMD=1)
if(LATAS_HEXAGON)
    target_compile_definitions(latas_llama PRIVATE LATAS_HAS_HEXAGON=1)
endif()

target_link_libraries(latas_llama PRIVATE
    mtmd
    llama
    ggml
    ${log-lib}
)
