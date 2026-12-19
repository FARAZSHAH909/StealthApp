cmake_minimum_required(VERSION 3.22.1)
project("kernel_camera" LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(
    kernel_camera
    SHARED
    native_camera.cpp
    native_security_lab.cpp
    native_bypass.cpp
)

find_library(log-lib log)
find_library(android-lib android)
find_library(camera-lib camera2ndk)
find_library(media-lib mediandk)

target_link_libraries(
    kernel_camera
    ${camera-lib}
    ${media-lib}
    ${android-lib}
    ${log-lib}
)