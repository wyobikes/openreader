# The bridge between Open Reader (Kotlin) and libarchive (C), which reads RAR archives.
# Built for Android by the app's Gradle build, and for this computer so the tests can run.
#
# LIBARCHIVE_SOURCE_DIR must point at an unpacked libarchive release; the Gradle build downloads
# a pinned release and checks its SHA-256 before using it.
cmake_minimum_required(VERSION 3.22)
project(archive_bridge C)

if(NOT LIBARCHIVE_SOURCE_DIR)
  message(FATAL_ERROR "Pass -DLIBARCHIVE_SOURCE_DIR=<unpacked libarchive release>")
endif()

set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Only the library, and nothing that needs another library: RAR needs none.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
foreach(feature
    TAR CPIO CAT UNZIP TEST INSTALL WERROR
    OPENSSL MBEDTLS NETTLE CNG LIBB2 LZ4 LZO LZMA ZSTD ZLIB BZip2
    LIBXML2 BSDXML EXPAT WIN32_XMLLITE PCREPOSIX PCRE2POSIX LIBGCC ICONV XATTR ACL)
  set(ENABLE_${feature} OFF CACHE BOOL "" FORCE)
endforeach()
add_subdirectory(${LIBARCHIVE_SOURCE_DIR} libarchive EXCLUDE_FROM_ALL)

add_library(archive_bridge SHARED archive_bridge.c)
target_link_libraries(archive_bridge PRIVATE archive_static)
target_include_directories(archive_bridge PRIVATE ${LIBARCHIVE_SOURCE_DIR}/libarchive)
target_compile_definitions(archive_bridge PRIVATE LIBARCHIVE_STATIC)
target_compile_options(archive_bridge PRIVATE -Wall -Wextra)

if(ANDROID)
  # The NDK supplies jni.h. Drop everything the bridge does not reach (the other archive formats).
  target_link_options(archive_bridge PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
else()
  find_package(JNI REQUIRED)
  target_include_directories(archive_bridge PRIVATE ${JNI_INCLUDE_DIRS})
  target_link_options(archive_bridge PRIVATE -Wl,--gc-sections)
endif()
