cmake_minimum_required(VERSION 3.22.1)
project(trivialcast_whisper C CXX)

set(CMAKE_BUILD_TYPE Release)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)

# whisper.cpp is cloned here by the build workflow (see .github/workflows/build.yml).
add_subdirectory(whisper.cpp)

add_library(trivialcast_whisper SHARED jni.cpp)
target_compile_options(trivialcast_whisper PRIVATE -O3)
target_link_libraries(trivialcast_whisper PRIVATE whisper log)
