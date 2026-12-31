# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Jorge González Núñez (https://github.com/joglezn)
#
# Builds libtinyasr_jni.so from tinyasr_jni.c and the static library tinyasr's Cargo build produces.
#   -DTINYASR_SRC=<tinyasr checkout>   (for include/)
#   -DTINYASR_LIB=<path to libtinyasr.a for the Android target>
cmake_minimum_required(VERSION 3.22)
project(tinyasr_jni C)
if(NOT TINYASR_SRC OR NOT TINYASR_LIB)
  message(FATAL_ERROR "Set TINYASR_SRC and TINYASR_LIB")
endif()
add_library(tinyasr_jni SHARED tinyasr_jni.c)
target_include_directories(tinyasr_jni PRIVATE "${TINYASR_SRC}/include")
target_link_libraries(tinyasr_jni PRIVATE "${TINYASR_LIB}" log m dl)
# Android 15+ needs 16 KB page alignment; drop unused code from the Rust archive.
target_link_options(tinyasr_jni PRIVATE -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,--exclude-libs,ALL)
