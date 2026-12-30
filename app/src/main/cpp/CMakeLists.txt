cmake_minimum_required(VERSION 3.22.1)
project(tgasr C)

# tinyasr (github.com/dkaraush/tinyasr, Apache-2.0): Rust, built as a static lib with its C API by
# scripts/build_tinyasr.ps1 (cargo build --release --features c-api --target aarch64-linux-android)
set(TINYASR_DIR ${CMAKE_CURRENT_SOURCE_DIR}/tinyasr)

add_library(tinyasr STATIC IMPORTED)
set_target_properties(tinyasr PROPERTIES IMPORTED_LOCATION ${TINYASR_DIR}/${ANDROID_ABI}/libtinyasr.a)

add_library(tgasr SHARED tgasr_jni.c)
target_include_directories(tgasr PRIVATE ${TINYASR_DIR}/include)
target_compile_options(tgasr PRIVATE -O2 -Wall)
# keep only what the JNI functions reach, and export only the JNI functions (not the Rust/C API symbols)
target_link_options(tgasr PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
target_link_libraries(tgasr tinyasr android log dl m)
