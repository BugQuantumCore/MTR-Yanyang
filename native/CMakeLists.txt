# SPDX-License-Identifier: MIT
#
# wrvk — the native Vulkan OBJ pipeline for MTR-YanYang 1.21.x.
#
# One shared library per desktop platform, loaded with System.load:
#
#   wrvk    wrobj (parse/build) + wrx (exchange) + wrvk (Vulkan draw) + wrmain
#
# The library has no build-time Vulkan dependency: the loader is dlopen'd at
# runtime and every entry point is resolved through vkGetInstanceProcAddr with
# the instance handle Java supplies. The vendored Khronos headers provide the
# struct definitions; a machine without any Vulkan runtime still builds and
# runs the full test suite through RecordingDispatch.
#
# Tests (see native/build.sh for the CMake-free equivalents):
#   wrobj_tests   the ported 1.20.x parser/builder suite (198 checks)
#   wrvk_tests    the command-stream / leak suite (40 checks)
#   wrctor_tests  the production boot flow against the real .so (22 checks)
#   wrxr          the Rust transport suite (cargo test; 60+ checks,
#                 including the ported exchange protocol round-trips)

cmake_minimum_required(VERSION 3.16)

project(wrvk
        VERSION 1.0.0
        DESCRIPTION "Native Vulkan OBJ pipeline for Minecraft Transit Railway"
        LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# ---------------------------------------------------------------------------
# Performance-oriented language level.
#
# C++17 stays the *minimum* (CI builds seven platforms whose toolchains range
# from Android NDK clang to AppleClang and MSVC), but a newer standard is used
# automatically whenever the compiler actually accepts it: constexpr math,
# std::span/string_view and the improved <algorithm>/<bit> implementations are
# what the parser and mesh hot paths benefit from. The flag is appended after
# CMAKE_CXX_STANDARD's own -std flag, so it wins without requiring a CMake
# version that knows CMAKE_CXX26_STANDARD. Old toolchains simply keep C++17.
# ---------------------------------------------------------------------------
include(CheckCXXCompilerFlag)
if(MSVC)
    set(WRVK_CXX_FLAG_CANDIDATES "/std:c++23" "/std:c++20")
else()
    set(WRVK_CXX_FLAG_CANDIDATES "-std=c++26" "-std=c++2c" "-std=c++23" "-std=c++2b" "-std=c++20")
endif()
set(WRVK_CXX_FLAG "")
foreach(candidate IN LISTS WRVK_CXX_FLAG_CANDIDATES)
    string(MAKE_C_IDENTIFIER "WRVK_HAS_${candidate}" flag_variable)
    check_cxx_compiler_flag("${candidate}" ${flag_variable})
    if(${flag_variable})
        set(WRVK_CXX_FLAG "${candidate}")
        break()
    endif()
endforeach()
if(WRVK_CXX_FLAG)
    message(STATUS "wrvk: using ${WRVK_CXX_FLAG} (C++17 minimum retained for older toolchains)")
    add_compile_options(${WRVK_CXX_FLAG})
else()
    message(STATUS "wrvk: compiler has no newer standard flag, staying on C++17")
endif()

# Whole-program optimisation is the single largest codegen win for this library
# (the Rust transport staticlib and the C++ recorder are linked into one DLL).
# Guarded by CMake's own capability probe so exotic cross toolchains that do
# not support IPO keep building instead of failing the release matrix.
option(WRVK_ENABLE_LTO "Enable interprocedural optimisation for Release builds" ON)
if(WRVK_ENABLE_LTO)
    include(CheckIPOSupported)
    check_ipo_supported(RESULT WRVK_IPO_SUPPORTED OUTPUT WRVK_IPO_REASON)
    if(WRVK_IPO_SUPPORTED)
        set(CMAKE_INTERPROCEDURAL_OPTIMIZATION_RELEASE ON)
        message(STATUS "wrvk: LTO/IPO enabled for Release")
    else()
        message(STATUS "wrvk: LTO/IPO unavailable: ${WRVK_IPO_REASON}")
    endif()
endif()

# ---------------------------------------------------------------------------
# Code generation for the hot paths (parser, mesh builder, per-frame recorder).
#
# Everything here belongs to the class of optimisations that cannot change a
# single floating-point result: the OBJ parser, the vertex pipeline and the
# recorder have to stay bit-identical with the Java differential test
# (NativeObjGoldenTest and the .golden files). So -ffast-math, -Ofast,
# -funsafe-math-optimizations, -fassociative-math, -freciprocal-math,
# -ffp-contract changes and -march are deliberately NOT in this list. Every
# non-trivial flag is probed first, so a toolchain that does not know it (the
# CI matrix spans the Android NDK, AppleClang on macOS and iOS, MSVC, MinGW
# and Linux GCC) keeps building unchanged.
# ---------------------------------------------------------------------------
if(NOT MSVC)
    # CMake's Release default is already -O3 on GCC/Clang; it is spelled out so
    # the level never depends on a toolchain file or a distro preset that
    # overrides CMAKE_CXX_FLAGS_RELEASE. Only Release: RelWithDebInfo and
    # MinSizeRel keep their own defaults. -DNDEBUG is pinned the same way: it
    # drops the assert() side effects and is what CMake's Release sets by
    # default. Debug builds keep assertions.
    # (One flag per generator expression: an unescaped ';' inside a genex is
    # split into separate arguments before the expression is evaluated.)
    add_compile_options($<$<CONFIG:Release>:-O3> $<$<CONFIG:Release>:-DNDEBUG>)

    # -fno-math-errno: std::sqrt becomes the inline square-root instruction
    #   instead of a libm call followed by an errno check. Only the errno side
    #   effect goes away; the IEEE result (including NaN for a negative
    #   argument) is identical. JOML's normalize() and applyScale() are the
    #   callers that benefit.
    # -fno-trapping-math: lifts the "must not raise/clear FP exception flags"
    #   constraint on instruction selection (e.g. x != x no longer needs a
    #   signalling-NaN-safe load). Code generation only; no value changes.
    # -fomit-frame-pointer: one more register for the per-vertex loops. x86-64
    #   already defaults to it at -O1+; aarch64 GCC 14 does not.
    foreach(wrvk_flag IN ITEMS -fno-math-errno -fno-trapping-math -fomit-frame-pointer)
        string(MAKE_C_IDENTIFIER "WRVK_HAS_${wrvk_flag}" wrvk_flag_variable)
        check_cxx_compiler_flag("${wrvk_flag}" ${wrvk_flag_variable})
        if(${wrvk_flag_variable})
            add_compile_options("$<$<NOT:$<CONFIG:Debug>>:${wrvk_flag}>")
        endif()
    endforeach()

    # -fdata-sections/-ffunction-sections plus --gc-sections: every function
    #   and object sits in its own section, so the final link drops what the
    #   shared library does not reach (the Rust staticlib contributes its own
    #   per-function sections). Exported symbols are GC roots, so every wr_*
    #   entry point and every explicitly visibility("default") JNI export stays
    #   (verified with GNU ld on Linux: default-visibility symbols of archive
    #   members survive even when nothing references them). The net effect on
    #   speed is one less instruction-fetch miss; the real win is that the
    #   test-only RecordingDispatch is not shipped. ELF only (Apple/Mach-O has
    #   no --gc-sections; PE exports are left alone because the MinGW
    #   dllexport/GC interplay cannot be verified here).
    foreach(wrvk_flag IN ITEMS -fdata-sections -ffunction-sections)
        string(MAKE_C_IDENTIFIER "WRVK_HAS_${wrvk_flag}" wrvk_flag_variable)
        check_cxx_compiler_flag("${wrvk_flag}" ${wrvk_flag_variable})
        if(${wrvk_flag_variable})
            add_compile_options(${wrvk_flag})
        endif()
    endforeach()
    if(NOT APPLE AND NOT WIN32)
        include(CheckCXXSourceCompiles)
        set(WRVK_SAVED_REQUIRED_LINK_OPTIONS "${CMAKE_REQUIRED_LINK_OPTIONS}")
        set(CMAKE_REQUIRED_LINK_OPTIONS "-Wl,--gc-sections")
        check_cxx_source_compiles("int main() { return 0; }" WRVK_LINK_GC_SECTIONS)
        set(CMAKE_REQUIRED_LINK_OPTIONS "${WRVK_SAVED_REQUIRED_LINK_OPTIONS}")
        if(WRVK_LINK_GC_SECTIONS)
            add_link_options(-Wl,--gc-sections)
        endif()
    endif()

    # -fno-plt: calls to exported functions go through the GOT instead of the
    #   PLT stub, which removes a jump (and the I-relative relocs it needs) on
    #   every cross-object call. ELF only; Apple/Mach-O has no PLT to bypass.
    if(NOT APPLE)
        check_cxx_compiler_flag("-fno-plt" WRVK_HAS_NO_PLT)
        if(WRVK_HAS_NO_PLT)
            add_compile_options(-fno-plt)
        endif()
    endif()

    # -fvisibility=hidden: nothing that System.load's SymbolLookup needs is a
    #   C++ symbol. The wr_* entry points are #[no_mangle] pub extern "C" in
    #   the Rust core (the flag does not reach rustc), the two JNI entry points
    #   in wrmain.cpp carry visibility("default") explicitly (and the JNI
    #   lookup in tests/wrctor_tests.cpp resolves exactly those plus wr_*),
    #   and everything else (wr_obj_*, wrcore_*, wrmain_*) is only ever linked
    #   inside this shared object — the Rust objects reference wrcore_*/wrmain_*
    #   at static link time, which hidden visibility does not affect. Hiding
    #   the rest shrinks the dynamic symbol table and lets the compiler treat
    #   the header classes as DSO-local.
    option(WRVK_HIDDEN_VISIBILITY "Hide C++ symbols that are not part of the loaded ABI" ON)
    if(WRVK_HIDDEN_VISIBILITY)
        check_cxx_compiler_flag("-fvisibility=hidden" WRVK_HAS_VISIBILITY_HIDDEN)
        if(WRVK_HAS_VISIBILITY_HIDDEN)
            add_compile_options(-fvisibility=hidden)
        endif()
        # -fvisibility-inlines-hidden: the implicit inline member functions
        #   (and the vtables/typeinfo they anchor) of the header classes follow
        #   the hidden rule even where the class itself would stay default. No
        #   exported C++ type exists (see above), so nothing loses an export;
        #   the only exception types caught anywhere are libstdc++'s own
        #   (bad_alloc), whose typeinfo lives in libstdc++ with default
        #   visibility, so catch-matching across the DSO boundary is intact.
        check_cxx_compiler_flag("-fvisibility-inlines-hidden" WRVK_HAS_VISIBILITY_INLINES_HIDDEN)
        if(WRVK_HAS_VISIBILITY_INLINES_HIDDEN)
            add_compile_options(-fvisibility-inlines-hidden)
        endif()
    endif()
else()
    # MSVC: /O2 is CMake's Release default (the maximum safe level here; /Ot
    # and /Ob3 buy nothing for this code). /Gy /Gw put functions and globals in
    # their own COMDATs so the linker can drop unreferenced ones (/OPT:REF) and
    # fold byte-identical ones (/OPT:ICF). dllexport'd symbols are roots, so the
    # wr_* entry points and the JNI exports survive. /arch is left at the
    # x64 default (SSE2): /arch:AVX2 is not safe for the CPUs the mod targets
    # and would have to be validated against the goldens first.
    add_compile_options($<$<CONFIG:Release>:/O2> $<$<CONFIG:Release>:/DNDEBUG> /Gy /Gw)
    add_link_options($<$<CONFIG:Release>:/INCREMENTAL:NO> $<$<CONFIG:Release>:/OPT:REF> $<$<CONFIG:Release>:/OPT:ICF>)
endif()

# Local benchmarking only: -march=native lets the compiler use this machine's
# instruction set (AVX2/NEON). OFF by default because it is NOT a result-
# preserving optimisation: with FMA available, GCC/Clang contract a*b+c into
# fused multiply-adds (their default -ffp-contract=fast), which rounds
# differently from the two-step arithmetic the Java reference and the goldens
# were generated with. Builds made with this option are for timing only.
option(WRVK_ENABLE_NATIVE "Tune the build for the build machine (-march=native); benchmarking only, may change FP results" OFF)
if(WRVK_ENABLE_NATIVE)
    if(MSVC)
        check_cxx_compiler_flag("/arch:AVX2" WRVK_HAS_ARCH_AVX2)
        if(WRVK_HAS_ARCH_AVX2)
            add_compile_options(/arch:AVX2)
        endif()
    else()
        check_cxx_compiler_flag("-march=native" WRVK_HAS_MARCH_NATIVE)
        if(WRVK_HAS_MARCH_NATIVE)
            add_compile_options(-march=native)
        else()
            # AppleClang on Apple Silicon has no -march, but tunes per -mcpu.
            check_cxx_compiler_flag("-mcpu=native" WRVK_HAS_MCPU_NATIVE)
            if(WRVK_HAS_MCPU_NATIVE)
                add_compile_options(-mcpu=native)
            endif()
        endif()
    endif()
endif()

if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
    set(CMAKE_BUILD_TYPE Release CACHE STRING "Build type" FORCE)
endif()

set(CMAKE_ARCHIVE_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}")
set(CMAKE_LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}")
set(CMAKE_RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}")
foreach(_config IN ITEMS DEBUG RELEASE RELWITHDEBINFO MINSIZEREL)
    set("CMAKE_ARCHIVE_OUTPUT_DIRECTORY_${_config}" "${CMAKE_BINARY_DIR}")
    set("CMAKE_LIBRARY_OUTPUT_DIRECTORY_${_config}" "${CMAKE_BINARY_DIR}")
    set("CMAKE_RUNTIME_OUTPUT_DIRECTORY_${_config}" "${CMAKE_BINARY_DIR}")
endforeach()

if(WIN32)
    # Static CRT keeps DllMain's thread creation inside the loader-lock-safe
    # regime documented in src/wrmain.cpp.
    set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
    add_compile_definitions(_CRT_SECURE_NO_WARNINGS NOMINMAX WIN32_LEAN_AND_MEAN)
endif()

set(WRVK_SOURCES
        src/wrcore_domain.cpp
        src/wrobj.cpp
        src/wrobj_parse.cpp
        src/wrobj_mesh.cpp
        src/wrobj_pipeline.cpp
        src/wrvk.cpp
        src/wrvk_loader.cpp
        src/wrvk_stub.cpp
        src/wrmain.cpp)

# ---------------------------------------------------------------------------
# The Rust transport core: build the staticlib with cargo (zero dependencies,
# so --offline always works), then link it in exactly like another object
# library. WRXR_SKIP_CPP_BUNDLE stops the crate's build script from also
# compiling the C++ bundle — that exists for `cargo test` only.
#
# Cross builds: pass -DWRXR_TARGET=<triple> to build the Rust core for a
# non-host triple (aarch64-linux-android, aarch64-apple-ios, ...). The env
# vars the cross link needs (CARGO_TARGET_<TRIPLE>_LINKER / _AR etc.) are
# supplied by the caller's environment — cargo inherits them through this
# custom target — so the toolchain wiring stays in one place: the CI job.
# ---------------------------------------------------------------------------
find_program(CARGO_EXECUTABLE cargo)
if(NOT CARGO_EXECUTABLE)
        message(FATAL_ERROR "cargo is required to build the Rust transport core (rustup.rs)")
endif()
set(WRXR_MANIFEST ${CMAKE_CURRENT_SOURCE_DIR}/rust/wrxr/Cargo.toml)
# A dedicated target dir (NOT the crate's default): cargo caches build-script
# output per target dir, and the SKIP_CPP_BUNDLE invocation must never
# poison the cache a later `cargo test` uses to link the C++ bundle.
set(WRXR_TARGET_DIR ${CMAKE_BINARY_DIR}/rust-target)
set(WRXR_TARGET "" CACHE STRING "Rust target triple for cross builds; empty = the host triple")
if(WRXR_TARGET)
        # `cargo build --target <triple>` places the artifacts under
        # <target-dir>/<triple>/release/. The staticlib suffix still follows
        # the target's own object format (MSVC triples produce wrxr.lib).
        set(WRXR_LIBDIR ${WRXR_TARGET_DIR}/${WRXR_TARGET}/release)
        set(WRXR_TARGET_ARGS --target ${WRXR_TARGET})
        if(WRXR_TARGET MATCHES "windows-msvc$")
                set(WRXR_STATICLIB ${WRXR_LIBDIR}/wrxr.lib)
        else()
                set(WRXR_STATICLIB ${WRXR_LIBDIR}/libwrxr.a)
        endif()
else()
        set(WRXR_LIBDIR ${WRXR_TARGET_DIR}/release)
        set(WRXR_TARGET_ARGS)
        if(WIN32)
                set(WRXR_STATICLIB ${WRXR_LIBDIR}/wrxr.lib)
        else()
                set(WRXR_STATICLIB ${WRXR_LIBDIR}/libwrxr.a)
        endif()
endif()
if(WIN32 AND NOT WRXR_TARGET)
        # The C++ objects are built against the static CRT (see the MSVC
        # runtime selection above), so the Rust core must match: crt-static
        # keeps one CRT in the DLL — required for the DllMain thread-start
        # discipline documented in src/wrmain.cpp. Cross Windows targets set
        # their own RUSTFLAGS in the CI job if ever needed.
        add_custom_target(wrxr_rust
                COMMAND ${CMAKE_COMMAND} -E env WRXR_SKIP_CPP_BUNDLE=1
                        "RUSTFLAGS=-C target-feature=+crt-static"
                        cargo build --release --offline ${WRXR_TARGET_ARGS} --target-dir ${WRXR_TARGET_DIR} --manifest-path ${WRXR_MANIFEST}
                BYPRODUCTS ${WRXR_STATICLIB}
                WORKING_DIRECTORY ${CMAKE_CURRENT_SOURCE_DIR}
                COMMENT "building the Rust transport core (wrxr)")
else()
        add_custom_target(wrxr_rust
                COMMAND ${CMAKE_COMMAND} -E env WRXR_SKIP_CPP_BUNDLE=1
                        cargo build --release --offline ${WRXR_TARGET_ARGS} --target-dir ${WRXR_TARGET_DIR} --manifest-path ${WRXR_MANIFEST}
                BYPRODUCTS ${WRXR_STATICLIB}
                WORKING_DIRECTORY ${CMAKE_CURRENT_SOURCE_DIR}
                COMMENT "building the Rust transport core (wrxr)")
endif()

add_library(wrvk SHARED ${WRVK_SOURCES})
target_include_directories(wrvk PRIVATE include)
target_compile_options(wrvk PRIVATE
        $<$<CXX_COMPILER_ID:GNU,Clang,AppleClang>:-Wall -Wextra -Wno-unused-parameter>)
add_dependencies(wrvk wrxr_rust)
if(WIN32)
    # The Rust staticlib embeds std, which references the Winsock/NT APIs
    # rustc would normally link itself; from the MSVC side they must be
    # named explicitly. Newer Rust std uses WaitOnAddress/WakeByAddress,
    # provided by the Windows SDK synchronization import library.
    target_link_libraries(wrvk PRIVATE gdi32 user32 ws2_32 bcrypt userenv ntdll advapi32 crypt32 synchronization ${WRXR_STATICLIB})
elseif(ANDROID)
    # Bionic: pthread lives in libc, the dl/log/m/vulkan libs exist on every
    # Vulkan-capable device, and libatomic covers the 16-byte atomics the
    # Rust core emits for aarch64.
    target_link_libraries(wrvk PRIVATE ${CMAKE_DL_LIBS} atomic log ${WRXR_STATICLIB})
elseif(CMAKE_SYSTEM_NAME STREQUAL "iOS")
    # Apple platforms: pthread/dl are inside libSystem; MoltenVK ships as a
    # dylib inside the host app (the loader's candidate list already has it).
    target_link_libraries(wrvk PRIVATE ${CMAKE_DL_LIBS} ${WRXR_STATICLIB})
else()
    find_package(Threads REQUIRED)
    target_link_libraries(wrvk PRIVATE Threads::Threads ${CMAKE_DL_LIBS} m ${WRXR_STATICLIB})
endif()

# ---------------------------------------------------------------------------
# Optional: compile the GLSL to SPIR-V at build time. The mod also carries the
# committed blobs under shaders/spirv/, so CI machines without glslang still
# produce a complete artefact; when glslang IS present the fresh compile must
# match byte-for-byte, which guards against accidental shader drift.
# ---------------------------------------------------------------------------
find_program(GLSLANG_VALIDATOR glslangValidator)
if(GLSLANG_VALIDATOR)
    file(MAKE_DIRECTORY "${CMAKE_BINARY_DIR}/spirv")
    set(WRVK_SPIRV_KEYS entity_cutout entity_translucent beacon_beam)
    set(WRVK_SPIRV_PAIRS
            "0=entity.vert=cutout.frag"
            "1=entity.vert=translucent.frag"
            "2=beacon.vert=beacon.frag")
    add_custom_target(wrvk_shaders
            COMMAND ${CMAKE_COMMAND} -E echo "compiling SPIR-V")
    foreach(pair ${WRVK_SPIRV_PAIRS})
        string(REPLACE "=" ";" parts "${pair}")
        list(GET parts 0 key)
        list(GET parts 1 vert)
        list(GET parts 2 frag)
        set(vertSpv "${CMAKE_BINARY_DIR}/spirv/${key}.vert.spv")
        set(fragSpv "${CMAKE_BINARY_DIR}/spirv/${key}.frag.spv")
        add_custom_command(OUTPUT ${vertSpv}
                COMMAND ${GLSLANG_VALIDATOR} --target-env vulkan1.1 -V -o ${vertSpv} "${CMAKE_SOURCE_DIR}/shaders/${vert}"
                DEPENDS "${CMAKE_SOURCE_DIR}/shaders/${vert}")
        add_custom_command(OUTPUT ${fragSpv}
                COMMAND ${GLSLANG_VALIDATOR} --target-env vulkan1.1 -V -o ${fragSpv} "${CMAKE_SOURCE_DIR}/shaders/${frag}"
                DEPENDS "${CMAKE_SOURCE_DIR}/shaders/${frag}")
        add_custom_target(wrvk_shader_${key} DEPENDS ${vertSpv} ${fragSpv})
        add_dependencies(wrvk_shaders wrvk_shader_${key})
    endforeach()
endif()

# ---------------------------------------------------------------------------
# Tests
# ---------------------------------------------------------------------------
if(NOT DEFINED WRVK_BUILD_TESTS)
    set(WRVK_BUILD_TESTS ON)
endif()

if(WRVK_BUILD_TESTS)
    enable_testing()

    set(WRVK_TEST_LIBS wrobj_core)
    add_library(wrobj_core STATIC
            src/wrobj.cpp
            src/wrobj_parse.cpp
            src/wrobj_mesh.cpp
            src/wrobj_pipeline.cpp)
    target_include_directories(wrobj_core PUBLIC include)

    add_executable(wrobj_tests tests/wrobj_tests.cpp tests/golden_format.cpp)
    target_link_libraries(wrobj_tests PRIVATE wrobj_core)

    set(WRVK_TEST_EXTRA ${WRVK_SOURCES})
    list(REMOVE_ITEM WRVK_TEST_EXTRA src/wrobj.cpp src/wrobj_parse.cpp src/wrobj_mesh.cpp src/wrobj_pipeline.cpp)

    find_package(Threads REQUIRED)
    add_executable(wrvk_tests tests/wrvk_tests.cpp ${WRVK_TEST_EXTRA})
    target_include_directories(wrvk_tests PRIVATE include)
    add_dependencies(wrvk_tests wrxr_rust)
    if(WIN32)
            target_link_libraries(wrvk_tests PRIVATE wrobj_core gdi32 user32 ws2_32 bcrypt userenv ntdll advapi32 crypt32 synchronization ${WRXR_STATICLIB})
    else()
            target_link_libraries(wrvk_tests PRIVATE wrobj_core Threads::Threads ${CMAKE_DL_LIBS} m ${WRXR_STATICLIB})
    endif()

    # The production boot flow against the real shared object: write the
    # region files, place a library copy next to the conf, dlopen, and watch
    # the constructor boot + poller + FFM entry points do their thing.
    if(NOT WIN32)
            add_executable(wrctor_tests tests/wrctor_tests.cpp)
            target_include_directories(wrctor_tests PRIVATE include)
            target_link_libraries(wrctor_tests PRIVATE ${CMAKE_DL_LIBS})
            add_dependencies(wrctor_tests wrvk)
    endif()

    # The golden .case files are generated by the Java differential test
    # (NativeObjGoldenTest) in CI; without them the suite still validates the
    # full parser semantics against its built-in expectations.
    add_test(NAME wrobj COMMAND wrobj_tests)
    add_test(NAME wrvk COMMAND wrvk_tests)
    if(NOT WIN32)
            add_test(NAME wrctor COMMAND wrctor_tests $<TARGET_FILE:wrvk>)
    endif()

    # The Rust transport suite runs from the workflow (Linux job) with
    # `cargo test --release --offline`; here it would duplicate the same
    # compilation CMake just performed.
endif()
