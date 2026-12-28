cmake_minimum_required(VERSION 3.22.1)
project(slop_prox_pm3 C CXX)

set(PM3_SUBMODULE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/proxmark3")
if (NOT EXISTS "${PM3_SUBMODULE_DIR}/client/experimental_lib/CMakeLists.txt")
    message(FATAL_ERROR
        "Upstream Proxmark3 submodule missing at ${PM3_SUBMODULE_DIR}. "
        "Run: git submodule update --init --recursive")
endif()

# Configure upstream client library for Android or headless Linux host JNI tests:
# - No desktop Qt, Python, BlueZ, Readline/Ncurses, Linenoise, or libgd
# - Use bundled Jansson and Whereami
set(SKIPQT 1 CACHE BOOL "" FORCE)
set(SKIPPYTHON 1 CACHE BOOL "" FORCE)
set(SKIPBT 1 CACHE BOOL "" FORCE)
set(SKIPREADLINE 1 CACHE BOOL "" FORCE)
set(SKIPLINENOISE 1 CACHE BOOL "" FORCE)
set(SKIPGD 1 CACHE BOOL "" FORCE)
set(SKIPJANSSONSYSTEM 1 CACHE BOOL "" FORCE)
set(SKIPWHEREAMISYSTEM 1 CACHE BOOL "" FORCE)
if (ANDROID)
    # Bionic libc provides pthread directly.
    set(SKIPPTHREAD 1 CACHE BOOL "" FORCE)
else()
    set(SKIPPTHREAD 0 CACHE BOOL "" FORCE)
endif()

# Allow compiling x86/x86_64 targets cleanly (Android x86_64 or Linux host tests).
if (CMAKE_SYSTEM_PROCESSOR MATCHES "x86_64|AMD64|i.86")
    set_source_files_properties(
        "${PM3_SUBMODULE_DIR}/client/src/loclass/cipher_bs_avx2.c"
        PROPERTIES COMPILE_OPTIONS -mavx2)
    if (CMAKE_SYSTEM_PROCESSOR MATCHES "x86_64|AMD64")
        set_source_files_properties(
            "${PM3_SUBMODULE_DIR}/client/src/loclass/cipher_bs_avx512.c"
            PROPERTIES COMPILE_OPTIONS -mavx512f)
    endif()
endif()

# Ensure all targets build PIC so static libs link cleanly into libpm3_jni.so.
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

add_subdirectory(
    "${PM3_SUBMODULE_DIR}/client/experimental_lib"
    "${CMAKE_CURRENT_BINARY_DIR}/proxmark3_lib"
    EXCLUDE_FROM_ALL
)

# Relax upstream -Werror across compiler versions while preserving warnings.
foreach(pm3_target
        pm3rrg_rdv4_static
        pm3rrg_rdv4_mbedtls
        pm3rrg_rdv4_cliparser
        pm3rrg_rdv4_lua
        pm3rrg_rdv4_tinycbor
        pm3rrg_rdv4_amiibo
        pm3rrg_rdv4_reveng
        pm3rrg_rdv4_hardnested
        pm3rrg_rdv4_hardnested_avx
        pm3rrg_rdv4_hardnested_avx2
        pm3rrg_rdv4_hardnested_avx512
        pm3rrg_rdv4_hardnested_sse2
        pm3rrg_rdv4_hardnested_mmx
        pm3rrg_rdv4_hardnested_nosimd
        pm3rrg_rdv4_id48
        pm3rrg_rdv4_mqtt
        pm3rrg_rdv4_vec
        pm3rrg_rdv4_jansson
        pm3rrg_rdv4_whereami)
    if (TARGET ${pm3_target})
        get_target_property(_pm3_type ${pm3_target} TYPE)
        if (NOT _pm3_type STREQUAL "INTERFACE_LIBRARY")
            target_compile_options(${pm3_target} PRIVATE -Wno-error)
            set_property(TARGET ${pm3_target} PROPERTY POSITION_INDEPENDENT_CODE ON)
        endif()
        get_target_property(_pm3_iface_opts ${pm3_target} INTERFACE_COMPILE_OPTIONS)
        if (_pm3_iface_opts)
            list(REMOVE_ITEM _pm3_iface_opts "-Werror")
            set_target_properties(${pm3_target} PROPERTIES INTERFACE_COMPILE_OPTIONS "${_pm3_iface_opts}")
        endif()
    endif()
endforeach()

add_library(pm3_jni SHARED
    pm3_jni.c
)

target_include_directories(pm3_jni PRIVATE
    "${PM3_SUBMODULE_DIR}/common"
    "${PM3_SUBMODULE_DIR}/common_fpga"
    "${PM3_SUBMODULE_DIR}/include"
    "${PM3_SUBMODULE_DIR}/client/src"
    "${PM3_SUBMODULE_DIR}/client/include"
    "${PM3_SUBMODULE_DIR}/client/deps/jansson"
)

execute_process(
    COMMAND git -C "${PM3_SUBMODULE_DIR}" describe --always --tags
    OUTPUT_VARIABLE PM3_SUBMODULE_REV
    OUTPUT_STRIP_TRAILING_WHITESPACE
    ERROR_QUIET
)
if (NOT PM3_SUBMODULE_REV)
    set(PM3_SUBMODULE_REV "Iceman")
endif()

target_compile_definitions(pm3_jni PRIVATE
    LIBPM3
    PM3_SUBMODULE_REV="${PM3_SUBMODULE_REV}"
)
target_compile_options(pm3_jni PRIVATE -Wall -Wextra -Wno-unused-parameter -Wno-error -O2)

if (ANDROID)
    # Support Android 15+ 16 KB page sizes.
    target_link_options(pm3_jni PRIVATE "-Wl,-z,max-page-size=16384")
    find_library(ANDROID_LOG_LIB log)
    target_link_libraries(pm3_jni PRIVATE
        pm3rrg_rdv4_static
        ${ANDROID_LOG_LIB}
    )
else()
    find_package(JNI REQUIRED)
    find_package(Threads REQUIRED)
    target_include_directories(pm3_jni PRIVATE ${JNI_INCLUDE_DIRS})
    target_link_libraries(pm3_jni PRIVATE
        pm3rrg_rdv4_static
        Threads::Threads
        m
        dl
    )
endif()
