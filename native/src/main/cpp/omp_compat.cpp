// OpenMP runtime compatibility shim.
//
// opencv-mobile's libopencv_core.a (OpenCV 4.13.0) was compiled with a newer
// Clang (21.0.0 — see parallel.cpp.o's .comment) whose OpenMP codegen emits a
// call to __kmpc_dispatch_deinit at the end of OpenCV's parallel_for loop.
// The NDK r27 (Clang 18) libomp used by this project does not provide that
// symbol — the other __kmpc_* symbols resolve fine through -static-openmp —
// so the link fails with "undefined symbol: __kmpc_dispatch_deinit"
// (CI run #9, :native:buildCMakeDebug[arm64-v8a]).
//
// Upstream LLVM defines this function as an empty no-op (openmp/runtime/src/
// kmp_dispatch.cpp, LLVM 19/20: `void __kmpc_dispatch_deinit(ident_t *loc,
// kmp_int32 gtid) {}`), so providing the same no-op here is behaviourally
// identical to linking a newer libomp. It is declared weak so that a future
// NDK whose libomp does define the symbol wins the link instead of
// colliding with this definition.
//
// This file is picked up automatically by the aux_source_directory() glob
// in CMakeLists.txt; no build-file change is needed.

#include <cstdint>

extern "C" __attribute__((weak)) void __kmpc_dispatch_deinit(void *loc, std::int32_t gtid) {
    (void)loc;
    (void)gtid;
}
