# Offline translation core (Hy-MT3 on llama.cpp). The same sources build
#  - libmtcore.so for the app (Android, through Gradle, as part of ../CMakeLists.txt), and
#  - mt_cli for the host (CI runs the very code that ships against the real model).
#
# Standalone host build:
#   cmake -S app/src/main/cpp/mt -B build-mt -DLLAMA_ROOT=$PWD/third_party/llama/host -DMT_HOST_TOOLS=ON
#
# LLAMA_ROOT: llama.cpp static install for this target (include/, lib/libllama.a, libggml*.a),
# prepared by .github/scripts/build-native-deps.sh.
cmake_minimum_required(VERSION 3.22.1)
if(CMAKE_SOURCE_DIR STREQUAL CMAKE_CURRENT_SOURCE_DIR)
    project(mtcore C CXX)
    set(CMAKE_CXX_STANDARD 17)
    set(CMAKE_CXX_STANDARD_REQUIRED ON)
    set(CMAKE_POSITION_INDEPENDENT_CODE ON)
endif()

set(LLAMA_ROOT "" CACHE PATH "llama.cpp install: include/ and lib/libllama.a, libggml*.a")
option(MT_HOST_TOOLS "Build the host test tool mt_cli" OFF)

foreach(lib llama ggml ggml-cpu ggml-base)
    if(NOT EXISTS "${LLAMA_ROOT}/lib/lib${lib}.a")
        message(FATAL_ERROR "lib${lib}.a not found in LLAMA_ROOT='${LLAMA_ROOT}' (run .github/scripts/build-native-deps.sh)")
    endif()
endforeach()

find_package(Threads REQUIRED)

add_library(mtcore_core STATIC mt_engine.cpp)
target_include_directories(mtcore_core PUBLIC ${LLAMA_ROOT}/include)
target_compile_options(mtcore_core PRIVATE -Wall -O2)
target_link_libraries(mtcore_core PUBLIC
    -Wl,--start-group
    ${LLAMA_ROOT}/lib/libllama.a
    ${LLAMA_ROOT}/lib/libggml.a
    ${LLAMA_ROOT}/lib/libggml-cpu.a
    ${LLAMA_ROOT}/lib/libggml-base.a
    -Wl,--end-group
    Threads::Threads ${CMAKE_DL_LIBS} m)

if(ANDROID)
    add_library(mtcore SHARED mt_jni.cpp)
    target_link_libraries(mtcore PRIVATE mtcore_core log)
    target_compile_options(mtcore PRIVATE -Wall -O2 -fvisibility=hidden)
    target_link_options(mtcore PRIVATE
        -Wl,--gc-sections
        -Wl,--exclude-libs,ALL
        -Wl,-z,max-page-size=16384
        -Wl,--build-id=sha1)
endif()

if(MT_HOST_TOOLS)
    add_executable(mt_cli mt_cli.cpp)
    target_link_libraries(mt_cli PRIVATE mtcore_core)
endif()
