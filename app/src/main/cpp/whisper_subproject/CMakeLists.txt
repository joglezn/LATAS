cmake_minimum_required(VERSION 3.22.1)
project("latas_whisper_sub")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_INFO OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_INFO OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_NUMBER "1740" CACHE STRING "" FORCE)
set(WHISPER_BUILD_NUMBER "1740" CACHE STRING "" FORCE)

add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/../whisper.cpp-1.7.4" whisper_local_bin)

find_library(log-lib log)

add_library(latas_whisper SHARED
    whisper_engine.cpp
    ../whisper_jni.cpp
)

target_include_directories(latas_whisper PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/../whisper.cpp-1.7.4/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/../whisper.cpp-1.7.4/ggml/include"
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

target_link_libraries(latas_whisper PRIVATE
    whisper
    ${log-lib}
)
