# Native OCR / masking core. The same sources build
#  - libocrcore.so for the app (Android, through Gradle), and
#  - ocr_cli / pii_test for the host (CI runs the very code that ships on real screenshots).
# The translation core (libmtcore.so, Hy-MT3 on llama.cpp) lives in mt/ and is added for Android.
#
# Dependencies are prepared by .github/scripts/build-native-deps.sh:
#   MNN_ROOT   : MNN install for this target (include/, lib/libMNN.a)
#   ZXING_SRC  : zxing-cpp source tree
#   LLAMA_ROOT : llama.cpp install for this target (mt/ only)
cmake_minimum_required(VERSION 3.22.1)
project(ocrcore CXX)

set(CMAKE_CXX_STANDARD 20)  # zxing-cpp needs C++20
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(MNN_ROOT "" CACHE PATH "MNN install: include/ and lib/libMNN.a")
set(ZXING_SRC "" CACHE PATH "zxing-cpp source")
option(OCR_HOST_TOOLS "Build the host test tools" OFF)

if(NOT EXISTS "${MNN_ROOT}/lib/libMNN.a")
    message(FATAL_ERROR "MNN not found in MNN_ROOT='${MNN_ROOT}' (run .github/scripts/build-native-deps.sh)")
endif()
if(NOT EXISTS "${ZXING_SRC}/CMakeLists.txt")
    message(FATAL_ERROR "zxing-cpp not found in ZXING_SRC='${ZXING_SRC}' (run .github/scripts/build-native-deps.sh)")
endif()

# zxing-cpp: readers only, static, nothing else
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(ZXING_READERS ON CACHE BOOL "" FORCE)
set(ZXING_WRITERS OFF CACHE STRING "" FORCE)
set(ZXING_C_API OFF CACHE BOOL "" FORCE)
set(ZXING_EXAMPLES OFF CACHE BOOL "" FORCE)
set(ZXING_BLACKBOX_TESTS OFF CACHE BOOL "" FORCE)
set(ZXING_UNIT_TESTS OFF CACHE BOOL "" FORCE)
set(ZXING_PYTHON_MODULE OFF CACHE BOOL "" FORCE)
set(ZXING_DEPENDENCIES LOCAL CACHE STRING "" FORCE)
add_subdirectory(${ZXING_SRC} zxing-cpp EXCLUDE_FROM_ALL)

add_library(ocrcore_core STATIC
    core/codes.cpp
    core/ctc.cpp
    core/db_post.cpp
    core/layout.cpp
    core/masker.cpp
    core/ocr_engine.cpp
    core/pii.cpp
    core/text.cpp
)
target_include_directories(ocrcore_core PUBLIC ${MNN_ROOT}/include)
target_link_libraries(ocrcore_core PUBLIC ZXing::ZXing)
target_compile_options(ocrcore_core PRIVATE -Wall -Wno-unused-function -O2)

# MNN registers its operators from static initialisers: keep every object of the archive
set(MNN_WHOLE -Wl,--whole-archive ${MNN_ROOT}/lib/libMNN.a -Wl,--no-whole-archive)

if(ANDROID)
    add_library(ocrcore SHARED jni/ocr_jni.cpp)
    target_link_libraries(ocrcore PRIVATE ocrcore_core ${MNN_WHOLE} log android jnigraphics)
    target_compile_options(ocrcore PRIVATE -Wall -O2 -fvisibility=hidden)
    target_link_options(ocrcore PRIVATE
        -Wl,--gc-sections
        -Wl,--exclude-libs,ALL
        -Wl,-z,max-page-size=16384
        -Wl,--build-id=sha1)
endif()

# the translation core: always for the app; for the host CI builds mt/ on its own
if(ANDROID)
    add_subdirectory(mt)
endif()

if(OCR_HOST_TOOLS)
    find_package(Threads REQUIRED)
    add_executable(ocr_cli host/ocr_cli.cpp)
    target_link_libraries(ocr_cli PRIVATE ocrcore_core ${MNN_WHOLE} Threads::Threads ${CMAKE_DL_LIBS})
    add_executable(pii_test host/pii_test.cpp)
    target_link_libraries(pii_test PRIVATE ocrcore_core ${MNN_WHOLE} Threads::Threads ${CMAKE_DL_LIBS})
endif()
