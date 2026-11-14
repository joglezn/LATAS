cmake_minimum_required(VERSION 3.22.1)
project("latas_llama_sub")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_INFO OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_INFO OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_NUMBER "5650" CACHE STRING "" FORCE)
set(LLAMA_BUILD_NUMBER "5650" CACHE STRING "" FORCE)

add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/../llama.cpp-b5650" llama_local_bin)

find_library(log-lib log)

add_library(latas_llama SHARED
    llama_engine.cpp
    ../llama_jni.cpp
)

target_include_directories(latas_llama PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/../llama.cpp-b5650/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/../llama.cpp-b5650/ggml/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/../llama.cpp-b5650/common"
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

target_link_libraries(latas_llama PRIVATE
    llama
    ggml
    ${log-lib}
)
