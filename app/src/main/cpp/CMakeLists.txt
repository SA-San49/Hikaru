cmake_minimum_required(VERSION 3.22.1)
project(hikaru_realesrgan LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT DEFINED NCNN_ROOT_DIR OR NCNN_ROOT_DIR STREQUAL "")
    message(FATAL_ERROR "NCNN_ROOT_DIR must point to extracted ncnn-android-vulkan directory")
endif()

set(ncnn_DIR "${NCNN_ROOT_DIR}/${ANDROID_ABI}/lib/cmake/ncnn")
find_package(ncnn REQUIRED)

add_library(
    hikaru_realesrgan
    SHARED
    realesrgan_jni.cpp
)

target_link_libraries(
    hikaru_realesrgan
    PRIVATE
    ncnn
    android
    jnigraphics
    log
)

target_compile_options(
    hikaru_realesrgan
    PRIVATE
    -O3
    -fvisibility=hidden
    -fno-rtti
    -fno-exceptions
)

target_link_options(
    hikaru_realesrgan
    PRIVATE
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
)
