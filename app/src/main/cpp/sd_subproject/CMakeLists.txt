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

add_subdirectory("${LATAS_SD_DIR}" sd_local_bin)

find_library(log-lib log)

add_library(latas_sd SHARED
    sd_engine.cpp
    ../sd_jni.cpp
)

target_include_directories(latas_sd PRIVATE
    "${LATAS_SD_DIR}/include"
    "${LATAS_SD_DIR}/thirdparty"
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

# Keep our own symbols (and the statically linked ggml) private to this library.
target_link_options(latas_sd PRIVATE -Wl,-Bsymbolic -Wl,--exclude-libs,ALL)

target_link_libraries(latas_sd PRIVATE
    stable-diffusion
    ${log-lib}
)
