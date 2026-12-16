#!/usr/bin/env bash
# Local native build/test runner (no CMake needed; CI uses CMakeLists.txt).
#
# The exchange transport is the Rust core now (rust/wrxr), so the targets that
# link the wr_* entry points build its staticlib first — exactly the
# composition the final library uses. The pure C++ targets (wrobj_tests) do not
# need cargo and build on a machine without it.
#
# Usage: ./build.sh [target]   e.g. ./build.sh wrobj_tests
#        ./build.sh run       # builds everything and runs all suites
#        WRVK_NATIVE=1 ./build.sh ...   # -march=native, benchmarking only
#        (WRVK_CXXFLAGS adds extra compiler flags, e.g. for -Wconversion checks)
set -e
cd "$(dirname "$0")"
OUT=build-local
mkdir -p "$OUT"
CXX="${CXX:-g++}"

# Mirrors the Release code generation of CMakeLists.txt. -O3 -DNDEBUG are the
# optimisation level and the CMake Release defaults, spelled out; the extras
# cannot change a single floating-point result (see the CMake comment for the
# reasoning), which the golden equivalence depends on. No -ffast-math, no
# -Ofast, no -march: those DO change results and stay out of the local build
# unless WRVK_NATIVE=1 asks for a benchmarking build.
RELEASE_FLAGS="-O3 -DNDEBUG -fno-math-errno -fno-trapping-math -fomit-frame-pointer"
if [ "${WRVK_NATIVE:-0}" != "0" ]; then
  RELEASE_FLAGS="$RELEASE_FLAGS -march=native"
fi
# Per-function sections and hidden C++ visibility mirror CMakeLists.txt: the
# same reasons apply (nothing Java looks up is a C++ symbol; the Rust wr_*
# exports and the visibility("default") JNI entry points are unaffected), and
# building the local library the same way means a missing export would show up
# in wrctor_tests here, not only in CI. g++ and clang accept all four on every
# platform this script runs on.
FLAGS="-std=c++17 -Wall -Wextra -Wno-unused-parameter -Iinclude $RELEASE_FLAGS -fdata-sections -ffunction-sections -fvisibility=hidden -fvisibility-inlines-hidden ${WRVK_CXXFLAGS:-}"
# ELF-only extras (see CMakeLists.txt): -fno-plt removes the PLT hop for
# calls into libstdc++/libc, --gc-sections lets the linker drop what the .so
# does not reach (exported symbols stay). Linux only: Apple has neither, and
# the probe CMake performs cannot be repeated here without a test compile.
if [ "$(uname -s)" = "Linux" ]; then
  FLAGS="$FLAGS -fno-plt -Wl,--gc-sections"
fi

# The Rust transport core (zero dependencies → builds fully offline). The
# dedicated target dir keeps the build-script cache separate from `cargo test`
# runs in the same tree. Only the targets that link the wr_* entry points call
# this; cargo is not required for wrobj_tests.
build_rust() {
  export WRXR_SKIP_CPP_BUNDLE=1
  cargo build --release --offline --target-dir "$OUT/rust-target" --manifest-path rust/wrxr/Cargo.toml
  RUSTLIB="$(pwd)/$OUT/rust-target/release/libwrxr.a"
  RUSTLIBS="$RUSTLIB -lstdc++ -lm -lpthread -ldl"
}

# The C++ half of the server + the renderer + the boot shim.
WRVK_SRC="src/wrcore_domain.cpp src/wrobj.cpp src/wrobj_parse.cpp src/wrobj_mesh.cpp src/wrobj_pipeline.cpp src/wrvk.cpp src/wrvk_loader.cpp src/wrvk_stub.cpp src/wrmain.cpp"

case "${1:-all}" in
  wrobj_tests)
    $CXX $FLAGS tests/wrobj_tests.cpp tests/golden_format.cpp src/wrobj.cpp src/wrobj_parse.cpp src/wrobj_mesh.cpp src/wrobj_pipeline.cpp -o "$OUT/wrobj_tests"
    ;;
  wrvk_tests)
    build_rust
    $CXX $FLAGS tests/wrvk_tests.cpp $WRVK_SRC $RUSTLIBS -o "$OUT/wrvk_tests" -pthread -ldl
    ;;
  libwrvk)
    build_rust
    $CXX $FLAGS -shared -fPIC $WRVK_SRC $RUSTLIBS -o "$OUT/libwrvk.so" -pthread -ldl
    ;;
  wrctor_tests)
    ./build.sh libwrvk
    $CXX $FLAGS tests/wrctor_tests.cpp -o "$OUT/wrctor_tests" -pthread -ldl
    ;;
  all|*)
    ./build.sh wrobj_tests
    ./build.sh wrvk_tests
    ./build.sh wrctor_tests
    exit 0
    ;;
esac

if [ "${2:-}" = "run" ]; then
  "./$OUT/$1"
fi
