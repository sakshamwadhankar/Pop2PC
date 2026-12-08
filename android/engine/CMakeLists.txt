cmake_minimum_required(VERSION 3.22.1)
project(blackbox LANGUAGES C CXX)
set(DOBBY_BUILD_EXAMPLE OFF CACHE BOOL "" FORCE)
set(DOBBY_BUILD_TEST OFF CACHE BOOL "" FORCE)
set(VENDOR "${CMAKE_CURRENT_LIST_DIR}/vendor")
set(CORE "${VENDOR}/source/Bcore/src/main/cpp")
add_subdirectory(${VENDOR}/dobby ${CMAKE_CURRENT_BINARY_DIR}/dobby EXCLUDE_FROM_ALL)
# T-003: Google Play requires 16 KB page support for apps targeting Android 15+. NDK 26's
# linker still defaults to 4 KB LOAD alignment, so both the BlackBox library and Dobby (the
# separate libdobby.so that ships) must pass the page size explicitly. Verified with
# llvm-readelf: every LOAD segment p_align must be 0x4000 on arm64-v8a and x86_64.
target_link_options(dobby PRIVATE "-Wl,-z,max-page-size=16384")
target_link_options(dobby_static PRIVATE "-Wl,-z,max-page-size=16384")
file(GLOB XDL_SOURCES "${CORE}/xdl/*.c")
set(BLACKBOX_SOURCES ${CORE}/BoxCore.cpp ${CORE}/hidden_api.cpp ${CORE}/IO.cpp
    ${CORE}/Utils/elf_util.cpp ${CORE}/Hook/DexFileHook.cpp ${CORE}/Hook/FileSystemHook.cpp
    ${CORE}/Utils/VirtualSpoof.cpp ${CORE}/Utils/HexDump.cpp ${CORE}/Utils/AntiDetection.cpp
    ${CORE}/Hook/VMClassLoaderHook.cpp ${CORE}/Hook/UnixFileSystemHook.cpp
    ${CORE}/Hook/BinderHook.cpp ${CORE}/Hook/BaseHook.cpp ${CORE}/JniHook/JniHook.cpp)
add_library(blackbox SHARED ${BLACKBOX_SOURCES} ${XDL_SOURCES})
target_include_directories(blackbox PRIVATE "${CORE}" "${VENDOR}/dobby/include")
target_compile_features(blackbox PRIVATE cxx_std_17)
target_link_libraries(blackbox PRIVATE dobby log android z)
target_link_options(blackbox PRIVATE "-Wl,-z,max-page-size=16384")
