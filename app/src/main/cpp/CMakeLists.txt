cmake_minimum_required(VERSION 3.22.1)
project("jre_launcher")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(
    jre_launcher
    SHARED
    jre_launcher.cpp
)

find_library(log-lib log)
find_library(android-lib android)
find_library(egl-lib EGL)
find_library(gles-lib GLESv2)

target_link_libraries(
    jre_launcher
    ${log-lib}
    ${android-lib}
    ${egl-lib}
    ${gles-lib}
    dl
)
