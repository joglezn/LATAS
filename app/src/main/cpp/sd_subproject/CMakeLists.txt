cmake_minimum_required(VERSION 3.22.1)
project("latas_sd_sub")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# stable-diffusion.cpp is built as its own standalone project (like llama and whisper)
# because it bundles a patched ggml that must not be mixed with the other two copies.
set(LATAS_SD_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../sd.cpp-src")

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SD_BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SD_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(SD_WEBP OFF CACHE BOOL "" FORCE)
set(SD_WEBM OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
# Same target as llama: + i8mm for the int8 matrix-multiply (SMMLA) kernels, which speed up
# the q8_0 UNet/CLIP weights. The app already refuses to start on CPUs without i8mm
# (LlamaApiClient.REQUIRED_CPU_FEATURES), and images are only drawn by a running bot.
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16+i8mm" CACHE STRING "" FORCE)

# OpenCL (Adreno GPU) backend, same setup as the llama.cpp build: a stub libOpenCL.so from the
# Khronos ICD loader only to link against (the phone's own library is used at run time).
# Used only when asked (/img … --gpu, Z-Image's transformer); everything else stays on the CPU.
set(LATAS_OPENCL_HEADERS "${CMAKE_CURRENT_SOURCE_DIR}/../opencl_deps/OpenCL-Headers")
set(OPENCL_ICD_LOADER_HEADERS_DIR "${LATAS_OPENCL_HEADERS}" CACHE PATH "" FORCE)
set(OPENCL_ICD_LOADER_BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(OPENCL_ICD_LOADER_BUILD_TESTING OFF CACHE BOOL "" FORCE)
add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/../opencl_deps/OpenCL-ICD-Loader" opencl_icd)
set_target_properties(OpenCL PROPERTIES VERSION "" SOVERSION "" LINK_FLAGS "")
set(OpenCL_LIBRARIES OpenCL CACHE STRING "" FORCE)
set(OpenCL_INCLUDE_DIRS "${LATAS_OPENCL_HEADERS}" CACHE PATH "" FORCE)
set(SD_OPENCL ON CACHE BOOL "" FORCE)
set(GGML_OPENCL_EMBED_KERNELS ON CACHE BOOL "" FORCE)
set(GGML_OPENCL_USE_ADRENO_KERNELS ON CACHE BOOL "" FORCE)

add_subdirectory("${LATAS_SD_DIR}" sd_local_bin)

find_library(log-lib log)

add_library(latas_sd SHARED
    sd_engine.cpp
    npu_engine.cpp
    ../sd_jni.cpp
)

target_include_directories(latas_sd PRIVATE
    "${LATAS_SD_DIR}/include"
    "${LATAS_SD_DIR}/thirdparty"
    "${LATAS_SD_DIR}/src"   # CLIP tokenizer reused by the NPU engine
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

# NPU image generation (Qualcomm QNN). Optional: needs the Qualcomm AI Runtime SDK
# (QAIRT) on the build machine, passed as -DQNN_SDK_ROOT=<.../qairt/2.51.0.260929>.
# Only the headers are used here; the runtime .so files are loaded at run time and are
# copied into the APK by Gradle. The SDK is never committed (its license forbids
# distributing it on its own).
set(QNN_SDK_ROOT "" CACHE PATH "Qualcomm AI Runtime SDK (QAIRT) root; empty = no NPU support")
if(QNN_SDK_ROOT AND EXISTS "${QNN_SDK_ROOT}/include/QNN/QnnInterface.h")
    message(STATUS "LATAS: NPU support enabled (QNN SDK at ${QNN_SDK_ROOT})")
    target_include_directories(latas_sd PRIVATE "${QNN_SDK_ROOT}/include/QNN")
    target_compile_definitions(latas_sd PRIVATE LATAS_HAS_QNN=1)
else()
    message(STATUS "LATAS: NPU support disabled (QNN_SDK_ROOT not set)")
endif()

# Keep our own symbols (and the statically linked ggml) private to this library.
target_link_options(latas_sd PRIVATE -Wl,-Bsymbolic -Wl,--exclude-libs,ALL)

target_link_libraries(latas_sd PRIVATE
    stable-diffusion
    dl
    ${log-lib}
)
